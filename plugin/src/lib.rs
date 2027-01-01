//! YonBuilder Premium Studio for OpenIDEA — phase one.
//!
//! The IDEA plugin works through IntelliJ's module model (libraries, run
//! configurations of its own type). OpenIDEA has neither for plugins, but it
//! reads an Eclipse `.classpath` for projects without Maven/Gradle and keeps run
//! configurations in `.openidea/run.toml`, whose Application configurations it runs
//! and debugs with that classpath. So this plugin keeps the UI (commands, menus,
//! the Home dialog) and lets a small Java helper, shipped inside the plugin,
//! scan the Home and write those files into the project.

pub mod api;
pub mod libraries;

use std::cell::RefCell;
use std::rc::Rc;

use openidea_plugin::endpoints::{Endpoint, EndpointsProvider};
use openidea_plugin::host::{self, Command, Project};
use openidea_plugin::search::{SearchItem, SearchPage, SearchProvider, SearchTarget};
use openidea_plugin::views::{View, ViewEvent, Viewport, Views};
use openidea_plugin::{
    Error, Invocation, Location, NotificationLevel, Plugin, Position, ProcessOutput, Range, register_plugin,
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

/// The dialog declared in plugin.toml.
pub const HOME_DIALOG: &str = "home";
pub const API_DIALOG: &str = "api";
pub const PATCH_DIALOG: &str = "patch";
/// The Search Everywhere tab declared in plugin.toml.
pub const API_CATEGORY: &str = "api";
/// The helper jar, built by `helper/build.sh` before the plugin.
const HELPER: &[u8] = include_bytes!("../../helper/build/nccstudio-helper.jar");
const HELPER_HASH: u64 = fnv1a(HELPER);
const NO_PROJECT: &str = "请先打开一个 YonBIP 高级版项目";

const fn fnv1a(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf29ce484222325;
    let mut i = 0;
    while i < bytes.len() {
        hash ^= bytes[i] as u64;
        hash = hash.wrapping_mul(0x100000001b3);
        i += 1;
    }
    hash
}

/// The Home configuration of one project (the IDEA plugin's "Home配置").
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct HomeConfig {
    pub home: String,
    /// `-Duap.hotwebs`
    pub hotwebs: String,
    /// `-Dnc.exclude.modules`
    pub ex_modules: String,
    pub xmx: String,
    /// `auto` (the Home's bundled JDK decides), `true` or `false`: add JDK 17's `--add-opens`.
    pub jdk17: String,
    /// Further VM options, appended to the template (e.g. `-Dnc.HomeFront=true`).
    pub vm_extra: String,
}

impl Default for HomeConfig {
    fn default() -> Self {
        Self {
            home: String::new(),
            hotwebs: "nccloud,fs,yonbip".into(),
            ex_modules: String::new(),
            xmx: "1024m".into(),
            jdk17: "auto".into(),
            vm_extra: String::new(),
        }
    }
}

impl HomeConfig {
    fn storage_key(root: &str) -> String {
        format!("home:{root}")
    }

    pub fn load(root: &str) -> Option<HomeConfig> {
        let text = host::storage::get(&Self::storage_key(root)).ok()??;
        serde_json::from_str(&text).ok()
    }

    pub fn save(&self, root: &str) -> Result<(), Error> {
        let text = serde_json::to_string(self).map_err(|e| Error::Failed(e.to_string()))?;
        host::storage::set(&Self::storage_key(root), &text)
    }

    /// Trimmed, with defaults for empty fields; an error names the bad field.
    pub fn normalized(mut self) -> Result<HomeConfig, String> {
        let d = HomeConfig::default();
        self.home = self.home.trim().trim_end_matches(['/', '\\']).to_owned();
        self.hotwebs = self.hotwebs.trim().replace(' ', "");
        self.ex_modules = self.ex_modules.trim().replace(' ', "");
        self.xmx = self.xmx.trim().to_owned();
        self.jdk17 = self.jdk17.trim().to_owned();
        self.vm_extra = self.vm_extra.split_whitespace().collect::<Vec<_>>().join(" ");
        if self.home.is_empty() {
            return Err("请选择 Home 目录".into());
        }
        if self.hotwebs.is_empty() {
            self.hotwebs = d.hotwebs;
        }
        if self.xmx.is_empty() {
            self.xmx = d.xmx;
        }
        let digits = self.xmx.trim_end_matches(['k', 'K', 'm', 'M', 'g', 'G']);
        if digits.is_empty() || !digits.chars().all(|c| c.is_ascii_digit()) || self.xmx.len() - digits.len() > 1 {
            return Err(format!("最大堆内存格式不对（例如 1024m、4g）：{}", self.xmx));
        }
        if !matches!(self.jdk17.as_str(), "auto" | "true" | "false") {
            self.jdk17 = d.jdk17;
        }
        if let Some(bad) = self.vm_extra.split_whitespace().find(|o| !o.starts_with(['-', '"'])) {
            return Err(format!("其他 VM 参数要以 - 开头：{bad}"));
        }
        Ok(self)
    }

    /// The defaults with the fields the original IDEA plugin's settings supply
    /// (the helper's `legacy` answer, `config` object) laid over them.
    pub fn from_legacy(legacy: &Value) -> HomeConfig {
        let mut c = HomeConfig::default();
        let field = |k: &str| legacy.get(k).and_then(Value::as_str).map(str::to_owned);
        if let Some(v) = field("home") {
            c.home = v;
        }
        if let Some(v) = field("hotwebs").filter(|v| !v.trim().is_empty()) {
            c.hotwebs = v;
        }
        if let Some(v) = field("exModules") {
            c.ex_modules = v;
        }
        if let Some(v) = field("xmx").filter(|v| !v.trim().is_empty()) {
            c.xmx = v;
        }
        if let Some(v) = field("vmExtra") {
            c.vm_extra = v;
        }
        c
    }
}

/// What the helper writes on a sync.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SyncParts {
    pub classpath: bool,
    pub run_config: bool,
}

/// The helper's command line after `java -jar <helper>`.
pub fn sync_args(root: &str, config: &HomeConfig, parts: SyncParts) -> Vec<String> {
    let mut args: Vec<String> = vec![
        "sync".into(),
        "--home".into(),
        config.home.clone(),
        "--project".into(),
        root.into(),
        "--hotwebs".into(),
        config.hotwebs.clone(),
        "--xmx".into(),
        config.xmx.clone(),
        "--jdk17".into(),
        config.jdk17.clone(),
    ];
    if !config.ex_modules.is_empty() {
        args.extend(["--exmodules".into(), config.ex_modules.clone()]);
    }
    if !config.vm_extra.is_empty() {
        args.extend(["--vmextra".into(), config.vm_extra.clone()]);
    }
    if !parts.classpath {
        args.push("--no-classpath".into());
    }
    if !parts.run_config {
        args.push("--no-runconfig".into());
    }
    args
}

/// The helper's JSON line, or its error as the user should read it.
pub fn parse_helper_output(out: &ProcessOutput) -> Result<Value, Error> {
    let line = out.stdout.lines().rev().map(str::trim).find(|l| l.starts_with('{'));
    let Some(value) = line.and_then(|l| serde_json::from_str::<Value>(l).ok()) else {
        let stderr = out.stderr.trim();
        if stderr.contains("UnsupportedClassVersionError") {
            return Err(Error::Failed("Java 版本过低：辅助进程需要 Java 8 及以上".into()));
        }
        let detail: String = stderr.chars().take(600).collect();
        return Err(Error::Failed(format!(
            "Java 辅助进程没有返回结果（退出码 {:?}）。{}",
            out.status,
            if detail.is_empty() { "请在 设置 › 插件 中确认 java 指向可用的 JDK。".to_owned() } else { detail }
        )));
    };
    if value.get("ok").and_then(Value::as_bool) == Some(true) {
        Ok(value)
    } else {
        let msg = value.get("error").and_then(Value::as_str).unwrap_or("Java 辅助进程执行失败");
        Err(Error::Failed(msg.to_owned()))
    }
}

/// Writes the helper jar into the plugin's private directory (once per build).
fn helper_jar() -> Result<String, Error> {
    let dir = host::fs::plugin_dir()?;
    let path = format!("{}/nccstudio-helper-{HELPER_HASH:016x}.jar", dir.trim_end_matches(['/', '\\']));
    match host::fs::stat(&path) {
        Ok(stat) if stat.size == HELPER.len() as u64 => {}
        _ => host::fs::write_bytes(&path, HELPER)?,
    }
    Ok(path)
}

fn run_helper(project: &Project, args: &[String]) -> Result<Value, Error> {
    run_helper_with(project, args, None)
}

/// `stdin` carries requests with passwords, which must not show up in a process listing.
fn run_helper_with(project: &Project, args: &[String], stdin: Option<&str>) -> Result<Value, Error> {
    let jar = helper_jar()?;
    let cmd = Command::new("java").arg("-Dfile.encoding=UTF-8").arg("-jar").arg(&jar).args(args);
    let out = host::run_command(&cmd, Some(project), stdin)?;
    parse_helper_output(&out)
}

/// Helper arguments for an API address search.
pub fn api_find_args(root: &str, home: &str, query: &str, refresh: bool) -> Vec<String> {
    let mut args = vec![
        "api-find".to_owned(),
        "--home".into(),
        home.to_owned(),
        "--project".into(),
        root.to_owned(),
        "--query".into(),
        // A leading "--" would read as a flag.
        query.trim().trim_start_matches('-').to_owned(),
    ];
    if refresh {
        args.push("--refresh".into());
    }
    args
}

