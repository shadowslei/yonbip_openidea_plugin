//! The Home's libraries in OpenIDEA's Project Structure › Libraries.
//!
//! OpenIDEA's Java analyzer doesn't read `.classpath`: for a project without Maven or Gradle
//! it knows only the JDK and the libraries of the project's settings file
//! (`.openidea/settings.toml`, `projectStructure.libraries`). Those are also what the
//! Libraries page lists, what `${classpath}` of a run configuration gets, and what is still
//! there when the project is opened again. This module edits that list in the file's text.

use serde::Deserialize;
use toml_edit::{Array, ArrayOfTables, DocumentMut, InlineTable, Item, Table, TableLike, Value};

/// Starts the name of every library this plugin writes. Libraries named otherwise are the
/// user's and are never touched.
pub const PREFIX: &str = "YonBIP Home · ";

/// The project's settings file, relative to its root.
pub const SETTINGS_FILE: &str = ".openidea/settings.toml";

/// One library as the helper lists it (`sync --libraries-out`), without the prefix.
#[derive(Clone, Debug, Default, Deserialize, PartialEq, Eq)]
#[serde(default)]
pub struct Library {
    pub name: String,
    pub classes: Vec<String>,
    pub sources: Vec<String>,
}

#[derive(Deserialize)]
struct Listing {
    libraries: Vec<Library>,
}

/// The helper's `--libraries-out` file.
pub fn parse_listing(text: &str) -> Result<Vec<Library>, String> {
    serde_json::from_str::<Listing>(text).map(|l| l.libraries).map_err(|e| format!("读取 Home 类库清单失败：{e}"))
}

/// `text` (a settings.toml, empty when there is none) with this plugin's libraries replaced by
/// `libraries`, after the user's own. Everything else is kept as it is written. The same
/// libraries again give the same text.
pub fn merge(text: &str, libraries: &[Library]) -> Result<String, String> {
    let broken = |what: &str| format!("项目设置 {SETTINGS_FILE} {what}，没有写入 Libraries。请先修正这个文件。");
    let mut doc: DocumentMut = text.parse().map_err(|e| broken(&format!("不是有效的 TOML（{e}）")))?;

    if doc.get("projectStructure").is_none() {
        if libraries.is_empty() {
            return Ok(text.to_owned());
        }
        let mut table = Table::new();
        table.set_implicit(true);
        doc.insert("projectStructure", Item::Table(table));
    }
    let parent = doc.get_mut("projectStructure").expect("just ensured");
    let in_value = parent.is_value();
    let structure: &mut dyn TableLike =
        parent.as_table_like_mut().ok_or_else(|| broken("里的 projectStructure 不是表"))?;

    let empty = match structure.get_mut("libraries") {
        None if libraries.is_empty() => return Ok(text.to_owned()),
        None if in_value => {
            let mut array = Array::new();
            libraries.iter().for_each(|l| array.push(inline(l)));
            structure.insert("libraries", Item::Value(Value::Array(array)));
            false
        }
        None => {
            let mut tables = ArrayOfTables::new();
            libraries.iter().for_each(|l| tables.push(table(l)));
            structure.insert("libraries", Item::ArrayOfTables(tables));
            false
        }
        Some(Item::ArrayOfTables(tables)) => {
            tables.retain(|t| !ours(t.get("name").and_then(Item::as_str)));
            libraries.iter().for_each(|l| tables.push(table(l)));
            tables.is_empty()
        }
        // As the Settings dialog writes the list.
        Some(Item::Value(Value::Array(array))) => {
            array.retain(|v| !ours(v.as_inline_table().and_then(|t| t.get("name")).and_then(Value::as_str)));
            libraries.iter().for_each(|l| array.push(inline(l)));
            array.is_empty()
        }
        Some(_) => return Err(broken("里的 projectStructure.libraries 不是列表")),
    };
    if empty {
        structure.remove("libraries");
    }
    Ok(doc.to_string())
}

