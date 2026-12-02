package nccstudio;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Zed editor side: Zed extensions can add neither menus nor dialogs, so the
 * features run as project tasks (`.zed/tasks.json`, which print plain text to the
 * terminal) and as MCP tools ({@link Mcp}). Both read the project's settings from
 * `.zed/yonbip.json`.
 *
 *   zed-init      --project R [--home H]   write .zed/yonbip.json, .classpath, .zed/tasks.json, .zed/debug.json
 *   zed-classpath --project R              regenerate .classpath from the Home
 *   zed-run       --project R [--debug PORT] [--suspend]   run the middleware
 *   zed-copy      --project R --kind config|resources [--path P]
 *   zed-patch     --project R [--path P | --git] [--name N]
 *   zed-find      --project R --query Q
 *   zed-db        --project R [--test NAME]
 */
final class Zed {
    static final String CONFIG = ".zed/yonbip.json";
    static final String PREFIX = "YonBIP: ";
    private static final Pattern LIB = Pattern.compile("<classpathentry\\s+kind=\"lib\"\\s+path=\"([^\"]+)\"");

    private Zed() {}

    /** Runs a zed-* command, printing text; returns the exit code. */
    static int main(String[] args) {
        try {
            Map<String, String> flags = Main.parseFlags(args);
            String command = args[0];
            File project = Main.projectDir(flags);
            if ("zed-init".equals(command)) {
                System.out.println(init(project, flags.get("home")));
                return 0;
            }
            if ("zed-run".equals(command)) {
                return run(project, flags.get("debug"), flags.containsKey("suspend"));
            }
            Map<String, Object> config = config(project);
            if ("zed-classpath".equals(command)) {
                System.out.println(classpath(project, config));
            } else if ("zed-copy".equals(command)) {
                System.out.println(copy(project, config, Main.require(flags, "kind"), pathList(project, flags.get("path"))));
            } else if ("zed-patch".equals(command)) {
                List<String> paths = flags.containsKey("git") ? gitChanges(project) : pathList(project, flags.get("path"));
                Map<String, Object> req = new LinkedHashMap<String, Object>();
                if (flags.get("name") != null) {
                    req.put("patchName", flags.get("name"));
                }
                System.out.println(patch(project, config, paths.isEmpty() && !flags.containsKey("git")
                        ? Collections.singletonList(project.getPath()) : paths, req));
            } else if ("zed-find".equals(command)) {
                System.out.println(find(project, config, Main.require(flags, "query"), 15));
            } else if ("zed-db".equals(command)) {
                String test = flags.get("test");
                System.out.println(test == null ? datasources(config) : testDatasource(config, test));
            } else {
                throw new Main.UserError("未知命令：" + command);
            }
            return 0;
        } catch (Main.UserError e) {
            System.err.println("✗ " + e.getMessage());
            return 1;
        } catch (Exception e) {
            System.err.println("✗ " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return 1;
        }
    }

    // ---------------------------------------------------------------- settings

    @SuppressWarnings("unchecked")
    static Map<String, Object> config(File project) throws IOException {
        File f = new File(project, CONFIG);
        if (!f.isFile()) {
            throw new Main.UserError("这个项目还没有初始化：请先运行任务「" + PREFIX + "初始化」，"
                    + "或在 AI 助手里让它调用 yonbip_init_project（项目：" + project + "）");
        }
        Map<String, Object> m = JsonIn.object(ProjectFiles.read(f));
        if (JsonIn.str(m, "home").isEmpty()) {
            throw new Main.UserError("请在 " + f + " 里填写 home（YonBIP 高级版 Home 目录），再运行「" + PREFIX + "初始化」");
        }
        return m;
    }

    static Home home(Map<String, Object> config) {
        return Home.open(JsonIn.str(config, "home"));
    }

    static Settings settings(Map<String, Object> config, Home home) {
        Map<String, String> flags = new HashMap<String, String>();
        flags.put("hotwebs", JsonIn.str(config, "hotwebs"));
        flags.put("exmodules", JsonIn.str(config, "exModules"));
        flags.put("xmx", JsonIn.str(config, "xmx"));
        flags.put("java", JsonIn.str(config, "java"));
        flags.put("vmextra", JsonIn.str(config, "vmExtra"));
        return Settings.from(flags, home);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> patchDefaults(Map<String, Object> config) {
        Object p = config.get("patch");
        return p instanceof Map ? (Map<String, Object>) p : new LinkedHashMap<String, Object>();
    }

    static Map<String, Object> defaultConfig(String home) {
        Map<String, Object> c = new LinkedHashMap<String, Object>();
        c.put("home", home == null ? "" : home);
        c.put("hotwebs", Settings.DEFAULT_HOTWEBS);
        c.put("exModules", "");
        c.put("xmx", "1024m");
        c.put("java", "auto");
        c.put("vmExtra", "");
        c.put("debugPort", 5005);
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("provider", "yonyou");
        p.put("department", "");
        p.put("exportPath", "");
        p.put("includeSrc", Boolean.TRUE);
        p.put("patchType", "BUG修复补丁");
        p.put("priority", "");
        p.put("applyVersion", "1811,1903,2005,2105,2111,2305");
        p.put("canAppliedOS", "Linux,Windows,AIX,Solaris");
        p.put("canAppliedMiddleware", "Weblogic,Websphere 7.0,Yonyou Middleware V5,Yonyou Middleware V6");
        p.put("canAppliedDB", "DB2 V9.7,SQL Server 2008 R2,Oracle 10,Oracle 11");
        p.put("needDeploy", Boolean.FALSE);
        p.put("rebuildAppletJar", Boolean.FALSE);
        p.put("keyword", "");
        p.put("referPatch", "");
        p.put("relyPatch", "");
        c.put("patch", p);
        return c;
    }

    // ---------------------------------------------------------------- init

    @SuppressWarnings("unchecked")
    static String init(File project, String homeArg) throws IOException {
        File cfgFile = new File(project, CONFIG);
        Map<String, Object> config;
        List<String> lines = new ArrayList<String>();
        if (cfgFile.isFile()) {
            config = JsonIn.object(ProjectFiles.read(cfgFile));
            Map<String, Object> defaults = defaultConfig(null);
            for (Map.Entry<String, Object> e : defaults.entrySet()) {
                if (!config.containsKey(e.getKey())) {
                    config.put(e.getKey(), e.getValue());
                }
            }
        } else {
            config = defaultConfig(null);
            // Settings the original IDEA plugin left in the project.
            Map<String, Object> legacy = JsonIn.object(Legacy.read(project).toString());
            if (Boolean.TRUE.equals(legacy.get("found")) && legacy.get("config") instanceof Map) {
                Map<String, Object> lc = (Map<String, Object>) legacy.get("config");
                for (String k : new String[] {"home", "hotwebs", "exModules", "xmx"}) {
                    if (!JsonIn.str(lc, k).isEmpty()) {
                        config.put(k, JsonIn.str(lc, k));
                    }
                }
                lines.add("已从原 IDEA 插件的配置读取 Home：" + JsonIn.str(config, "home"));
            }
        }
        if (homeArg != null && !homeArg.trim().isEmpty()) {
            config.put("home", homeArg.trim());
        }
        String home = JsonIn.str(config, "home");
        Home h = home.isEmpty() ? null : Home.open(home); // validates before anything is written
        writeText(cfgFile, Json.pretty(config));
        lines.add("配置：" + cfgFile);

        File jar = installJar();
        String java = new File(System.getProperty("java.home"), "bin/java").getPath();
        writeTasks(project, java, jar);
        lines.add("任务：" + new File(project, ".zed/tasks.json") + "（命令面板 task: spawn，名字以「" + PREFIX + "」开头）");
        if (h == null) {
            lines.add("");
            lines.add("还没有 Home：请在 " + cfgFile + " 里填写 home，然后再运行一次「" + PREFIX + "初始化」。");
            return join(lines);
        }
        Settings settings = settings(config, h);
        writeDebug(project, h, settings, intOf(config.get("debugPort"), 5005));
        lines.add("调试：" + new File(project, ".zed/debug.json") + "（Debug 面板里选「" + PREFIX + "调试中间件」）");
        lines.add(classpath(project, config));
        lines.add("");
        lines.add("Zed 的 Java 扩展（jdtls）会读取 .classpath：如果补全里还没有 Home 的类，请执行 editor: restart language server。");
        return join(lines);
    }

    /** A stable copy of this jar for the tasks (the extension's copy changes with each version). */
    static File installJar() throws IOException {
        File self;
        try {
            self = new File(Zed.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (Exception e) {
            throw new IOException("找不到辅助程序 jar：" + e.getMessage());
        }
        File dir = new File(System.getProperty("user.home"), ".nccstudio/zed");
        File target = new File(dir, "nccstudio-helper.jar");
        if (self.isFile() && !self.getCanonicalFile().equals(target.getCanonicalFile())) {
            HomeCopy.write(self, target);
        }
        return target;
    }

    private static void writeTasks(File project, String java, File jar) throws IOException {
        List<Object> tasks = new ArrayList<Object>();
        String[] base = {"-Dfile.encoding=UTF-8", "-jar", jar.getPath()};
        tasks.add(task("启动中间件", java, base, "zed-run", "--project", "$ZED_WORKTREE_ROOT"));
        tasks.add(task("启动中间件（调试端口 5005，可附加调试）", java, base, "zed-run", "--project", "$ZED_WORKTREE_ROOT", "--debug", "5005"));
        tasks.add(task("更新Home类路径", java, base, "zed-classpath", "--project", "$ZED_WORKTREE_ROOT"));
        tasks.add(task("复制鉴权、upm、rest文件到Home（当前文件所在组件）", java, base, "zed-copy", "--project", "$ZED_WORKTREE_ROOT", "--kind", "config", "--path", "$ZED_DIRNAME"));
        tasks.add(task("复制鉴权、upm、rest文件到Home（整个项目）", java, base, "zed-copy", "--project", "$ZED_WORKTREE_ROOT", "--kind", "config"));
        tasks.add(task("复制resources目录下文件到Home（当前文件所在组件）", java, base, "zed-copy", "--project", "$ZED_WORKTREE_ROOT", "--kind", "resources", "--path", "$ZED_DIRNAME"));
        tasks.add(task("复制resources目录下文件到Home（整个项目）", java, base, "zed-copy", "--project", "$ZED_WORKTREE_ROOT", "--kind", "resources"));
        tasks.add(task("导出补丁包（当前文件）", java, base, "zed-patch", "--project", "$ZED_WORKTREE_ROOT", "--path", "$ZED_FILE"));
        tasks.add(task("导出补丁包（当前文件所在目录）", java, base, "zed-patch", "--project", "$ZED_WORKTREE_ROOT", "--path", "$ZED_DIRNAME"));
        tasks.add(task("导出补丁包（Git 未提交的修改）", java, base, "zed-patch", "--project", "$ZED_WORKTREE_ROOT", "--git"));
        tasks.add(task("按接口地址查找类（选中的文字）", java, base, "zed-find", "--project", "$ZED_WORKTREE_ROOT", "--query", "$ZED_SELECTED_TEXT"));
        tasks.add(task("数据源列表", java, base, "zed-db", "--project", "$ZED_WORKTREE_ROOT"));
        tasks.add(task("初始化", java, base, "zed-init", "--project", "$ZED_WORKTREE_ROOT"));
        merge(new File(project, ".zed/tasks.json"), tasks);
    }

    private static Map<String, Object> task(String label, String java, String[] base, String... args) {
        Map<String, Object> t = new LinkedHashMap<String, Object>();
        t.put("label", PREFIX + label);
        t.put("command", java);
        List<String> a = new ArrayList<String>(Arrays.asList(base));
        a.addAll(Arrays.asList(args));
        t.put("args", a);
        t.put("cwd", "$ZED_WORKTREE_ROOT");
        t.put("use_new_terminal", Boolean.FALSE);
        t.put("allow_concurrent_runs", Boolean.FALSE);
        t.put("reveal", "always");
        return t;
    }

    private static void writeDebug(File project, Home home, Settings settings, int port) throws IOException {
        List<Object> configs = new ArrayList<Object>();
        Map<String, Object> launch = new LinkedHashMap<String, Object>();
        launch.put("label", PREFIX + "调试中间件");
        launch.put("adapter", "Java");
        launch.put("request", "launch");
        launch.put("mainClass", home.mainClass());
        launch.put("vmArgs", settings.vmOptions(home));
        launch.put("classPaths", Collections.singletonList("$Auto"));
        launch.put("cwd", ProjectFiles.slashes(home.dir.getPath()));
        if (!"java".equals(settings.javaCommand)) {
            launch.put("javaExec", settings.javaCommand);
        }
        launch.put("console", "integratedTerminal");
        configs.add(launch);
        Map<String, Object> attach = new LinkedHashMap<String, Object>();
        attach.put("label", PREFIX + "附加到中间件（端口 " + port + "）");
        attach.put("adapter", "Java");
        attach.put("request", "attach");
        attach.put("hostName", "localhost");
        attach.put("port", port);
        configs.add(attach);
        merge(new File(project, ".zed/debug.json"), configs);
    }

    /** Replaces our entries (label starting with {@link #PREFIX}) and keeps the user's own. */
    @SuppressWarnings("unchecked")
    private static void merge(File file, List<Object> ours) throws IOException {
        List<Object> out = new ArrayList<Object>();
        if (file.isFile()) {
            String text = ProjectFiles.read(file);
            List<Object> old;
            try {
                old = (List<Object>) JsonIn.object("{\"a\":" + text + "}").get("a");
            } catch (RuntimeException e) {
                File bak = new File(file.getPath() + ".bak");
                HomeCopy.write(file, bak);
                old = new ArrayList<Object>();
            }
            if (old != null) {
                for (Object o : old) {
                    if (!(o instanceof Map) || !JsonIn.str((Map<String, Object>) o, "label").startsWith(PREFIX)) {
                        out.add(o);
                    }
                }
            }
        }
        out.addAll(ours);
        writeText(file, Json.pretty(out));
    }

    // ---------------------------------------------------------------- features

    static String classpath(File project, Map<String, Object> config) throws IOException {
        Home home = home(config);
        List<Classpath.Entry> libraries = Classpath.collect(home);
        ProjectFiles.Written written = ProjectFiles.writeEclipse(project, libraries);
        String s = "已更新 .classpath：" + written.sources.size() + " 个源码目录，" + libraries.size() + " 个 Home 类库。";
        if (written.backup != null) {
            s += "\n原 .classpath 已备份为 " + written.backup;
        }
        return s;
    }

    static String copy(File project, Map<String, Object> config, String kind, List<String> paths) throws IOException {
        Home home = home(config);
        Json r;
        String title;
        if ("config".equals(kind)) {
            r = HomeCopy.config(home, project, paths);
            title = "复制鉴权、upm、rest文件到Home";
        } else if ("resources".equals(kind)) {
            r = HomeCopy.resources(home, project, paths);
            title = "复制resources目录下文件到Home";
        } else {
            throw new Main.UserError("kind 只能是 config 或 resources");
        }
        Map<String, Object> v = JsonIn.object(r.toString());
        List<String> lines = new ArrayList<String>();
        lines.add(title + "：复制 " + JsonIn.str(v, "copied") + " 个文件，" + JsonIn.str(v, "unchanged")
                + " 个没有变化（组件：" + joinList(v.get("modules"), "、") + "）");
        for (Object f : list(v.get("files"))) {
            lines.add("  " + home.dir.getPath() + "/" + f);
        }
        if (intOf(v.get("more"), 0) > 0) {
            lines.add("  …… 另有 " + v.get("more") + " 个");
        }
        for (Object s : list(v.get("skipped"))) {
            lines.add(String.valueOf(s));
        }
        if (intOf(v.get("copied"), 0) > 0) {
            lines.add("中间件正在运行时，请重启后生效。");
        }
        return join(lines);
    }

    /** `req` may preset any patch field (patchName, patchDesc, bugs, ...). */
    static String patch(File project, Map<String, Object> config, List<String> paths, Map<String, Object> req)
            throws IOException {
        if (paths.isEmpty()) {
            throw new Main.UserError("没有要导出的文件（Git 没有未提交的修改）");
        }
        Map<String, Object> r = new LinkedHashMap<String, Object>(patchDefaults(config));
        r.putAll(req);
        String provider = JsonIn.str(r, "provider").isEmpty() ? "yonyou" : JsonIn.str(r, "provider");
        r.put("provider", provider);
        if (JsonIn.str(r, "department").isEmpty()) {
            throw new Main.UserError("请在 " + new File(project, CONFIG) + " 的 patch.department 填写提供者部门");
        }
        if (JsonIn.str(r, "patchName").isEmpty()) {
            r.put("patchName", "patch_补丁_V1_" + provider + "_" + new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date()));
        }
        if (JsonIn.str(r, "patchId").isEmpty()) {
            r.put("patchId", UUID.randomUUID().toString());
        }
        if (JsonIn.str(r, "exportPath").isEmpty()) {
            File out = new File(project, "out/patches");
            if (!out.isDirectory() && !out.mkdirs()) {
                throw new IOException("无法创建目录 " + out);
            }
            r.put("exportPath", out.getPath());
        }
        List<Object> files = new ArrayList<Object>();
        for (String p : paths) {
            Map<String, Object> f = new LinkedHashMap<String, Object>();
            f.put("path", p);
            f.put("module", "");
            files.add(f);
        }
        r.put("files", files);
        Map<String, Object> v = JsonIn.object(Patch.export(home(config), project, r).toString());
        List<String> lines = new ArrayList<String>();
        lines.add("补丁已导出：" + v.get("zip"));
        lines.add(v.get("files") + " 个文件（其中 class " + v.get("classes") + " 个），模块：" + joinList(v.get("modules"), "、"));
        List<Object> warnings = list(v.get("warnings"));
        if (!warnings.isEmpty()) {
            lines.add("注意：");
            for (Object w : warnings) {
                lines.add("  · " + w);
            }
        }
        return join(lines);
    }

    static String find(File project, Map<String, Object> config, String query, int limit) throws IOException {
        if (query.trim().isEmpty()) {
            throw new Main.UserError("请先选中接口地址、action 名或类名，再运行这个任务");
        }
        Map<String, Object> v = JsonIn.object(ApiIndex.find(home(config), project, query, false, null).toString());
        List<Object> results = list(v.get("results"));
        List<String> lines = new ArrayList<String>();
        lines.add("「" + query.trim() + "」：" + v.get("matches") + " 个匹配（共 " + v.get("total") + " 个接口/action）");
        int n = 0;
        for (Object o : results) {
            if (n++ >= limit) {
                lines.add("…… 只列出前 " + limit + " 个");
                break;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> r = (Map<String, Object>) o;
            String kind = ApiIndex.ACTION.equals(JsonIn.str(r, "verb")) ? "前端" : JsonIn.str(r, "verb");
            String label = JsonIn.str(r, "label");
            lines.add("");
            lines.add(kind + "  " + JsonIn.str(r, "url") + (label.isEmpty() ? "" : "  " + label));
            lines.add("    " + JsonIn.str(r, "className") + (JsonIn.str(r, "method").isEmpty() ? "" : "." + JsonIn.str(r, "method")));
            String where = JsonIn.str(r, "where");
            if (Boolean.TRUE.equals(r.get("source"))) {
                lines.add("    " + where + ":" + JsonIn.str(r, "line"));
            } else {
                lines.add("    （Home：" + where + "）");
            }
        }
        return join(lines);
    }

    static String datasources(Map<String, Object> config) throws Exception {
        Map<String, Object> v = JsonIn.object(new Datasources(home(config)).list().toString());
        List<String> lines = new ArrayList<String>();
        lines.add("数据源（" + v.get("propFile") + "）：");
        for (Object o : list(v.get("dataSources"))) {
            @SuppressWarnings("unchecked")
            Map<String, Object> d = (Map<String, Object>) o;
            String name = JsonIn.str(d, "name");
            String mark = name.equals(JsonIn.str(v, "security")) ? "（securityDataSource）" : "";
            lines.add("  " + name + mark + "  " + JsonIn.str(d, "type") + "  " + JsonIn.str(d, "user") + "@" + JsonIn.str(d, "url"));
        }
        if (!JsonIn.str(v, "base").isEmpty()) {
            lines.add("基准库：" + v.get("base"));
        }
        return join(lines);
    }

    @SuppressWarnings("unchecked")
    static String testDatasource(Map<String, Object> config, String name) throws Exception {
        Datasources ds = new Datasources(home(config));
        Map<String, Object> v = JsonIn.object(ds.list().toString());
        for (Object o : list(v.get("dataSources"))) {
            Map<String, Object> d = (Map<String, Object>) o;
            if (name.equals(JsonIn.str(d, "name"))) {
                Map<String, Object> req = new LinkedHashMap<String, Object>(d);
                req.put("password", ""); // the stored one
                Map<String, Object> r = JsonIn.object(ds.test(req).toString());
                return "数据源 " + name + " 连接成功（" + r.get("millis") + " ms）：" + r.get("url");
            }
        }
        throw new Main.UserError("没有名为 " + name + " 的数据源");
    }

    /** Runs the middleware in the foreground with the project's .classpath. */
    static int run(File project, String debugPort, boolean suspend) throws Exception {
        Map<String, Object> config = config(project);
        Home home = home(config);
        Settings settings = settings(config, home);
        File cp = new File(project, ".classpath");
        if (!cp.isFile()) {
            throw new Main.UserError("没有 .classpath：请先运行「" + PREFIX + "更新Home类路径」");
        }
        StringBuilder classpath = new StringBuilder();
        File output = Patch.outputDir(project);
        if (!output.isDirectory()) {
            System.err.println("提示：编译输出目录 " + output + " 不存在，项目里的类不会加载（Zed 的 Java 扩展编译后才会生成）。");
        }
        classpath.append(output.getPath());
        Matcher m = LIB.matcher(ProjectFiles.read(cp));
        while (m.find()) {
            classpath.append(File.pathSeparatorChar).append(m.group(1).replace("&amp;", "&"));
        }
        List<String> cmd = new ArrayList<String>();
        cmd.add(settings.javaCommand);
        cmd.addAll(settings.vmOptions(home));
        if (debugPort != null && !"true".equals(debugPort)) {
            cmd.add("-agentlib:jdwp=transport=dt_socket,server=y,suspend=" + (suspend ? "y" : "n")
                    + ",address=127.0.0.1:" + debugPort);
        }
        cmd.add(home.mainClass());
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(home.dir).inheritIO();
        // Thousands of Home jars: through the environment instead of a huge command line.
        pb.environment().put("CLASSPATH", classpath.toString());
        System.out.println("启动 YonBIP 高级版中间件：" + home.dir + "（" + home.mainClass() + "）");
        if (debugPort != null && !"true".equals(debugPort)) {
            System.out.println("调试端口 " + debugPort + "：在 Debug 面板选「" + PREFIX + "附加到中间件」。");
        }
        final Process p = pb.start();
        Runtime.getRuntime().addShutdownHook(new Thread() {
            @Override
            public void run() {
                p.destroy();
            }
        });
        return p.waitFor();
    }

    // ---------------------------------------------------------------- git

    /** Files changed against HEAD (staged or not), without deletions and untracked files. */
    static List<String> gitChanges(File project) throws IOException, InterruptedException {
        String top = git(project, "rev-parse", "--show-toplevel").trim();
        if (top.isEmpty()) {
            throw new Main.UserError("这个项目不在 Git 仓库里");
        }
        List<String> out = new ArrayList<String>();
        String root = project.getCanonicalPath() + File.separator;
        for (String line : git(project, "status", "--porcelain=v1", "--untracked-files=no").split("\n")) {
            if (line.length() < 4 || line.charAt(0) == 'D' || line.charAt(1) == 'D') {
                continue;
            }
            String path = line.substring(3);
            int arrow = path.indexOf(" -> ");
            if (arrow >= 0) {
                path = path.substring(arrow + 4);
            }
            if (path.startsWith("\"") && path.endsWith("\"")) {
                path = path.substring(1, path.length() - 1);
            }
            File f = new File(top, path);
            if (f.exists() && f.getCanonicalPath().startsWith(root)) {
                out.add(f.getPath());
            }
        }
        return out;
    }

    private static String git(File dir, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<String>();
        cmd.add("git");
        cmd.add("-c");
        cmd.add("core.quotePath=false");
        cmd.addAll(Arrays.asList(args));
        Process p = new ProcessBuilder(cmd).directory(dir).redirectErrorStream(true).start();
        StringBuilder sb = new StringBuilder();
        BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
        for (String l; (l = r.readLine()) != null; ) {
            sb.append(l).append('\n');
        }
        if (p.waitFor() != 0) {
            throw new Main.UserError("git " + args[0] + " 失败：" + sb.toString().trim());
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- small helpers

    /** `--path` of a task: none, or the project itself, means the whole project. */
    static List<String> pathList(File project, String path) throws IOException {
        if (path == null || path.trim().isEmpty() || path.startsWith("$ZED_")) {
            return new ArrayList<String>();
        }
        File f = new File(path.trim()).getAbsoluteFile();
        if (f.getCanonicalFile().equals(project.getCanonicalFile())) {
            return new ArrayList<String>();
        }
        return new ArrayList<String>(Collections.singletonList(f.getPath()));
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object v) {
        return v instanceof List ? (List<Object>) v : new ArrayList<Object>();
    }

    static String joinList(Object v, String sep) {
        StringBuilder sb = new StringBuilder();
        for (Object o : list(v)) {
            sb.append(sb.length() == 0 ? "" : sep).append(o);
        }
        return sb.toString();
    }

    static int intOf(Object v, int d) {
        try {
            return v == null ? d : new java.math.BigDecimal(String.valueOf(v)).intValue();
        } catch (NumberFormatException e) {
            return d;
        }
    }

    private static String join(List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            sb.append(sb.length() == 0 ? "" : "\n").append(l);
        }
        return sb.toString();
    }

    private static void writeText(File f, String text) throws IOException {
        File dir = f.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("无法创建目录 " + dir);
        }
        java.io.Writer w = new java.io.OutputStreamWriter(new java.io.FileOutputStream(f), "UTF-8");
        try {
            w.write(text);
        } finally {
            w.close();
        }
    }

    static String readAll(File f) throws IOException {
        return new String(ApiIndex.readAll(new FileInputStream(f)), "UTF-8");
    }
}