/// A file of the project at `root` in the plugin's private directory.
fn private_file(name: &str, root: &str, extension: &str) -> Result<String, Error> {
    let dir = host::fs::plugin_dir()?;
    Ok(format!("{}/{name}-{:016x}.{extension}", dir.trim_end_matches(['/', '\\']), fnv1a(root.as_bytes())))
}

/// Where the helper writes the project's API index for the search tab.
pub fn api_index_path(root: &str) -> Result<String, Error> {
    private_file("api-index", root, "tsv")
}

thread_local! {
    /// The last index read: its file, size and time, so a search reads it once.
    static INDEX: RefCell<Option<(String, u64, Option<u64>, Rc<api::Index>)>> = const { RefCell::new(None) };
}

/// The project's API index, if the helper has written one.
fn load_index(root: &str) -> Result<Option<Rc<api::Index>>, Error> {
    let path = api_index_path(root)?;
    let stat = match host::fs::stat(&path) {
        Ok(stat) => stat,
        // Not written yet (hosts differ in how they report a missing file here).
        Err(_) => return Ok(None),
    };
    if let Some(index) = INDEX.with(|c| {
        c.borrow().as_ref().filter(|(p, size, time, _)| *p == path && *size == stat.size && *time == stat.modified).map(|e| e.3.clone())
    }) {
        return Ok(Some(index));
    }
    let Some(index) = api::parse(&host::fs::read_file(&path)?) else { return Ok(None) };
    let index = Rc::new(index);
    INDEX.with(|c| *c.borrow_mut() = Some((path, stat.size, stat.modified, index.clone())));
    Ok(Some(index))
}

fn command_item(id: &str, title: &str, description: &str, command: &str, arg: Option<String>) -> SearchItem {
    SearchItem {
        id: id.into(),
        title: title.into(),
        description: Some(description.into()).filter(|d: &String| !d.is_empty()),
        target: SearchTarget::Command { id: command.into(), arg },
    }
}

/// Search Everywhere's "YonBIP接口" tab.
pub fn api_search_page(root: &str, query: &str, limit: u32) -> Result<SearchPage, Error> {
    let Some(config) = HomeConfig::load(root) else {
        return Ok(SearchPage {
            items: vec![command_item("setup", "先在「Home配置」里选择 Home 目录", "YonBIP高级版", "home-config", None)],
            has_more: false,
        });
    };
    let index = load_index(root)?.filter(|i| same_path(&i.home, &config.home));
    let Some(index) = index else {
        return Ok(SearchPage {
            items: vec![command_item(
                "index",
                "建立接口索引（第一次约 10 秒）",
                "读取项目和 Home 的 @Path 接口与前端 action.xml；完成后再搜索",
                "api-index",
                None,
            )],
            has_more: false,
        });
    };
    if api::normalize(query).is_empty() {
        return Ok(SearchPage {
            items: vec![command_item(
                "refresh",
                "输入接口地址、action 名或类名，例如 uapbd/supplier/query、pu.est.queryfeeexp",
                &format!("已索引 {} 个接口 · 选中这一项重建索引", index.apis.len()),
                "api-index",
                None,
            )],
            has_more: false,
        });
    }
    let limit = limit.clamp(1, 200) as usize;
    let (hits, total) = api::search(&index, query, limit);
    let same_project = same_path(&index.project, root);
    let mut items: Vec<SearchItem> = hits
        .iter()
        .enumerate()
        .map(|(i, (score, a))| {
            let verb = match a.verb.as_str() {
                "" => String::new(),
                api::ACTION => "前端 ".to_owned(),
                v => format!("{v} "),
            };
            let exact = if *score >= 1000 { "✓ " } else { "" };
            let member = if a.method.is_empty() { String::new() } else { format!("#{}", a.method) };
            let file = a.location.rsplit('/').next().unwrap_or_default();
            let place = if a.line > 0 { format!("项目 {file}:{}", a.line) } else { format!("Home {file}") };
            let label = if a.label.is_empty() { String::new() } else { format!(" · {}", a.label) };
            let description = format!("{}{}{} · {} · {}", a.simple_class(), member, label, a.class_name, place);
            let target = if a.line > 0 && same_project && a.utf8 {
                let line = a.line - 1;
                SearchTarget::Location(Location {
                    path: a.location.clone(),
                    range: Range::new(Position::new(line, 0), Position::new(line, 0)),
                })
            } else if a.line > 0 && same_project {
                // GBK sources: OpenIDEA refuses them as result locations, the editor opens them.
                SearchTarget::Command { id: "api-open".into(), arg: Some(format!("{}:{}", a.line, a.location)) }
            } else {
                SearchTarget::Command { id: "api-copy".into(), arg: Some(a.class_name.clone()) }
            };
            SearchItem { id: format!("{i}:{}", a.path), title: format!("{exact}{verb}{}", a.url()), description: Some(description), target }
        })
        .collect();
    if items.is_empty() {
        items.push(command_item(
            "none",
            &format!("没有找到「{}」", api::normalize(query)),
            "当前 Home 和项目的 @Path 与 action.xml 里都没有；选中这一项重建索引",
            "api-index",
            None,
        ));
    }
    Ok(SearchPage { has_more: total > items.len() && total > hits.len(), items })
}

fn same_path(a: &str, b: &str) -> bool {
    a.trim_end_matches(['/', '\\']) == b.trim_end_matches(['/', '\\'])
}

/// Endpoint of a project source, for OpenIDEA's Endpoints / Search Everywhere "All".
pub fn endpoints_from(v: &Value) -> Vec<Endpoint> {
    let list = v.get("endpoints").and_then(Value::as_array).cloned().unwrap_or_default();
    list.iter()
        .filter_map(|e| {
            let path = e.get("path")?.as_str()?;
            let file = e.get("file")?.as_str()?;
            if e.get("utf8").and_then(Value::as_bool) == Some(false) {
                // OpenIDEA rejects the whole list for one location outside UTF-8 text.
                return None;
            }
            let line = e.get("line")?.as_u64()?.max(1) as u32 - 1;
            let verb = e.get("verb").and_then(Value::as_str).unwrap_or_default();
            let action = verb == api::ACTION;
            let class = e.get("className").and_then(Value::as_str).unwrap_or_default();
            let simple = class.rsplit('.').next().unwrap_or(class);
            let method = e.get("method").and_then(Value::as_str).unwrap_or_default();
            let url = e.get("url").and_then(Value::as_str).map(str::to_owned).unwrap_or_else(|| {
                if action { format!("/nccloud/{path}.do") } else { format!("/nccloud/api/{path}") }
            });
            Some(Endpoint {
                method: Some(verb.to_owned()).filter(|v| !v.is_empty() && !action),
                path: url,
                framework: if action { "YonBIP 前端 Action" } else { "YonBIP OpenAPI" }.into(),
                handler: Some(if method.is_empty() { simple.to_owned() } else { format!("{simple}#{method}") }),
                location: Location {
                    path: file.to_owned(),
                    range: Range::new(Position::new(line, 0), Position::new(line, 0)),
                },
            })
        })
        .collect()
}

/// The data source request the helper reads on stdin: the page's message without `op` and `home`.
pub fn db_request(msg: &Value) -> String {
    let mut req = msg.clone();
    if let Some(obj) = req.as_object_mut() {
        obj.remove("op");
        obj.remove("home");
    }
    req.to_string()
}

/// The text shown after a sync.
pub fn sync_summary(v: &Value) -> String {
    let mut lines = Vec::new();
    if let Some(n) = v.get("libraries").and_then(Value::as_u64) {
        let sources = v.get("sources").and_then(Value::as_array).map_or(0, Vec::len);
        lines.push(format!("已更新 .classpath：{sources} 个源码目录，{n} 个 Home 类库。"));
        if let Some(groups) = v.get("projectLibraries").and_then(Value::as_u64) {
            lines.push(format!(
                "已写入 Project Structure › Libraries：{groups} 组（名称以「{}」开头），手工添加的库不变。",
                libraries::PREFIX.trim_end()
            ));
        }
        lines.extend(encoding_notes(&v["encodings"]));
        if let Some(backup) = v.get("backup").and_then(Value::as_str) {
            lines.push(format!("原 .classpath 已备份为 {backup}。"));
        }
    }
    if let Some(main) = v.get("mainClass").and_then(Value::as_str) {
        if v.get("runConfigChanged").and_then(Value::as_bool).unwrap_or(true) {
            lines.push(format!("已写入启动配置「YonBIP高级版中间件」（{main}）到 .openidea/run.toml。"));
            lines.push("OpenIDEA 只在打开项目时读取运行配置：请先「File → Close Project」，再从 Open Recent 重新打开本项目，然后在右上角运行配置里选择它。".into());
        } else {
            lines.push(format!("启动配置「YonBIP高级版中间件」（{main}）没有变化，在右上角运行配置里选择它即可 Run / Debug。"));
        }
        match v.get("javaCommand").and_then(Value::as_str) {
            Some("java") | None => lines.push("运行用的 JDK：项目 JDK（请设成和 Home 匹配的版本）。".into()),
            Some(java) => lines.push(format!("运行用的 JDK：{java}")),
        }
    }
    lines.join("\n")
}

/// What a sync did to the project's settings file.
struct SettingsWritten {
    libraries: usize,
    encoding_set: bool,
    /// The project's encoding is GBK now.
    gbk: bool,
}

