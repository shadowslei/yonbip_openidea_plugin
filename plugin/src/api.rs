//! The REST index the helper writes (`api-export`), read and matched here so a
//! Search Everywhere query answers well inside its two-second budget.

/// One endpoint of the index.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Api {
    /// Normalized: no leading slash, no `nccloud/api` prefix.
    pub path: String,
    pub verb: String,
    pub class_name: String,
    pub method: String,
    /// The source file, or the jar / class folder it was compiled into.
    pub location: String,
    /// One-based source line; 0 for compiled classes.
    pub line: u32,
    /// The source is UTF-8 text (OpenIDEA rejects locations in other encodings).
    pub utf8: bool,
    /// A front-end action's `<label>`; empty for REST resources.
    pub label: String,
}

/// The verb of a front-end action (`yyconfig/.../action/*.xml`).
pub const ACTION: &str = "ACTION";

impl Api {
    pub fn simple_class(&self) -> &str {
        self.class_name.rsplit('.').next().unwrap_or(&self.class_name)
    }

    pub fn is_action(&self) -> bool {
        self.verb == ACTION
    }

    /// The address the browser requests.
    pub fn url(&self) -> String {
        if self.is_action() {
            format!("/nccloud/{}.do", self.path)
        } else {
            format!("/nccloud/api/{}", self.path)
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Index {
    pub home: String,
    pub project: String,
    pub apis: Vec<Api>,
}

pub const HEADER: &str = "#nccstudio-api 2";

/// Parses the helper's TSV; `None` when it isn't one.
pub fn parse(text: &str) -> Option<Index> {
    let mut lines = text.lines();
    let head: Vec<&str> = lines.next()?.split('\t').collect();
    if head.first() != Some(&HEADER) || head.len() < 3 {
        return None;
    }
    let mut index = Index { home: head[1].to_owned(), project: head[2].to_owned(), apis: Vec::new() };
    for line in lines {
        let f: Vec<&str> = line.split('\t').collect();
        if f.len() < 6 {
            continue;
        }
        index.apis.push(Api {
            path: f[0].to_owned(),
            verb: f[1].to_owned(),
            class_name: f[2].to_owned(),
            method: f[3].to_owned(),
            location: f[4].to_owned(),
            line: f[5].parse().unwrap_or(0),
            utf8: f.get(6).is_none_or(|e| *e != "gbk"),
            label: f.get(7).map(|l| l.to_string()).unwrap_or_default(),
        });
    }
    Some(index)
}

/// `http://host:port/nccloud/api/a/b?x` → `a/b`, `/nccloud/a/b/c.do` → `a/b/c`
/// (as the helper normalizes).
pub fn normalize(query: &str) -> String {
    let mut s = query.trim();
    if let Some(i) = s.find("://") {
        let rest = &s[i + 3..];
        s = rest.find('/').map_or("", |j| &rest[j..]);
    }
    if let Some(i) = s.find(['?', '#']) {
        s = &s[..i];
    }
    let joined = s.replace('\\', "/");
    let mut parts: Vec<&str> = joined.split('/').filter(|p| !p.is_empty()).collect();
    if parts.len() >= 2 && parts[0].eq_ignore_ascii_case("nccloud") && parts[1].eq_ignore_ascii_case("api") {
        parts.drain(..2);
    } else if !parts.is_empty() && parts[0].eq_ignore_ascii_case("nccloud") {
        parts.remove(0);
    }
    let mut joined = parts.join("/");
    // Compare bytes, not a `str` slice: a query ending in a multi-byte character
    // (`查询供应商`) has no char boundary at `len - 3`. Once the last three bytes are
    // the ASCII `.do`, `len - 3` is a boundary and truncating there is safe.
    let n = joined.len();
    if n > 3 && joined.as_bytes()[n - 3..].eq_ignore_ascii_case(b".do") {
        joined.truncate(n - 3);
    }
    joined
}

/// An action name typed with dots (`pu.est.queryfeeexp`) as a path.
pub fn dotted(q: &str) -> Option<String> {
    (!q.contains('/') && q.find('.').is_some_and(|i| i > 0) && !q.ends_with('.')).then(|| q.replace('.', "/"))
}

/// Relevance of `api` for the normalized, lower-cased query; 0 is no match.
pub fn score(q: &str, api: &Api) -> u32 {
    if q.is_empty() {
        return 0;
    }
    let p = api.path.to_lowercase();
    if p == q {
        return 1000;
    }
    if p.ends_with(&format!("/{q}")) || q.ends_with(&format!("/{p}")) {
        return 900;
    }
    if p.contains(q) {
        return 800;
    }
    let m = api.method.to_lowercase();
    let simple = api.simple_class().to_lowercase();
    if !q.contains('/') {
        let class = api.class_name.to_lowercase();
        if m == q || simple == q || class == q {
            return 700;
        }
        if m.contains(q) || simple.contains(q) || (q.find('.').is_some_and(|i| i > 0) && class.contains(q)) {
            return 500;
        }
        return 0;
    }
    let segs: Vec<&str> = q.split('/').filter(|s| !s.is_empty()).collect();
    let path_segs: Vec<&str> = p.split('/').collect();
    let (mut hit, mut weight) = (0u32, 0u32);
    for (i, s) in segs.iter().enumerate() {
        let last = i + 1 == segs.len();
        if path_segs.contains(s) {
            hit += 1;
            weight += if last { 3 } else { 2 };
        } else if *s == m || *s == simple {
            hit += 1;
            weight += 4;
        } else if s.len() >= 4 && p.contains(s) {
            hit += 1;
            weight += 2;
        } else if s.len() >= 4 && (m.contains(s) || simple.contains(s)) {
            hit += 1;
            weight += 1;
        }
    }
    let n = segs.len() as u32;
    if n == 0 || hit * 2 < n || weight < 3 {
        return 0;
    }
    100 + weight * 40 / n + hit
}

/// The best matches, best first, and how many matched in all.
pub fn search<'a>(index: &'a Index, query: &str, limit: usize) -> (Vec<(u32, &'a Api)>, usize) {
    let q = normalize(query).to_lowercase();
    let d = dotted(&q);
    let mut scored: Vec<(u32, &Api)> = index
        .apis
        .iter()
        .filter_map(|a| {
            let s = score(&q, a).max(d.as_deref().map_or(0, |d| score(d, a)));
            (s > 0).then_some((s, a))
        })
        .collect();
    let total = scored.len();
    scored.sort_by(|a, b| b.0.cmp(&a.0).then_with(|| a.1.path.cmp(&b.1.path)));
    scored.truncate(limit);
    (scored, total)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn api(path: &str, class: &str, method: &str) -> Api {
        Api {
            path: path.into(),
            verb: "POST".into(),
            class_name: class.into(),
            method: method.into(),
            location: "/h/x.jar".into(),
            line: 0,
            utf8: true,
            label: String::new(),
        }
    }

    #[test]
    fn normalizes_urls_like_the_helper() {
        assert_eq!(normalize(" http://127.0.0.1:7777/nccloud/api/uapbd/supplier/query?x=1 "), "uapbd/supplier/query");
        assert_eq!(normalize("/nccloud/api/pu/invoice/save"), "pu/invoice/save");
        assert_eq!(normalize("nccloud//uapbd\\a/"), "uapbd/a");
        assert_eq!(normalize("saveSupplier"), "saveSupplier");
    }

    #[test]
    fn normalizes_mixed_unicode_queries_without_panicking() {
        // Endings whose last 3 bytes fall inside a multi-byte character.
        assert_eq!(normalize("查询供应商"), "查询供应商");
        assert_eq!(normalize("供应商query"), "供应商query");
        assert_eq!(normalize("uapbd/供应商"), "uapbd/供应商");
        assert_eq!(normalize("a供"), "a供");
        assert_eq!(normalize("保存é"), "保存é");
        assert_eq!(normalize("采购🙂"), "采购🙂");
        assert_eq!(normalize("é"), "é");
        // The review's repro: ASCII last character, but `len - 3` is inside `询`.
        assert_eq!(normalize("查询1"), "查询1");
        assert_eq!(normalize("采购ab"), "采购ab");
        // Unicode URL path segments.
        assert_eq!(normalize("http://127.0.0.1:7777/nccloud/api/采购/查询1?x=1"), "采购/查询1");
        assert_eq!(normalize("https://h/nccloud/采购/发票/保存.do#a"), "采购/发票/保存");
        // `.do` after non-ASCII text is still dropped.
        assert_eq!(normalize("/nccloud/pu/采购/查询.do"), "pu/采购/查询");
        assert_eq!(normalize("供应商.DO"), "供应商");
        assert_eq!(normalize("采购.do?x=1"), "采购");
        // Not a `.do` suffix.
        assert_eq!(normalize("ado"), "ado");
        assert_eq!(normalize("供应商do"), "供应商do");
    }

    #[test]
    fn searches_mixed_unicode_queries() {
        let index = Index {
            apis: vec![
                api("uapbd/supplier/query", "a.SynSupplierResource", "querySupplier"),
                api("pu/采购/查询", "a.Cg", "query"),
            ],
            ..Index::default()
        };
        for q in ["查询1", "query1", "查询", "查询供应商", "供应商 supplier", "uapbd/供应商", "采购🙂", "é", "pu.采购.查询"] {
            let _ = search(&index, q, 10); // must not panic
        }
        let (hits, _) = search(&index, "/nccloud/pu/采购/查询.do", 10);
        assert_eq!(hits.first().map(|h| h.1.class_name.as_str()), Some("a.Cg"));
    }

    #[test]
    fn ranks_exact_then_near_matches() {
        let index = Index {
            apis: vec![
                api("uapbd/jobmanage/jobbiptoncc/save", "a.JobBipToNCC", "saveSupplier"),
                api("uapbd/suppliermanage/suppliebiptoncc/save", "a.SuppManageBipToNCC", "saveSupplier"),
                api("uapbd/supplier/query", "a.SynSupplierResource", "querySupplier"),
                api("pu/invoice/save", "a.InvoiceResource", "save"),
            ],
            ..Index::default()
        };
        let (hits, _) = search(&index, "/nccloud/api/uapbd/supplier/query", 10);
        assert_eq!(hits[0].0, 1000);
        assert_eq!(hits[0].1.method, "querySupplier");

        let (hits, _) = search(&index, "uapbd/supplier/saveSupplier", 10);
        assert_eq!(hits[0].1.simple_class(), "SuppManageBipToNCC", "{hits:?}");
        assert!(hits.iter().all(|(_, a)| !a.path.starts_with("pu/")));

        let (hits, total) = search(&index, "savesupplier", 10);
        assert_eq!(total, 2);
        assert_eq!(hits[0].0, 700);
    }

    #[test]
    fn finds_front_end_actions() {
        let mut act = api("pu/est/queryfeeexp", "nccloud.web.pu.est.action.QueryFeeExpAction", "");
        act.verb = ACTION.into();
        let index = Index { apis: vec![act, api("pu/est/query", "a.R", "q")], ..Index::default() };
        assert_eq!(index.apis[0].url(), "/nccloud/pu/est/queryfeeexp.do");
        for q in ["/nccloud/pu/est/queryfeeexp.do", "pu.est.queryfeeexp", "http://h:80/nccloud/pu/est/queryfeeexp.do?x"] {
            let (hits, _) = search(&index, q, 10);
            assert_eq!(hits[0].0, 1000, "{q}");
        }
        let (hits, _) = search(&index, "nccloud.web.pu.est.action.QueryFeeExpAction", 10);
        assert_eq!(hits[0].0, 700);
        assert_eq!(hits[0].1.path, "pu/est/queryfeeexp");
    }

    #[test]
    fn parses_the_helper_file() {
        let text = "#nccstudio-api 2\t/h\t/p\t2\na/b\tPOST\tx.Y\tm\t/p/src/x/Y.java\t12\tgbk\n\
                    e/f\tACTION\tx.A\t\t/p/a.xml\t3\tutf8\t取数\nc/d\t\tx.Z\t\t/h/z.jar\t0\nbad\n";
        let index = parse(text).unwrap();
        assert_eq!(index.home, "/h");
        assert_eq!(index.apis.len(), 3);
        assert_eq!(index.apis[1].label, "取数");
        assert_eq!(index.apis[1].url(), "/nccloud/e/f.do");
        assert_eq!(index.apis[0].line, 12);
        assert!(!index.apis[0].utf8);
        assert!(index.apis[2].utf8);
        assert_eq!(index.apis[2].url(), "/nccloud/api/c/d");
        assert!(parse("something else").is_none());
    }
}