/// `text` (a settings.toml) with the project's encoding set to `label` (Settings › File
/// Encodings), which OpenIDEA also compiles with, unless the file names one already.
pub fn with_encoding(text: &str, label: &str) -> Result<String, String> {
    let broken = |what: &str| format!("项目设置 {SETTINGS_FILE} {what}，没有设置项目编码。请先修正这个文件。");
    let mut doc: DocumentMut = text.parse().map_err(|e| broken(&format!("不是有效的 TOML（{e}）")))?;
    let mut table: &mut dyn TableLike = doc.as_table_mut();
    for key in ["editor", "encodings"] {
        if table.get(key).is_none() {
            let mut new = Table::new();
            // `[editor.encodings]` needs no `[editor]` above it.
            new.set_implicit(key == "editor");
            table.insert(key, Item::Table(new));
        }
        table = table.get_mut(key).and_then(Item::as_table_like_mut).ok_or_else(|| broken(&format!("里的 {key} 不是表")))?;
    }
    if table.get("project").and_then(Item::as_str).is_some_and(|s| !s.trim().is_empty()) {
        return Ok(text.to_owned());
    }
    table.insert("project", toml_edit::value(label));
    Ok(doc.to_string())
}

/// Whether the project of `text` (a settings.toml) is set to GBK or one of its relatives.
pub fn is_gbk(text: &str) -> bool {
    let doc = text.parse::<DocumentMut>().ok();
    let label = doc.as_ref().and_then(|d| d.get("editor")?.get("encodings")?.get("project")?.as_str());
    label.is_some_and(|l| ["gbk", "gb2312", "gb18030", "x-gbk"].contains(&l.trim().to_ascii_lowercase().as_str()))
}

/// The class folders Project Structure names in `text` (a settings.toml): the project's compiler
/// output, where OpenIDEA builds into `production/<project folder>`, and the modules' own.
pub fn class_outputs(text: &str, root: &str) -> Vec<String> {
    let Ok(doc) = text.parse::<DocumentMut>() else { return Vec::new() };
    let Some(structure) = doc.get("projectStructure").and_then(Item::as_table_like) else { return Vec::new() };
    let output = |t: &dyn TableLike| {
        t.get("compilerOutput").and_then(Item::as_str).map(str::trim).filter(|s| !s.is_empty()).map(str::to_owned)
    };
    let name = root.trim_end_matches(['/', '\\']).rsplit(['/', '\\']).next().unwrap_or_default();
    let project = output(structure).map(|o| format!("{}/production/{name}", o.trim_end_matches(['/', '\\'])));
    let modules = structure.get("modules").and_then(Item::as_table_like);
    let modules = modules.into_iter().flat_map(|m| m.iter()).filter_map(|(_, m)| output(m.as_table_like()?));
    project.into_iter().chain(modules).collect()
}

fn ours(name: Option<&str>) -> bool {
    name.is_some_and(|n| n.starts_with(PREFIX))
}

/// One path per line, so that the file stays readable.
fn lines(paths: &[String]) -> Value {
    let mut array: Array = paths.iter().map(String::as_str).collect();
    array.iter_mut().for_each(|v| v.decor_mut().set_prefix("\n    "));
    if !array.is_empty() {
        array.set_trailing("\n");
        array.set_trailing_comma(true);
    }
    Value::Array(array)
}

fn table(library: &Library) -> Table {
    let mut t = Table::new();
    t.insert("name", toml_edit::value(format!("{PREFIX}{}", library.name)));
    t.insert("classes", Item::Value(lines(&library.classes)));
    if !library.sources.is_empty() {
        t.insert("sources", Item::Value(lines(&library.sources)));
    }
    t.insert("scope", toml_edit::value("compile"));
    t
}