/// The question before converting the UTF-8 files of a GBK project, `None` without any.
fn gbk_question(encodings: &Value) -> Option<String> {
    const SHOWN: usize = 8;
    let files: Vec<&str> = encodings["others"].as_array()?.iter().filter_map(Value::as_str).collect();
    if files.is_empty() {
        return None;
    }
    let mut text = format!("项目编码是 GBK，但有 {} 个 Java 文件是 UTF-8，OpenIDEA 编译时会报错。要转换成 GBK 吗？\n", files.len());
    files.iter().take(SHOWN).for_each(|f| text.push_str(&format!("\n· {f}")));
    if files.len() > SHOWN {
        text.push_str(&format!("\n……共 {} 个", files.len()));
    }
    let n = |key: &str| encodings[key].as_u64().unwrap_or(0);
    if n("escapedFiles") > 0 {
        text.push_str(&format!(
            "\n\n其中 {} 个文件有 GBK 没有的字（{} 个），会写成 \\u0e01 这样的 Unicode 转义，编译结果不变。",
            n("escapedFiles"),
            n("escapedChars")
        ));
    }
    text.push_str("\n\n原文件会先备份。请先保存编辑器里打开的文件。转换后的文件会出现在 Git 改动里。");
    Some(text)
}

/// What a sync says about the sources' encodings: the setting it made, and the files that the
/// build, which reads the whole project in one encoding, can't read.
fn encoding_notes(v: &Value) -> Vec<String> {
    const SHOWN: usize = 10;
    let mut lines = Vec::new();
    if v["set"] == true {
        lines.push("源码以 GBK 为主，已把项目编码设为 GBK（Settings › File Encodings），编译也用它。".to_owned());
    }
    if let Some(n) = v["converted"].as_u64() {
        let backup = v["backup"].as_str().unwrap_or_default();
        lines.push(format!("已把 {n} 个 UTF-8 文件转换成 GBK，原文件备份在 {backup}。请重新编译项目。"));
        return lines;
    }
    if let Some(e) = v["convertError"].as_str() {
        lines.push(format!("没有转换成 GBK：{e}"));
    }
    let others: Vec<&str> = v["others"].as_array().into_iter().flatten().filter_map(Value::as_str).collect();
    if !others.is_empty() {
        let (main, other) = if v["main"] == "gbk" { ("GBK", "UTF-8") } else { ("UTF-8", "GBK") };
        lines.push(format!(
            "注意：源码以 {main} 为主，但有 {} 个文件是 {other}，OpenIDEA 编译时会报 unmappable character，请转成 {main}：",
            others.len()
        ));
        lines.extend(others.iter().take(SHOWN).map(|f| format!("· {f}")));
        if others.len() > SHOWN {
            lines.push(format!("……共 {} 个", others.len()));
        }
    }
    lines
}

/// The text shown after copying files to the Home.
pub fn copy_summary(what: &str, v: &Value) -> String {
    let n = |k: &str| v.get(k).and_then(Value::as_u64).unwrap_or(0);
    let list = |k: &str| -> Vec<String> {
        v.get(k).and_then(Value::as_array).map_or_else(Vec::new, |a| {
            a.iter().filter_map(Value::as_str).map(str::to_owned).collect()
        })
    };
    let modules = list("modules");
    let mut lines = vec![format!(
        "{what}：复制 {} 个文件，{} 个没有变化（{} 个组件：{}）。",
        n("copied"),
        n("unchanged"),
        modules.len(),
        modules.join("、")
    )];
    for f in list("files").iter().take(12) {
        lines.push(format!("  {f}"));
    }
    let shown = list("files").len().min(12) as u64;
    let rest = n("copied").saturating_sub(shown);
    if rest > 0 {
        lines.push(format!("  …… 另有 {rest} 个"));
    }
    lines.extend(list("skipped"));
    if n("copied") > 0 {
        lines.push("中间件正在运行时，请重启后生效。".into());
    }
    lines.join("\n")
}

/// Storage key of the files the patch dialog opens with.
fn patch_pending_key(root: &str) -> String {
    format!("patch-pending:{root}")
}

/// How the helper's refusal of classes older than their sources starts (`Patch.STALE`).
const STALE_CLASSES: &str = "以下文件的 class 比源码旧";

/// The class folders named in the project's settings file, which the helper can't parse.
fn class_outputs(project: &Project, root: &str) -> Result<Vec<String>, Error> {
    match project.read_bytes(libraries::SETTINGS_FILE) {
        Ok(bytes) => Ok(libraries::class_outputs(&String::from_utf8_lossy(&bytes), root)),
        Err(Error::NotFound(_)) => Ok(Vec::new()),
        Err(e) => Err(e),
    }
}

/// Provider, department and export folder of the last patch.
const PATCH_DEFAULTS: &str = "patch-defaults";

/// The files a commit includes, for the patch dialog: deletions and files
/// outside the project left out.
pub fn commit_paths(root: &str, changes: &[openidea_plugin::CommitChange]) -> Vec<String> {
    let root = root.trim_end_matches(['/', '\\']);
    changes
        .iter()
        .filter(|c| c.status != "deleted")
        .map(|c| c.path.clone())
        .filter(|p| p.replace('\\', "/").starts_with(&format!("{}/", root.replace('\\', "/"))))
        .collect()
}

fn project_and_root(ctx: &Invocation) -> Result<(Project, String), Error> {
    let project = ctx.project().ok_or(NO_PROJECT)?;
    let root = project.root()?;
    Ok((project, root))
}

#[derive(Default)]
pub struct Studio;

impl Studio {
    fn sync(&self, ctx: &Invocation, parts: SyncParts) -> Result<Option<String>, Error> {
        let (project, root) = project_and_root(ctx)?;
        let Some(config) = HomeConfig::load(&root) else {
            host::reveal_view(HOME_DIALOG)?;
            return Ok(Some("请先在「Home配置」里选择 Home 目录。".into()));
        };
        let value = self.run_sync(&project, &root, &config, parts)?;
        let mut text = sync_summary(&value);
        if parts.classpath {
            text.push_str(&self.index_note(&project, &root, &config));
        }
        Ok(Some(text))
    }

    /// The helper's sync, then the Home's libraries in Project Structure › Libraries.
    fn run_sync(&self, project: &Project, root: &str, config: &HomeConfig, parts: SyncParts) -> Result<Value, Error> {
        let mut args = sync_args(root, config, parts);
        if !parts.classpath {
            return run_helper(project, &args);
        }
        // Scanning a large Home can pass the 5 s command budget; a task allows 60 s.
        let task = host::begin_task("更新 Home 类库", false);
        let listing = private_file("home-libraries", root, "json")?;
        args.extend(["--libraries-out".into(), listing.clone()]);
        let mut value = run_helper(project, &args)?;
        let gbk = value["encodings"]["main"] == "gbk";
        let written = self.write_project_settings(project, root, &listing, gbk)?;
        value["projectLibraries"] = json!(written.libraries);
        value["encodings"]["set"] = json!(written.encoding_set);
        drop(task);
        if gbk && written.gbk {
            self.offer_gbk(project, root, &mut value["encodings"]);
        }
        Ok(value)
    }

    /// Puts the libraries the helper listed into the project's settings file, which OpenIDEA
    /// watches: the Libraries page and the Java analyzer follow without a reopen. With `gbk`
    /// (most sources are), also the project's encoding when it has none.
    fn write_project_settings(&self, project: &Project, root: &str, listing: &str, gbk: bool) -> Result<SettingsWritten, Error> {
        let libs = libraries::parse_listing(&host::fs::read_file(listing)?).map_err(Error::Failed)?;
        // The file on disk, which the helper compares with, not unsaved editor text.
        let (old, expect) = match project.read_bytes(libraries::SETTINGS_FILE) {
            Ok(bytes) => {
                let expect = format!("{:016x}", fnv1a(&bytes));
                let text = String::from_utf8(bytes)
                    .map_err(|_| Error::Failed(format!("项目设置 {} 不是 UTF-8，没有写入 Libraries", libraries::SETTINGS_FILE)))?;
                (text, expect)
            }
            Err(Error::NotFound(_)) => (String::new(), "absent".to_owned()),
            Err(e) => return Err(e),
        };
        let encoded = if gbk { libraries::with_encoding(&old, "gbk").map_err(Error::Failed)? } else { old.clone() };
        let new = libraries::merge(&encoded, &libs).map_err(Error::Failed)?;
        if new != old {
            let from = private_file("settings", root, "toml")?;
            host::fs::write_file(&from, &new)?;
            let args = ["write-settings", "--project", root, "--from", &from, "--expect", &expect];
            run_helper(project, &args.map(str::to_owned))?;
        }
        Ok(SettingsWritten { libraries: libs.len(), encoding_set: encoded != old, gbk: libraries::is_gbk(&new) })
    }

    /// Asks whether to convert a GBK project's UTF-8 sources, which its build can't read, and
    /// does it. What happened goes into `encodings`; the sync itself is done either way.
    fn offer_gbk(&self, project: &Project, root: &str, encodings: &mut Value) {
        let Some(question) = gbk_question(encodings) else { return };
        if !host::confirm("转换成 GBK", &question).unwrap_or(false) {
            return;
        }
        let _task = host::begin_task("转换源码编码", false);
        let args = ["convert-gbk".to_owned(), "--project".into(), root.to_owned()];
        let stdin = json!({ "files": encodings["others"] }).to_string();
        match run_helper_with(project, &args, Some(&stdin)) {
            Ok(v) => {
                encodings["converted"] = v["converted"].clone();
                encodings["backup"] = v["backup"].clone();
            }
            Err(e) => encodings["convertError"] = json!(error_text(&e)),
        }
    }

    /// Writes the search tab's index (helper `api-export`).
    fn export_index(&self, project: &Project, root: &str, config: &HomeConfig) -> Result<Value, Error> {
        let args = [
            "api-export".to_owned(),
            "--home".into(),
            config.home.clone(),
            "--project".into(),
            root.to_owned(),
            "--out".into(),
            api_index_path(root)?,
        ];
        // Reading every action.xml and jar can pass the 5 s command budget; a task allows 60 s.
        let _task = host::begin_task("建立 YonBIP 接口索引", false);
        run_helper(project, &args)
    }

    /// The index refreshed along with the class path: one line for the summary.
    fn index_note(&self, project: &Project, root: &str, config: &HomeConfig) -> String {
        match self.export_index(project, root, config) {
            Ok(v) => format!(
                "\n接口索引：{} 个接口（按两次 Shift →「YonBIP接口」按地址搜索）。",
                v.get("total").and_then(Value::as_u64).unwrap_or(0)
            ),
            Err(e) => format!("\n接口索引没有更新：{}", error_text(&e)),
        }
    }

    /// One message from the Home dialog's page; answers go back to it.
    fn on_dialog_message(&self, msg: &Value, ctx: &Invocation) -> Value {
        let op = msg.get("op").and_then(Value::as_str).unwrap_or_default();
        let reply = |result: Result<Value, Error>| match result {
            Ok(mut v) => {
                v["op"] = json!(op);
                v["ok"] = json!(true);
                v
            }
            Err(e) => json!({ "op": op, "ok": false, "error": error_text(&e) }),
        };
        reply((|| -> Result<Value, Error> {
            let (project, root) = project_and_root(ctx)?;
            match op {
                "ready" => {
                    if let Some(saved) = HomeConfig::load(&root) {
                        return Ok(json!({ "root": root, "saved": true, "config": saved }));
                    }
                    // Nothing saved yet: start from what the original IDEA plugin left in the project.
                    let legacy = run_helper(&project, &["legacy".into(), "--project".into(), root.clone()])
                        .ok()
                        .filter(|v| v.get("found").and_then(Value::as_bool) == Some(true));
                    let config = legacy
                        .as_ref()
                        .map(|v| HomeConfig::from_legacy(&v["config"]))
                        .unwrap_or_default();
                    let sources = legacy.as_ref().map(|v| v["sources"].clone()).unwrap_or(json!([]));
                    Ok(json!({ "root": root, "saved": false, "config": config, "legacy": sources }))
                }
                "browse" => {
                    let initial = msg.get("home").and_then(Value::as_str).filter(|h| !h.trim().is_empty());
                    match host::pick_directory("选择 YonBIP 高级版 Home 目录", initial)? {
                        Some(path) => Ok(json!({ "path": path })),
                        None => Err(Error::Cancelled),
                    }
                }
                "db-list" | "db-test" | "db-save" => {
                    let home = msg.get("home").and_then(Value::as_str).unwrap_or_default().trim().to_owned();
                    if home.is_empty() {
                        return Err("请先选择 Home 目录".into());
                    }
                    let args = [op.to_owned(), "--home".into(), home];
                    let stdin = (op != "db-list").then(|| db_request(msg));
                    run_helper_with(&project, &args, stdin.as_deref())
                }
                "inspect" => {
                    let home = msg.get("home").and_then(Value::as_str).unwrap_or_default().trim().to_owned();
                    if home.is_empty() {
                        return Err("请选择 Home 目录".into());
                    }
                    let v = run_helper(&project, &["inspect".into(), "--home".into(), home])?;
                    Ok(json!({ "info": v }))
                }
                "save" => {
                    let config: HomeConfig = serde_json::from_value(msg.get("config").cloned().unwrap_or_default())
                        .map_err(|e| Error::Invalid(e.to_string()))?;
                    let config = config.normalized().map_err(Error::Invalid)?;
                    // Refuse a Home the helper doesn't recognize before saving it.
                    let info = run_helper(&project, &["inspect".into(), "--home".into(), config.home.clone()])?;
                    config.save(&root)?;
                    let mut message = "Home 配置已保存。".to_owned();
                    if msg.get("sync").and_then(Value::as_bool) == Some(true) {
                        let parts = SyncParts { classpath: true, run_config: true };
                        let v = self.run_sync(&project, &root, &config, parts)?;
                        message = format!("{message}\n{}{}", sync_summary(&v), self.index_note(&project, &root, &config));
                    }
                    Ok(json!({ "message": message, "config": config, "info": info }))
                }
                other => Err(Error::Invalid(format!("unknown op {other}"))),
            }
        })())
    }
}

impl Studio {
    /// One message from the API search dialog's page.
    fn on_api_message(&self, msg: &Value, ctx: &Invocation) -> Value {
        let op = msg.get("op").and_then(Value::as_str).unwrap_or_default();
        let result = (|| -> Result<Value, Error> {
            let (project, root) = project_and_root(ctx)?;
            match op {
                "ready" => match HomeConfig::load(&root) {
                    Some(c) => Ok(json!({ "home": c.home })),
                    None => Err("请先在「Home配置」里选择 Home 目录。".into()),
                },
                "api-find" => {
                    let Some(config) = HomeConfig::load(&root) else {
                        return Err("请先在「Home配置」里选择 Home 目录。".into());
                    };
                    let query = msg.get("query").and_then(Value::as_str).unwrap_or_default();
                    if query.trim().trim_start_matches('-').is_empty() {
                        return Err("请输入接口地址".into());
                    }
                    let refresh = msg.get("refresh").and_then(Value::as_bool) == Some(true);
                    let mut args = api_find_args(&root, &config.home, query, refresh);
                    // Keeps the Search Everywhere tab's index current as well.
                    args.extend(["--out".into(), api_index_path(&root)?]);
                    let _task = host::begin_task("查找 YonBIP 接口", false);
                    run_helper(&project, &args)
                }
                "open" => {
                    let file = msg.get("file").and_then(Value::as_str).unwrap_or_default();
                    let line = msg.get("line").and_then(Value::as_u64).unwrap_or(1).max(1) as u32;
                    host::open_location(file, line, 1)?;
                    Ok(json!({}))
                }
                other => Err(Error::Invalid(format!("unknown op {other}"))),
            }
        })();
        match result {
            Ok(mut v) => {
                v["op"] = json!(op);
                v["ok"] = json!(true);
                v
            }
            Err(e) => json!({ "op": op, "ok": false, "error": error_text(&e) }),
        }
    }
}

impl Studio {
    /// 复制鉴权、upm、rest文件到Home / 复制resources目录下文件到Home, for the selection (none: the whole project).
    fn copy_to_home(&self, ctx: &Invocation, command: &str, title: &str) -> Result<Option<String>, Error> {
        let (project, root) = project_and_root(ctx)?;
        let Some(config) = HomeConfig::load(&root) else {
            host::reveal_view(HOME_DIALOG)?;
            return Ok(Some("请先在「Home配置」里选择 Home 目录。".into()));
        };
        let args = [command.to_owned(), "--home".into(), config.home.clone(), "--project".into(), root];
        let stdin = json!({ "paths": ctx.selected_paths() }).to_string();
        let _task = host::begin_task(title, false);
        let v = run_helper_with(&project, &args, Some(&stdin))?;
        // A menu command's returned text isn't reliably shown; a notification stays visible.
        host::notify(NotificationLevel::Info, "YonBIP高级版", &copy_summary(title, &v));
        Ok(None)
    }

    fn open_patch_dialog(&self, root: &str, paths: Vec<String>, source: &str) -> Result<Option<String>, Error> {
        host::storage::set(&patch_pending_key(root), &json!({ "paths": paths, "source": source }).to_string())?;
        host::reveal_view(PATCH_DIALOG)?;
        Ok(None)
    }