fn inline(library: &Library) -> Value {
    let paths = |p: &[String]| Value::Array(p.iter().map(String::as_str).collect());
    let mut t = InlineTable::new();
    t.insert("name", format!("{PREFIX}{}", library.name).into());
    t.insert("classes", paths(&library.classes));
    t.insert("sources", paths(&library.sources));
    t.insert("javadocs", Value::Array(Array::new()));
    t.insert("scope", "compile".into());
    Value::InlineTable(t)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lib(name: &str, classes: &[&str]) -> Library {
        Library { name: name.into(), classes: classes.iter().map(|s| s.to_string()).collect(), sources: vec![] }
    }

    /// (name, classes) of every library in `text`, whichever way it is written.
    fn read(text: &str) -> Vec<(String, Vec<String>)> {
        let doc: DocumentMut = text.parse().unwrap();
        let Some(list) = doc.get("projectStructure").and_then(|p| p.get("libraries")) else { return vec![] };
        let list = match list {
            Item::ArrayOfTables(t) => t.clone().into_array(),
            other => other.as_array().unwrap().clone(),
        };
        list.iter()
            .map(|l| {
                let t = l.as_inline_table().unwrap();
                let classes = t.get("classes").unwrap().as_array().unwrap();
                (
                    t.get("name").unwrap().as_str().unwrap().to_owned(),
                    classes.iter().map(|c| c.as_str().unwrap().to_owned()).collect(),
                )
            })
            .collect()
    }

    const JAVA: &str = "# mine\n[languages.java]\njdk = \"/jdk8\" # keep\njdtlsJdk = \"\"\n";

    #[test]
    fn adds_the_libraries_and_keeps_the_rest_of_the_file() {
        for before in ["", JAVA] {
            let text = merge(before, &[lib("Ant_Library", &["/h/ant/a.jar"]), lib("resources", &["/h/resources"])]).unwrap();
            assert!(text.starts_with(before), "{text}");
            assert_eq!(
                read(&text),
                [
                    (format!("{PREFIX}Ant_Library"), vec!["/h/ant/a.jar".to_owned()]),
                    (format!("{PREFIX}resources"), vec!["/h/resources".to_owned()])
                ]
            );
        }
    }

    #[test]
    fn the_same_libraries_again_change_nothing() {
        let libs = [lib("A", &["/h/a.jar", "/h/b.jar"]), lib("B", &["/h/c"])];
        let inline = format!("{JAVA}\n[projectStructure]\nlibraries = [{{ name = \"own\", classes = [\"lib/x.jar\"] }}]\n");
        let tables = format!("{JAVA}\n[[projectStructure.libraries]]\nname = \"own\"\nclasses = [\"lib/x.jar\"]\n");
        for before in ["", JAVA, &inline, &tables, "projectStructure = { libraries = [] }\n"] {
            let once = merge(before, &libs).unwrap();
            assert_eq!(merge(&once, &libs).unwrap(), once);
            assert_eq!(read(&once).iter().filter(|(n, _)| n.starts_with(PREFIX)).count(), 2);
        }
    }

    #[test]
    fn another_home_replaces_the_old_entries_and_manual_libraries_stay() {
        let own = "{ name = \"own\", classes = [\"/old/mine.jar\"], scope = \"provided\" }";
        let inline = format!("[projectStructure]\nexcluded = [\"out\"]\nlibraries = [{own}]\n\n{JAVA}");
        let tables = format!(
            "[projectStructure]\nexcluded = [\"out\"]\n\n# by hand\n[[projectStructure.libraries]]\nname = \"own\"\nclasses = [\"/old/mine.jar\"]\nscope = \"provided\"\n\n{JAVA}"
        );
        for before in [&inline, &tables] {
            let old = merge(before, &[lib("A", &["/old/a.jar"]), lib("Gone", &["/old/g.jar"])]).unwrap();
            let new = merge(&old, &[lib("A", &["/new/a.jar"])]).unwrap();
            assert_eq!(
                read(&new),
                [("own".to_owned(), vec!["/old/mine.jar".to_owned()]), (format!("{PREFIX}A"), vec!["/new/a.jar".to_owned()])]
            );
            assert!(new.contains("excluded = [\"out\"]") && new.contains("scope = \"provided\"") && new.contains("# keep"), "{new}");
            // And without any Home library, the file is the user's again.
            assert_eq!(read(&merge(&new, &[]).unwrap()).len(), 1);
        }
        assert!(merge(&tables, &[lib("A", &["/a.jar"])]).unwrap().contains("# by hand"));
    }

    #[test]
    fn a_list_the_settings_dialog_saved_is_updated_too() {
        // OpenIDEA writes the whole list as one inline array, ours included.
        let saved = format!(
            "{JAVA}\n[projectStructure]\nlibraries = [{{ name = \"{PREFIX}A\", classes = [\"/old/a.jar\"], sources = [], javadocs = [], scope = \"compile\" }}, {{ name = \"own\", classes = [\"/m.jar\"], sources = [], javadocs = [], scope = \"compile\" }}]\n"
        );
        let text = merge(&saved, &[lib("A", &["/new/a.jar"])]).unwrap();
        assert_eq!(read(&text), [("own".into(), vec!["/m.jar".into()]), (format!("{PREFIX}A"), vec!["/new/a.jar".to_owned()])]);
    }

    #[test]
    fn a_file_that_cannot_be_edited_is_refused() {
        for bad in ["[editor\n", "projectStructure = 1\n", "[projectStructure]\nlibraries = \"x\"\n"] {
            assert!(merge(bad, &[lib("A", &["/a.jar"])]).unwrap_err().contains(SETTINGS_FILE));
        }
        assert_eq!(merge(JAVA, &[]).unwrap(), JAVA);
    }

    #[test]
    fn sets_the_encoding_only_when_the_project_has_none() {
        let encoding = |text: &str| -> String {
            let doc: DocumentMut = text.parse().unwrap();
            doc["editor"]["encodings"]["project"].as_str().unwrap().to_owned()
        };
        let editor = format!("{JAVA}\n[editor]\ntabSize = 2\n");
        for before in ["", JAVA, &editor, "editor = { tabSize = 2 }\n", "[editor.encodings]\nglobal = \"utf-8\"\n"] {
            let text = with_encoding(before, "gbk").unwrap();
            assert_eq!(encoding(&text), "gbk", "{text}");
            assert!(is_gbk(&text) && !is_gbk(before));
            assert_eq!(with_encoding(&text, "utf-8").unwrap(), text);
            assert!(!before.contains("tabSize") || text.contains("tabSize = 2"), "{text}");
            // Together with the libraries, in either order of syncs.
            let libs = [lib("A", &["/a.jar"])];
            let both = merge(&text, &libs).unwrap();
            assert_eq!((encoding(&both), read(&both).len()), ("gbk".to_owned(), 1));
            assert_eq!(merge(&with_encoding(&both, "gbk").unwrap(), &libs).unwrap(), both);
        }
        let own = "[editor.encodings]\nproject = \"utf-8\"\n";
        assert_eq!(with_encoding(own, "gbk").unwrap(), own);
        assert!(!is_gbk(own) && !is_gbk("[x\n") && is_gbk("editor.encodings.project = \"GB18030\"\n"));
        assert!(with_encoding("editor = 1\n", "gbk").is_err() && with_encoding("[x\n", "gbk").is_err());
    }

    #[test]
    fn finds_the_class_folders_project_structure_names() {
        assert!(class_outputs(JAVA, "/w/be").is_empty() && class_outputs("[x\n", "/w/be").is_empty());
        let text = "[projectStructure]\ncompilerOutput = \"build/\"\n[projectStructure.modules.\".\"]\ncompilerOutput = \"bin\"\n[projectStructure.modules.pu]\njdk = \"\"\n";
        assert_eq!(class_outputs(text, "/w/be/"), ["build/production/be", "bin"]);
        let inline = "projectStructure = { modules = { pu = { compilerOutput = \"/abs/pu\" } } }\n";
        assert_eq!(class_outputs(inline, "/w/be"), ["/abs/pu"]);
    }

    #[test]
    fn unusual_paths_survive() {
        let odd = "C:\\Home\\a \"b\"\\采购.jar";
        let libs = [Library { name: "A".into(), classes: vec![odd.into()], sources: vec!["/s.jar".into()] }];
        assert_eq!(read(&merge("", &libs).unwrap())[0].1, [odd]);
        assert_eq!(parse_listing(r#"{"libraries":[{"name":"A","classes":["/a.jar"],"sources":[]}]}"#).unwrap()[0], lib("A", &["/a.jar"]));
        assert!(parse_listing("").is_err());
    }
}