    /// One message from the patch dialog's page.
    fn on_patch_message(&self, msg: &Value, ctx: &Invocation) -> Value {
        let op = msg.get("op").and_then(Value::as_str).unwrap_or_default();
        let result = (|| -> Result<Value, Error> {
            let (project, root) = project_and_root(ctx)?;
            match op {
                "ready" => {
                    let pending = host::storage::get(&patch_pending_key(&root))?
                        .and_then(|t| serde_json::from_str::<Value>(&t).ok())
                        .unwrap_or_else(|| json!({ "paths": [root.clone()], "source": "selection" }));
                    let stdin = json!({ "paths": pending["paths"], "outputs": class_outputs(&project, &root)? }).to_string();
                    let mut args = vec!["patch-plan".to_owned(), "--project".into(), root.clone()];
                    if let Some(config) = HomeConfig::load(&root) {
                        args.extend(["--home".into(), config.home]);
                    }
                    let mut plan = run_helper_with(&project, &args, Some(&stdin))?;
                    plan["root"] = json!(root);
                    plan["source"] = pending["source"].clone();
                    plan["defaults"] = host::storage::get(PATCH_DEFAULTS)?
                        .and_then(|t| serde_json::from_str::<Value>(&t).ok())
                        .unwrap_or_else(|| json!({}));
                    Ok(plan)
                }
                "browse" => {
                    let initial = msg.get("path").and_then(Value::as_str).filter(|h| !h.trim().is_empty());
                    match host::pick_directory("选择补丁导出目录", initial)? {
                        Some(path) => Ok(json!({ "path": path })),
                        None => Err(Error::Cancelled),
                    }
                }
                "export" => {
                    let mut req = msg.get("request").cloned().unwrap_or_else(|| json!({}));
                    let field = |k: &str| req.get(k).and_then(Value::as_str).unwrap_or_default().trim().to_owned();
                    let defaults = json!({
                        "provider": field("provider"),
                        "department": field("department"),
                        "exportPath": field("exportPath"),
                    });
                    host::storage::set(PATCH_DEFAULTS, &defaults.to_string())?;
                    let mut args = vec!["patch-export".to_owned(), "--project".into(), root.clone()];
                    if let Some(config) = HomeConfig::load(&root) {
                        args.extend(["--home".into(), config.home]);
                    }
                    let _task = host::begin_task("导出补丁包", false);
                    req["outputs"] = json!(class_outputs(&project, &root)?);
                    req["allowStale"] = json!(false);
                    // Each question is asked at most once: its answer goes into the next request.
                    loop {
                        let (key, title, body) = match run_helper_with(&project, &args, Some(&req.to_string())) {
                            Err(Error::Failed(m)) if m.starts_with("已经有同名补丁") && req["overwrite"] != true => {
                                ("overwrite", "覆盖补丁", m.replace("请改补丁名称。", "要覆盖它吗？"))
                            }
                            Err(Error::Failed(m)) if m.starts_with(STALE_CLASSES) && req["allowStale"] != true => {
                                ("allowStale", "class 比源码旧", format!("{m}\n\n建议取消并先编译（Build › Build Project）。仍要用这些旧 class 导出吗？"))
                            }
                            other => break other,
                        };
                        if !host::confirm(title, &body)? {
                            return Err(Error::Cancelled);
                        }
                        req[key] = json!(true);
                    }
                }
                "copy" => {
                    let text = msg.get("text").and_then(Value::as_str).unwrap_or_default();
                    host::copy_to_clipboard(text)?;
                    Ok(json!({}))
                }
                other => Err(Error::Invalid(format!("unknown op {other}"))),
            }
        })();
        match result {
            Ok(mut v) => {
                v["op"] = json!(op);
                v["ok"] = json!(true);
                v
            }
            Err(e) => json!({ "op": op, "ok": false, "error": error_text(&e) }),
        }
    }
}

fn error_text(e: &Error) -> String {
    match e {
        Error::Failed(m) | Error::Invalid(m) => m.clone(),
        Error::Cancelled => "已取消".into(),
        Error::Denied(cap) => format!("缺少权限 {cap}：请在 设置 › 插件 中授予"),
        other => other.to_string(),
    }
}

impl Plugin for Studio {
    fn run_command(&mut self, id: &str, ctx: &Invocation, arg: Option<&str>) -> Result<Option<String>, Error> {
        match id {
            "home-config" => {
                ctx.project().ok_or(NO_PROJECT)?;
                host::reveal_view(HOME_DIALOG)?;
                Ok(None)
            }
            "api-find" => {
                ctx.project().ok_or(NO_PROJECT)?;
                host::reveal_view(API_DIALOG)?;
                Ok(None)
            }
            "api-index" => {
                let (project, root) = project_and_root(ctx)?;
                let Some(config) = HomeConfig::load(&root) else {
                    host::reveal_view(HOME_DIALOG)?;
                    return Ok(Some("请先在「Home配置」里选择 Home 目录。".into()));
                };
                let v = self.export_index(&project, &root, &config)?;
                Ok(Some(format!(
                    "接口索引已更新：{} 个接口。按两次 Shift，在「YonBIP接口」页输入接口地址即可。",
                    v.get("total").and_then(Value::as_u64).unwrap_or(0)
                )))
            }
            "api-open" => {
                let (line, path) = arg
                    .and_then(|a| a.split_once(':'))
                    .and_then(|(l, p)| Some((l.parse::<u32>().ok()?, p)))
                    .ok_or_else(|| Error::Invalid("请在 Search Everywhere 的「YonBIP接口」页选择一个接口".into()))?;
                host::open_location(path, line.max(1), 1)?;
                Ok(None)
            }
            "api-copy" => {
                let class = arg.map(str::trim).filter(|c| !c.is_empty()).ok_or_else(|| {
                    Error::Invalid("请在 Search Everywhere 的「YonBIP接口」页选择一个接口".into())
                })?;
                host::copy_to_clipboard(class)?;
                Ok(Some(format!(
                    "已复制 {class}\n这个类在 Home 的 jar 里：按 ⌘O（Navigate → Class，作用域 All Places）粘贴即可打开。"
                )))
            }
            "copy-config" => self.copy_to_home(ctx, "copy-config", "复制鉴权、upm、rest文件到Home"),
            "copy-resources" => self.copy_to_home(ctx, "copy-resources", "复制resources目录下文件到Home"),
            "patch-export" => {
                let (_, root) = project_and_root(ctx)?;
                let mut paths = ctx.selected_paths();
                if paths.is_empty() {
                    paths.push(root.clone());
                }
                self.open_patch_dialog(&root, paths, "selection")
            }
            "patch-export-commit" => {
                let (_, root) = project_and_root(ctx)?;
                let draft = host::pending_commit()?
                    .ok_or_else(|| Error::Invalid("这个项目不在 Git 仓库里，没有要提交的文件".into()))?;
                let paths = commit_paths(&root, &draft.changes);
                if paths.is_empty() {
                    return Err(Error::Invalid("提交里没有本项目要导出的文件（删除的文件不导出）".into()));
                }
                self.open_patch_dialog(&root, paths, "commit")
            }
            "update-classpath" => self.sync(ctx, SyncParts { classpath: true, run_config: false }),
            "server-config" => self.sync(ctx, SyncParts { classpath: false, run_config: true }),
            "helper-check" => {
                let (project, _) = project_and_root(ctx)?;
                let v = run_helper(&project, &["version".into()])?;
                Ok(Some(format!(
                    "辅助进程 {} 正常，运行在 Java {}。",
                    v.get("version").and_then(Value::as_str).unwrap_or("?"),
                    v.get("java").and_then(Value::as_str).unwrap_or("?")
                )))
            }
            other => Err(Error::NotFound(format!("command {other}"))),
        }
    }
}

impl Views for Studio {
    fn render(&mut self, view: &str, _viewport: Option<Viewport>, _ctx: &Invocation) -> Result<View, Error> {
        // The dialog is a web page of the package; there is no declarative view.
        Err(Error::NotFound(view.into()))
    }

    fn handle(&mut self, view: &str, event: ViewEvent, ctx: &Invocation) -> Result<(), Error> {
        if view == API_DIALOG {
            if let ViewEvent::Message(text) = event {
                let Ok(msg) = serde_json::from_str::<Value>(&text) else { return Ok(()) };
                let reply = self.on_api_message(&msg, ctx);
                host::post_view_message(API_DIALOG, &reply.to_string())?;
            }
            return Ok(());
        }
        if view == PATCH_DIALOG {
            if let ViewEvent::Message(text) = event {
                let Ok(msg) = serde_json::from_str::<Value>(&text) else { return Ok(()) };
                let reply = self.on_patch_message(&msg, ctx);
                host::post_view_message(PATCH_DIALOG, &reply.to_string())?;
            }
            return Ok(());
        }
        if view != HOME_DIALOG {
            return Err(Error::NotFound(view.into()));
        }
        if let ViewEvent::Message(text) = event {
            let Ok(msg) = serde_json::from_str::<Value>(&text) else { return Ok(()) };
            let reply = self.on_dialog_message(&msg, ctx);
            host::post_view_message(HOME_DIALOG, &reply.to_string())?;
            if reply.get("op") == Some(&json!("save")) && reply.get("ok") == Some(&json!(true)) {
                host::notify(NotificationLevel::Info, "YonBIP高级版", reply["message"].as_str().unwrap_or_default());
            }
        }
        Ok(())
    }
}

impl SearchProvider for Studio {
    fn search(&mut self, category: &str, query: &str, limit: u32, ctx: &Invocation) -> Result<SearchPage, Error> {
        if category != API_CATEGORY {
            return Ok(SearchPage::default());
        }
        // An error would only show "Nothing found": show it as the result instead.
        let page = project_and_root(ctx).and_then(|(_, root)| api_search_page(&root, query, limit));
        Ok(page.unwrap_or_else(|e| SearchPage {
            items: vec![command_item(
                "error",
                &format!("接口搜索出错：{}", error_text(&e).replace(['\n', '\r', '\t'], " ")),
                "选中这一项重建接口索引",
                "api-index",
                None,
            )],
            has_more: false,
        }))
    }
}

impl EndpointsProvider for Studio {
    fn endpoints(&mut self, ctx: &Invocation) -> Result<Vec<Endpoint>, Error> {
        let (project, root) = project_and_root(ctx)?;
        let v = run_helper(&project, &["api-sources".into(), "--project".into(), root])?;
        Ok(endpoints_from(&v))
    }
}

register_plugin!(Studio, views, search, endpoints);

#[cfg(test)]
mod tests {
    use super::*;
    use openidea_plugin::mock::MockHost;

    const CAPS: &[&str] = &["storage", "project.read", "process:java", "clipboard", "vcs.read"];

    fn ok(stdout: &str) -> Result<ProcessOutput, Error> {
        Ok(ProcessOutput { status: Some(0), stdout: stdout.into(), stderr: String::new() })
    }

    fn cfg(home: &str) -> HomeConfig {
        HomeConfig { home: home.into(), ..HomeConfig::default() }
    }

    #[test]
    fn normalizes_and_validates_the_config() {
        let c = HomeConfig { home: " /h/home/ ".into(), hotwebs: "".into(), xmx: " 4g ".into(), ..Default::default() };
        let n = c.normalized().unwrap();
        assert_eq!((n.home.as_str(), n.hotwebs.as_str(), n.xmx.as_str()), ("/h/home", "nccloud,fs,yonbip", "4g"));
        assert!(cfg("").normalized().is_err());
        assert!(HomeConfig { xmx: "4gb".into(), ..cfg("/h") }.normalized().is_err());
        assert!(HomeConfig { xmx: "m".into(), ..cfg("/h") }.normalized().is_err());
        assert_eq!(HomeConfig { jdk17: "x".into(), ..cfg("/h") }.normalized().unwrap().jdk17, "auto");
    }

    #[test]
    fn builds_the_helper_command_line() {
        let c = HomeConfig { ex_modules: "a,b".into(), ..cfg("/h") };
        let args = sync_args("/p", &c, SyncParts { classpath: true, run_config: false });
        assert_eq!(&args[..5], ["sync", "--home", "/h", "--project", "/p"]);
        assert!(args.windows(2).any(|w| w == ["--exmodules", "a,b"]));
        assert_eq!(args.last().unwrap(), "--no-runconfig");
        let args = sync_args("/p", &cfg("/h"), SyncParts { classpath: true, run_config: true });
        assert!(!args.iter().any(|a| a.starts_with("--no-") || a == "--exmodules"));
    }

    #[test]
    fn reads_the_helper_answer() {
        let out = |stdout: &str, stderr: &str| ProcessOutput {
            status: Some(1),
            stdout: stdout.into(),
            stderr: stderr.into(),
        };
        assert_eq!(parse_helper_output(&out("noise\n{\"ok\":true,\"x\":1}\n", "")).unwrap()["x"], 1);
        let e = parse_helper_output(&out("{\"ok\":false,\"error\":\"坏 Home\"}", "")).unwrap_err();
        assert_eq!(error_text(&e), "坏 Home");
        let e = parse_helper_output(&out("", "java.lang.UnsupportedClassVersionError: ...")).unwrap_err();
        assert!(error_text(&e).contains("Java 8"));
        let e = parse_helper_output(&out("", "")).unwrap_err();
        assert!(error_text(&e).contains("设置 › 插件"));
    }

    #[test]
    fn update_classpath_runs_the_helper_with_the_saved_config() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        cfg("/h").save("/p").unwrap();
        host.on_process("java", |_, _| ok("{\"ok\":true,\"libraries\":7229,\"sources\":[\"c/src/public\"]}"));
        let listing = private_file("home-libraries", "/p", "json").unwrap();
        host::fs::write_file(&listing, r#"{"libraries":[{"name":"Ant_Library","classes":["/h/a.jar"],"sources":[]}]}"#).unwrap();
        let text = Studio.run_command("update-classpath", &host.invocation(), None).unwrap().unwrap();
        assert!(text.contains("7229") && text.contains("Libraries：1 组"), "{text}");
        let run = &host.process_runs()[0];
        assert_eq!(run.program, "java");
        assert_eq!(run.cwd.as_deref(), Some("/p"));
        assert!(run.args[2].ends_with(".jar"), "{:?}", run.args);
        assert_eq!(&run.args[3..6], ["sync", "--home", "/h"]);
        assert!(run.args.contains(&"--no-runconfig".to_owned()));
    }

    #[test]
    fn a_sync_writes_the_libraries_only_when_they_changed() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        cfg("/h").save("/p").unwrap();
        host.on_process("java", |_, _| ok("{\"ok\":true,\"libraries\":1,\"sources\":[]}"));
        let listing = private_file("home-libraries", "/p", "json").unwrap();
        host::fs::write_file(&listing, r#"{"libraries":[{"name":"Ant_Library","classes":["/h/a.jar"],"sources":[]}]}"#).unwrap();
        let old = "[languages.java]\njdk = \"/jdk8\"\n";
        host.add_file_bytes(".openidea/settings.toml", old.as_bytes());
        let writes = |host: &MockHost| -> Vec<Vec<String>> {
            host.process_runs().iter().map(|r| r.args[3..].to_vec()).filter(|a| a[0] == "write-settings").collect()
        };
        Studio.run_command("update-classpath", &host.invocation(), None).unwrap();
        let from = private_file("settings", "/p", "toml").unwrap();
        let hash = format!("{:016x}", fnv1a(old.as_bytes()));
        assert_eq!(writes(&host), [["write-settings", "--project", "/p", "--from", &from, "--expect", &hash]]);
        let new = host::fs::read_file(&from).unwrap();
        assert!(new.starts_with(old) && new.contains("/h/a.jar"), "{new}");

        // Already in the file: nothing is written. The run configuration alone never touches it.
        host.add_file_bytes(".openidea/settings.toml", new.as_bytes());
        Studio.run_command("update-classpath", &host.invocation(), None).unwrap();
        Studio.run_command("server-config", &host.invocation(), None).unwrap();
        assert_eq!(writes(&host).len(), 1);

        // A broken file is reported and left alone.
        host.add_file_bytes(".openidea/settings.toml", b"[oops\n");
        let e = Studio.run_command("update-classpath", &host.invocation(), None).unwrap_err();
        assert!(error_text(&e).contains("settings.toml"), "{e}");
        assert_eq!(writes(&host).len(), 1);
    }

    #[test]
    fn a_sync_sets_gbk_and_lists_the_files_in_another_encoding() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        cfg("/h").save("/p").unwrap();
        host.on_process("java", |_, _| {
            ok("{\"ok\":true,\"libraries\":1,\"sources\":[],\"encodings\":{\"gbk\":5,\"utf8\":1,\"main\":\"gbk\",\"others\":[\"so/A.java\"]}}")
        });
        let listing = private_file("home-libraries", "/p", "json").unwrap();
        host::fs::write_file(&listing, r#"{"libraries":[]}"#).unwrap();
        host.answer_next_prompt(None);
        let text = Studio.run_command("update-classpath", &host.invocation(), None).unwrap().unwrap();
        assert!(text.contains("设为 GBK") && text.contains("1 个文件是 UTF-8") && text.contains("· so/A.java"), "{text}");
        let new = host::fs::read_file(&private_file("settings", "/p", "toml").unwrap()).unwrap();
        assert_eq!(new, "[editor.encodings]\nproject = \"gbk\"\n");
        // Set once; a choice of the user's stays.
        host.add_file_bytes(".openidea/settings.toml", b"[editor.encodings]\nproject = \"utf-8\"\n");
        let text = Studio.run_command("update-classpath", &host.invocation(), None).unwrap().unwrap();
        assert!(!text.contains("设为 GBK"), "{text}");
        let writes = host.process_runs().iter().filter(|r| r.args[3] == "write-settings").count();
        assert_eq!(writes, 1);
        // Declined, or the project isn't GBK (never asked): no source is touched.
        assert!(!host.process_runs().iter().any(|r| r.args[3] == "convert-gbk"));
        // Nothing to say about sources in one encoding.
        assert!(encoding_notes(&json!({ "gbk": 5, "utf8": 0, "main": "gbk", "others": [] })).is_empty());
        assert!(encoding_notes(&Value::Null).is_empty());
    }

    #[test]
    fn a_sync_converts_utf8_files_once_the_user_agrees() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        cfg("/h").save("/p").unwrap();
        let listing = private_file("home-libraries", "/p", "json").unwrap();
        host::fs::write_file(&listing, r#"{"libraries":[]}"#).unwrap();
        host.add_file_bytes(".openidea/settings.toml", b"[editor.encodings]\nproject = \"GBK\"\n");
        let sync = r#"{"ok":true,"libraries":1,"sources":[],"encodings":{"gbk":5,"utf8":2,"main":"gbk","others":["so/A.java","so/B.java"],"escapedFiles":1,"escapedChars":44}}"#;
        host.on_process("java", move |args, stdin| {
            if args[3] != "convert-gbk" {
                return ok(sync);
            }
            assert_eq!(stdin, Some(r#"{"files":["so/A.java","so/B.java"]}"#));
            ok(r#"{"ok":true,"converted":2,"backup":"/p/.openidea/encoding-backup/x"}"#)
        });
        host.answer_next_prompt(Some(&[]));
        let text = Studio.run_command("update-classpath", &host.invocation(), None).unwrap().unwrap();
        assert!(text.contains("2 个 UTF-8 文件转换成 GBK") && text.contains("encoding-backup/x"), "{text}");
        assert!(!text.contains("unmappable"), "{text}");

        // A failure is told, the sync still counts.
        host.on_process("java", move |args, _| {
            if args[3] == "convert-gbk" { ok(r#"{"ok":false,"error":"已恢复所有文件"}"#) } else { ok(sync) }
        });
        host.answer_next_prompt(Some(&[]));
        let text = Studio.run_command("update-classpath", &host.invocation(), None).unwrap().unwrap();
        assert!(text.contains("没有转换成 GBK：已恢复所有文件") && text.contains("· so/B.java"), "{text}");

        let question = gbk_question(&serde_json::from_str::<Value>(sync).unwrap()["encodings"]).unwrap();
        assert!(question.contains("2 个 Java 文件") && question.contains("44 个") && question.contains(r"\u0e01"), "{question}");
        assert!(gbk_question(&json!({ "others": [] })).is_none() && gbk_question(&Value::Null).is_none());
    }

    #[test]
    fn the_summary_names_the_run_config_and_its_jdk() {
        let text = sync_summary(&json!({ "mainClass": "m", "javaCommand": "/jdk17/bin/java" }));
        assert!(text.contains("YonBIP高级版中间件") && text.contains("/jdk17/bin/java"), "{text}");
        let text = sync_summary(&json!({ "mainClass": "m", "javaCommand": "java" }));
        assert!(text.contains("Close Project"), "{text}");
        let same = sync_summary(&json!({ "mainClass": "m", "javaCommand": "java", "runConfigChanged": false }));
        assert!(!same.contains("Close Project"), "{same}");
        assert!(text.contains("项目 JDK"), "{text}");
    }

    #[test]
    fn legacy_settings_fill_the_defaults() {
        let c = HomeConfig::from_legacy(&json!({
            "home": "/Home/mixue2305", "hotwebs": "", "exModules": "", "xmx": "4096m",
            "vmExtra": "-Dnc.HomeFront=true -XX:CICompilerCount=4",
        }));
        assert_eq!(c.home, "/Home/mixue2305");
        assert_eq!(c.hotwebs, "nccloud,fs,yonbip");
        assert_eq!(c.xmx, "4096m");
        let args = sync_args("/p", &c.normalized().unwrap(), SyncParts { classpath: false, run_config: true });
        let i = args.iter().position(|a| a == "--vmextra").unwrap();
        assert_eq!(args[i + 1], "-Dnc.HomeFront=true -XX:CICompilerCount=4");
        assert!(HomeConfig { vm_extra: "oops".into(), ..cfg("/h") }.normalized().is_err());
    }

    #[test]
    fn the_dialog_starts_from_the_legacy_settings() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        host.on_process("java", |_, _| {
            ok("{\"ok\":true,\"found\":true,\"sources\":[\".idea/NCHomeConfigSetting.xml\"],\"config\":{\"home\":\"/old\",\"xmx\":\"4096m\"}}")
        });
        let reply = Studio.on_dialog_message(&json!({ "op": "ready" }), &host.invocation());
        assert_eq!(reply["saved"], json!(false));
        assert_eq!(reply["config"]["home"], json!("/old"));
        assert_eq!(reply["config"]["xmx"], json!("4096m"));
        assert_eq!(reply["legacy"][0], json!(".idea/NCHomeConfigSetting.xml"));
    }

    #[test]
    fn data_source_requests_go_to_the_helper_on_stdin() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        let seen = std::rc::Rc::new(std::cell::RefCell::new(None::<String>));
        let sink = seen.clone();
        host.on_process("java", move |_, stdin| {
            *sink.borrow_mut() = stdin.map(str::to_owned);
            ok("{\"ok\":true,\"millis\":12}")
        });
        let msg = json!({ "op": "db-test", "home": "/h", "name": "design", "password": "secret" });
        let reply = Studio.on_dialog_message(&msg, &host.invocation());
        assert_eq!(reply["ok"], json!(true), "{reply}");
        assert_eq!(reply["op"], json!("db-test"));
        let run = &host.process_runs()[0];
        assert_eq!(&run.args[3..6], ["db-test", "--home", "/h"]);
        assert!(!run.args.iter().any(|a| a.contains("secret")), "password on the command line: {:?}", run.args);
        let stdin: Value = serde_json::from_str(seen.borrow().as_deref().unwrap()).unwrap();
        assert_eq!(stdin, json!({ "name": "design", "password": "secret" }));
    }

    #[test]
    fn api_search_runs_the_helper_with_the_saved_home() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        cfg("/home").save("/p").unwrap();
        host.on_process("java", |_, _| {
            ok(r#"{"ok":true,"query":"a/b","total":1,"matches":1,"results":[{"path":"a/b","className":"x.Y","method":"m"}]}"#)
        });
        let reply = Studio.on_api_message(&json!({ "op": "api-find", "query": " --a/b " }), &host.invocation());
        assert_eq!(reply["ok"], json!(true), "{reply}");
        assert_eq!(reply["results"][0]["className"], json!("x.Y"));
        let run = host.process_runs().pop().unwrap();
        let args = run.args.join(" ");
        assert!(args.contains("api-find --home /home --project /p --query a/b"), "{args}");
        assert!(!args.contains("--refresh"));

        let reply = Studio.on_api_message(&json!({ "op": "api-find", "query": "a", "refresh": true }), &host.invocation());
        assert_eq!(reply["ok"], json!(true));
        assert!(host.process_runs().pop().unwrap().args.iter().any(|a| a == "--refresh"));
    }

    #[test]
    fn the_search_tab_reads_the_index_and_ranks_it() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        // No Home yet: the only item opens the Home dialog.
        let page = api_search_page("/p", "a", 50).unwrap();
        assert!(matches!(&page.items[0].target, SearchTarget::Command { id, .. } if id == "home-config"));

        cfg("/h").save("/p").unwrap();
        // No index yet: offer to build it.
        let page = api_search_page("/p", "uapbd/supplier/query", 50).unwrap();
        assert!(matches!(&page.items[0].target, SearchTarget::Command { id, .. } if id == "api-index"));

        let index = "#nccstudio-api 2\t/h\t/p\t3\n\
            uapbd/supplier/query\tPOST\tn.a.SynSupplierResource\tquerySupplier\t/h/modules/uapbd/lib/x.jar\t0\n\
            uapbd/suppliermanage/supplier/add\tPOST\tn.b.SuppliermanageResources\taddSupplier\t/p/uapbd/src/public/n/b/SuppliermanageResources.java\t45\n\
            pu/invoice/save\tPOST\tn.c.InvoiceResource\tsave\t/h/modules/pu/lib/y.jar\t0\n";
        host::fs::write_bytes(&api_index_path("/p").unwrap(), index.as_bytes()).unwrap();

        let page = api_search_page("/p", "http://h:7777/nccloud/api/uapbd/supplier/query?x=1", 50).unwrap();
        assert_eq!(page.items[0].title, "✓ POST /nccloud/api/uapbd/supplier/query");
        assert_eq!(
            page.items[0].target,
            SearchTarget::Command { id: "api-copy".into(), arg: Some("n.a.SynSupplierResource".into()) }
        );
        assert!(page.items.iter().all(|i| !i.title.contains("pu/invoice")));

        let page = api_search_page("/p", "uapbd/suppliermanage/supplier/add", 50).unwrap();
        match &page.items[0].target {
            SearchTarget::Location(l) => {
                assert_eq!(l.path, "/p/uapbd/src/public/n/b/SuppliermanageResources.java");
                assert_eq!(l.range.start.line, 44);
            }
            other => panic!("{other:?}"),
        }

        let gbk = index.replace("SuppliermanageResources.java\t45\n", "SuppliermanageResources.java\t45\tgbk\n");
        host::fs::write_bytes(&api_index_path("/p").unwrap(), gbk.as_bytes()).unwrap();
        let page = api_search_page("/p", "uapbd/suppliermanage/supplier/add", 50).unwrap();
        assert_eq!(
            page.items[0].target,
            SearchTarget::Command {
                id: "api-open".into(),
                arg: Some("45:/p/uapbd/src/public/n/b/SuppliermanageResources.java".into())
            }
        );

        let page = api_search_page("/p", "nothing/like/this", 50).unwrap();
        assert!(page.items[0].title.contains("没有找到"));

        // An index of another Home is rebuilt, not used.
        cfg("/other").save("/p").unwrap();
        let page = api_search_page("/p", "uapbd/supplier/query", 50).unwrap();
        assert!(matches!(&page.items[0].target, SearchTarget::Command { id, .. } if id == "api-index"));
    }

    #[test]
    fn index_and_copy_commands() {
        let host = MockHost::install().with_capabilities(&["storage", "project.read", "process:java", "clipboard"]);
        host.set_project_root(Some("/p"));
        cfg("/h").save("/p").unwrap();
        host.on_process("java", |_, _| ok("{\"ok\":true,\"total\":2334}"));
        let text = Studio.run_command("api-index", &host.invocation(), None).unwrap().unwrap();
        assert!(text.contains("2334"), "{text}");
        let args = host.process_runs().pop().unwrap().args;
        assert!(args.iter().any(|a| a == "api-export"));
        assert!(args.iter().any(|a| a.ends_with(".tsv")));

        let text = Studio.run_command("api-copy", &host.invocation(), Some("n.a.X")).unwrap().unwrap();
        assert_eq!(host.clipboard().as_deref(), Some("n.a.X"));
        assert!(text.contains("n.a.X"));
        assert!(Studio.run_command("api-copy", &host.invocation(), None).is_err());
    }

    #[test]
    fn project_endpoints_point_at_their_source_lines() {
        let v = json!({ "ok": true, "endpoints": [
            { "path": "a/b", "verb": "POST", "className": "x.Y", "method": "m", "file": "/p/Y.java", "line": 12 },
            { "path": "c", "verb": "", "className": "x.Z", "method": "", "file": "/p/Z.java", "line": 3 },
            { "path": "g", "verb": "GET", "className": "x.G", "method": "g", "file": "/p/G.java", "line": 3, "utf8": false }
        ]});
        let e = endpoints_from(&v);
        assert_eq!(e.len(), 2);
        assert_eq!(e[0].path, "/nccloud/api/a/b");
        assert_eq!(e[0].method.as_deref(), Some("POST"));
        assert_eq!(e[0].handler.as_deref(), Some("Y#m"));
        assert_eq!(e[0].location.range.start.line, 11);
        assert_eq!(e[1].method, None);
    }

    #[test]
    fn api_search_without_a_home_asks_for_one() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        let reply = Studio.on_api_message(&json!({ "op": "api-find", "query": "a/b" }), &host.invocation());
        assert_eq!(reply["ok"], json!(false));
        assert!(reply["error"].as_str().unwrap().contains("Home配置"));
        assert!(host.process_runs().is_empty());
    }

    #[test]
    fn without_a_config_the_dialog_opens() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        let text = Studio.run_command("server-config", &host.invocation(), None).unwrap().unwrap();
        assert!(text.contains("Home配置"));
        assert_eq!(host.revealed_views(), [HOME_DIALOG]);
        assert!(host.process_runs().is_empty());
    }

    #[test]
    fn the_dialog_saves_a_checked_home() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        let listing = private_file("home-libraries", "/p", "json").unwrap();
        host::fs::write_file(&listing, r#"{"libraries":[]}"#).unwrap();
        host.on_process("java", |args, _| {
            if args.iter().any(|a| a == "inspect") {
                ok("{\"ok\":true,\"mainClass\":\"m\",\"modules\":3}")
            } else {
                ok("{\"ok\":true,\"libraries\":5,\"sources\":[],\"mainClass\":\"m\"}")
            }
        });
        let mut studio = Studio;
        let save = json!({ "op": "save", "sync": true, "config": { "home": "/h", "xmx": "2g" } }).to_string();
        studio.handle(HOME_DIALOG, ViewEvent::Message(save), &host.invocation()).unwrap();
        let reply: Value = serde_json::from_str(&host.view_messages().pop().unwrap().1).unwrap();
        assert_eq!(reply["ok"], true, "{reply}");
        assert_eq!(HomeConfig::load("/p").unwrap().xmx, "2g");
        let runs = host.process_runs();
        assert_eq!(runs.len(), 3);
        assert!(runs[2].args.iter().any(|a| a == "api-export"), "the search index is refreshed with the class path");

        let ready = json!({ "op": "ready" }).to_string();
        studio.handle(HOME_DIALOG, ViewEvent::Message(ready), &host.invocation()).unwrap();
        let reply: Value = serde_json::from_str(&host.view_messages().pop().unwrap().1).unwrap();
        assert_eq!((reply["saved"].clone(), reply["config"]["home"].clone()), (json!(true), json!("/h")));
    }

    #[test]
    fn the_dialog_reports_a_bad_home_without_saving() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        host.on_process("java", |_, _| ok("{\"ok\":false,\"error\":\"不是有效的 YonBIP 高级版 Home\"}"));
        let save = json!({ "op": "save", "config": { "home": "/tmp" } }).to_string();
        Studio.handle(HOME_DIALOG, ViewEvent::Message(save), &host.invocation()).unwrap();
        let reply: Value = serde_json::from_str(&host.view_messages().pop().unwrap().1).unwrap();
        assert_eq!(reply["ok"], false);
        assert!(reply["error"].as_str().unwrap().contains("不是有效"));
        assert!(HomeConfig::load("/p").is_none());
    }

    #[test]
    fn copy_to_home_sends_the_selection_and_sums_up() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        cfg("/h").save("/p").unwrap();
        host.select_paths(&["/p/pu"]);
        let seen = Rc::new(RefCell::new(String::new()));
        let s2 = seen.clone();
        host.on_process("java", move |args, stdin| {
            assert!(args.iter().any(|a| a == "copy-config"));
            *s2.borrow_mut() = stdin.unwrap_or_default().to_owned();
            ok(r#"{"ok":true,"copied":2,"unchanged":3,"files":["modules/pu/META-INF/a.upm"],"more":1,"modules":["pu"],"skipped":[]}"#)
        });
        assert_eq!(Studio.run_command("copy-config", &host.invocation(), None).unwrap(), None);
        let text = host.notifications().pop().unwrap().body;
        assert_eq!(*seen.borrow(), r#"{"paths":["/p/pu"]}"#);
        assert!(text.contains("复制 2 个文件，3 个没有变化"), "{text}");
        assert!(text.contains("modules/pu/META-INF/a.upm"));
        assert!(text.contains("另有 1 个"));
        assert!(text.contains("重启"));
    }

    #[test]
    fn copy_to_home_without_a_home_opens_the_home_dialog() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        Studio.run_command("copy-resources", &host.invocation(), None).unwrap();
        assert_eq!(host.revealed_views(), [HOME_DIALOG]);
    }

    #[test]
    fn patch_export_opens_the_dialog_with_the_selection() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        Studio.run_command("patch-export", &host.invocation(), None).unwrap();
        assert_eq!(host.revealed_views(), [PATCH_DIALOG]);
        assert_eq!(host.storage()["patch-pending:/p"], r#"{"paths":["/p"],"source":"selection"}"#);
        host.select_paths(&["/p/pu/src", "/p/a.sql"]);
        Studio.run_command("patch-export", &host.invocation(), None).unwrap();
        assert!(host.storage()["patch-pending:/p"].contains(r#"["/p/pu/src","/p/a.sql"]"#));
    }

    #[test]
    fn commit_paths_leave_out_deletions_and_other_projects() {
        let change = |path: &str, status: &str| openidea_plugin::CommitChange {
            path: path.into(),
            status: status.into(),
            ..Default::default()
        };
        let changes = [change("/p/a.java", "modified"), change("/p/b.java", "deleted"), change("/q/c.java", "added"), change("/pp/d", "added")];
        assert_eq!(commit_paths("/p/", &changes), ["/p/a.java"]);
    }

    #[test]
    fn the_patch_dialog_plans_and_exports() {
        let host = MockHost::install().with_capabilities(CAPS);
        host.set_project_root(Some("/p"));
        cfg("/h").save("/p").unwrap();
        host.add_file_bytes(".openidea/settings.toml", b"[projectStructure]\ncompilerOutput = \"build\"\n");
        host.set_commit_draft(Some(openidea_plugin::CommitDraft {
            changes: vec![openidea_plugin::CommitChange { path: "/p/a.java".into(), status: "modified".into(), ..Default::default() }],
            ..Default::default()
        }));
        Studio.run_command("patch-export-commit", &host.invocation(), None).unwrap();
        host.on_process("java", |args, stdin| {
            let stdin = stdin.unwrap_or_default();
            if args[3] == "patch-plan" {
                assert_eq!(stdin, r#"{"outputs":["build/production/p"],"paths":["/p/a.java"]}"#);
                assert!(args.iter().any(|a| a == "--home"));
                return ok(r#"{"ok":true,"files":[],"modules":["pu"],"patchId":"x","stamp":"s"}"#);
            }
            assert!(args.iter().any(|a| a == "--home"));
            if !stdin.contains("overwrite") {
                return ok(r#"{"ok":false,"error":"已经有同名补丁：/out/a.zip。请改补丁名称。"}"#);
            }
            ok(r#"{"ok":true,"zip":"/out/a.zip","files":1}"#)
        });
        let ready = json!({ "op": "ready" }).to_string();
        Studio.handle(PATCH_DIALOG, ViewEvent::Message(ready), &host.invocation()).unwrap();
        let (_, reply) = host.view_messages().pop().unwrap();
        let reply: Value = serde_json::from_str(&reply).unwrap();
        assert_eq!(reply["ok"], json!(true), "{reply}");
        assert_eq!(reply["source"], json!("commit"));
        assert_eq!(reply["defaults"], json!({}));

        let export = json!({ "op": "export", "request": { "provider": "me", "department": "d", "exportPath": "/out" } });
        host.answer_next_prompt(Some(&[]));
        Studio.handle(PATCH_DIALOG, ViewEvent::Message(export.to_string()), &host.invocation()).unwrap();
        let (_, reply) = host.view_messages().pop().unwrap();
        let reply: Value = serde_json::from_str(&reply).unwrap();
        assert_eq!(reply["zip"], json!("/out/a.zip"), "{reply}");
        assert!(host.storage()[PATCH_DEFAULTS].contains(r#""provider":"me""#));

        // Old classes are exported only after a second yes.
        host.on_process("java", |_, stdin| {
            let req: Value = serde_json::from_str(stdin.unwrap()).unwrap();
            assert_eq!(req["outputs"], json!(["build/production/p"]));
            if req["overwrite"] != true {
                return ok(r#"{"ok":false,"error":"已经有同名补丁：/out/a.zip。请改补丁名称。"}"#);
            }
            if req["allowStale"] != true {
                return ok(r#"{"ok":false,"error":"以下文件的 class 比源码旧，可能没有重新编译：\n· pu/A.java"}"#);
            }
            ok(r#"{"ok":true,"zip":"/out/stale.zip","files":1}"#)
        });
        host.answer_next_prompt(Some(&[]));
        host.answer_next_prompt(Some(&[]));
        Studio.handle(PATCH_DIALOG, ViewEvent::Message(export.to_string()), &host.invocation()).unwrap();
        assert!(host.view_messages().pop().unwrap().1.contains("/out/stale.zip"));
        host.answer_next_prompt(Some(&[]));
        host.answer_next_prompt(None);
        Studio.handle(PATCH_DIALOG, ViewEvent::Message(export.to_string()), &host.invocation()).unwrap();
        assert!(host.view_messages().pop().unwrap().1.contains("已取消"));

        // Declining the overwrite cancels.
        host.answer_next_prompt(None);
        Studio.handle(PATCH_DIALOG, ViewEvent::Message(export.to_string()), &host.invocation()).unwrap();
        let (_, reply) = host.view_messages().pop().unwrap();
        assert!(reply.contains("已取消"), "{reply}");
    }
}
