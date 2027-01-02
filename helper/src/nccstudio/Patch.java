package nccstudio;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The IDEA plugin's "导出补丁包": the selected files and folders, laid out the way the
 * Home's patch installer (and 云管家) expect, zipped to `<exportPath>/<patchName>.zip`:
 *
 * <pre>
 * replacement/modules/&lt;m&gt;/classes/...            src/public (compiled classes)
 * replacement/modules/&lt;m&gt;/META-INF/classes/...   src/private
 * replacement/hotwebs/nccloud/WEB-INF/classes/... src/client (modules/&lt;m&gt;/client/classes on an NC Home)
 * replacement/hotwebs/nccloud/WEB-INF/extend/yyconfig/... src/client/yyconfig
 * replacement/hotwebs/ncchr/WEB-INF/classes/...   HR components (with a pom.xml)
 * replacement/resources/...  replacement/modules/&lt;m&gt;/META-INF|METADATA/...
 * sql/...                    other files at the component's relative path
 * installpatch.xml  packmetadata.xml  readme.txt
 * </pre>
 *
 * Classes come from whichever compiler output built them last ({@link ClassOutputs}), with
 * their inner classes. Sources without a class and classes the Home's JDK can't load stop the
 * export. So does a class older than its source when the request says `allowStale: false`
 * (the caller then asks the user); otherwise it is only reported.
 *
 * Module names must be one folder name, sources must really be in the project and classes in
 * their output folder ({@link SafeFiles}).
 */
final class Patch {
    private static final Pattern SRC = Pattern.compile("(?:^|/)src/(public|private|client)/(.+)$");
    private static final Pattern HR_SRC = Pattern.compile("(?:^|/)src/(?:main/java|main/resources|java|resources)?/?(.+)$");
    private static final Pattern BAD_NAME = Pattern.compile("\\.\\.|[/\\\\:*?\"<>|]");
    private static final Pattern OUTPUT = Pattern.compile("kind=\"output\"\\s+path=\"([^\"]+)\"");

    /** Starts the refusal the plugin answers by asking the user. */
    static final String STALE = "以下文件的 class 比源码旧";
    private static final int LIST_LIMIT = 20;
    private static final int PLAN_LIMIT = 300;

    private Patch() {}

    // ---------------------------------------------------------------- plan

    /** What the dialog shows first: each selected path with its component and module name. */
    static Json plan(Home home, File project, Map<String, Object> req) throws IOException {
        List<String> paths = Main.paths(req);
        List<Json> rows = new ArrayList<Json>();
        Set<String> names = new LinkedHashSet<String>();
        for (String p : paths) {
            File f = SafeFiles.absolute(p);
            // A folder holding several components: each file goes to its own (module "").
            Set<File> inside = f.isDirectory() ? Modules.covered(project, java.util.Collections.singletonList(f.getPath()))
                    : java.util.Collections.<File>emptySet();
            String module = inside.size() > 1 ? "" : moduleName(f, project);
            for (File m : inside.size() > 1 ? inside : java.util.Collections.singleton(f)) {
                names.add(inside.size() > 1 ? String.valueOf(Modules.name(m) == null ? m.getName() : Modules.name(m)) : module);
            }
            rows.add(Json.obj().put("path", ProjectFiles.slashes(f.getPath()))
                    .put("display", f.equals(project) ? "（整个项目）" : HomeCopy.relative(project, f)).put("module", module)
                    .put("components", inside.size()).put("exists", f.exists()));
        }
        ClassOutputs outputs = new ClassOutputs(project, strings(req, "outputs"));
        List<String> dirs = new ArrayList<String>();
        for (File d : outputs.dirs) {
            dirs.add(HomeCopy.relative(project, d));
        }
        Json classes = classes(home, project, paths, outputs);
        return Json.obj().put("ok", true).put("files", rows).put("modules", Json.arr(new ArrayList<String>(names)))
                .put("outputs", Json.arr(dirs)).put("classes", classes)
                .put("patchId", UUID.randomUUID().toString())
                .put("stamp", new SimpleDateFormat("yyyyMMdd_HHmmss").format(new Date()));
    }

    /**
     * Where the class of each selected Java file would come from: `rows` (those with a
     * problem first) of source, from, time and state (ok, stale, missing, version), and counts.
     */
    private static Json classes(Home home, File project, List<String> paths, ClassOutputs outputs) throws IOException {
        Set<File> sources = new LinkedHashSet<File>();
        for (String p : paths) {
            javaFiles(SafeFiles.absolute(p), sources);
        }
        int jdk = home == null ? 0 : home.bundledJdkMajor();
        SimpleDateFormat time = new SimpleDateFormat("yyyy-MM-dd HH:mm");
        List<Json> bad = new ArrayList<Json>();
        List<Json> good = new ArrayList<Json>();
        int stale = 0;
        int missing = 0;
        int version = 0;
        for (File f : sources) {
            String path = javaPath(f, project);
            if (path == null) {
                continue;
            }
            Json row = Json.obj().put("source", HomeCopy.relative(project, f));
            ClassOutputs.Found found = outputs.find(path);
            if (found == null) {
                missing++;
                bad.add(row.put("state", "missing"));
                continue;
            }
            row.put("from", HomeCopy.relative(project, found.dir)).put("time", time.format(new Date(found.main.lastModified())));
            if (jdk > 0 && found.javaVersion() > jdk) {
                version++;
                bad.add(row.put("state", "version"));
            } else if (found.stale(f)) {
                stale++;
                bad.add(row.put("state", "stale"));
            } else {
                good.add(row.put("state", "ok"));
            }
        }
        int total = bad.size() + good.size();
        bad.addAll(good);
        return Json.obj().put("total", total).put("stale", stale).put("missing", missing).put("version", version)
                .put("rows", bad.size() > PLAN_LIMIT ? new ArrayList<Json>(bad.subList(0, PLAN_LIMIT)) : bad);
    }

    private static void javaFiles(File f, Set<File> out) {
        if (f.isDirectory()) {
            if (skippedFolder(f)) {
                return;
            }
            File[] children = f.listFiles();
            if (children != null) {
                Arrays.sort(children);
                for (File c : children) {
                    javaFiles(c, out);
                }
            }
        } else if (f.isFile() && f.getName().endsWith(".java") && !skippedFile(f)) {
            out.add(f);
        }
    }

    private static boolean skippedFolder(File f) {
        return f.getName().startsWith(".") || Modules.SKIP.contains(f.getName());
    }

    private static boolean skippedFile(File f) {
        String n = f.getName();
        String lower = ProjectFiles.slashes(f.getAbsolutePath()).toLowerCase();
        return n.startsWith(".") || n.equals("component.xml") || n.endsWith(".iml") || lower.contains("/.idea/")
                || lower.contains("/.svn/") || lower.contains("/.git/");
    }

    /** `a/b/C` for a source that is exported compiled, or null for one copied as it is. */
    private static String javaPath(File f, File project) {
        File root = Modules.enclosing(f, project);
        root = root == null ? project : root;
        String rel = HomeCopy.relative(root, f);
        boolean hr = new File(root, "pom.xml").isFile();
        Matcher m = (hr ? HR_SRC : SRC).matcher(rel);
        String path = m.find() ? m.group(hr ? 1 : 2) : hr ? rel : null;
        return path == null || path.startsWith("yyconfig/") ? null : path.substring(0, path.length() - ".java".length());
    }

    private static List<String> strings(Map<String, Object> req, String key) {
        List<String> out = new ArrayList<String>();
        if (req.get(key) instanceof List) {
            for (Object o : (List<?>) req.get(key)) {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }

    private static String listed(List<String> files) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(files.size(), LIST_LIMIT); i++) {
            sb.append("\n· ").append(files.get(i));
        }
        if (files.size() > LIST_LIMIT) {
            sb.append("\n……共 ").append(files.size()).append(" 个");
        }
        return sb.toString();
    }

    /** The module.xml name of the component around `f`; its top folder's name without one. */
    static String moduleName(File f, File project) {
        File m = Modules.enclosing(f, project);
        if (m == null && f.isDirectory()) {
            // A folder above the components: the first one below it.
            Set<File> below = Modules.covered(project, java.util.Collections.singletonList(f.getPath()));
            m = below.isEmpty() ? null : below.iterator().next();
        }
        String name = m == null ? null : Modules.name(m);
        if (name != null) {
            return name;
        }
        File top = m != null ? m : f;
        while (top.getParentFile() != null && !top.getParentFile().equals(project)) {
            top = top.getParentFile();
        }
        return top.getName();
    }

    static File outputDir(File project) {
        File cp = new File(project, ".classpath");
        String out = ProjectFiles.OUTPUT;
        if (cp.isFile()) {
            try {
                Matcher m = OUTPUT.matcher(new String(ApiIndex.readAll(new FileInputStream(cp)), "UTF-8"));
                if (m.find()) {
                    out = m.group(1);
                }
            } catch (IOException ignored) {
                // default
            }
        }
        File f = new File(out);
        return f.isAbsolute() ? f : new File(project, out);
    }

    // ---------------------------------------------------------------- export

    @SuppressWarnings("unchecked")
    static Json export(Home home, File project, Map<String, Object> req) throws IOException {
        String patchName = JsonIn.str(req, "patchName");
        if (patchName.isEmpty()) {
            throw new Main.UserError("请填写补丁名称");
        }
        if (BAD_NAME.matcher(patchName).find()) {
            throw new Main.UserError("补丁名称不能包含 .. / \\ : * ? \" < > |");
        }
        String exportPath = JsonIn.str(req, "exportPath");
        if (exportPath.isEmpty()) {
            throw new Main.UserError("请选择导出目录");
        }
        File exportDir = new File(exportPath).getAbsoluteFile();
        if (!exportDir.isDirectory()) {
            throw new Main.UserError("导出目录不存在：" + exportDir);
        }
        File zip = new File(exportDir, patchName + ".zip");
        if (Files.exists(zip.toPath(), LinkOption.NOFOLLOW_LINKS) && !Boolean.TRUE.equals(req.get("overwrite"))) {
            throw new Main.UserError("已经有同名补丁：" + zip.getPath() + "。请改补丁名称。");
        }
        if (JsonIn.str(req, "provider").isEmpty()) {
            throw new Main.UserError("请填写提供者");
        }
        if (JsonIn.str(req, "department").isEmpty()) {
            throw new Main.UserError("请填写提供者部门");
        }
        List<Object> files = req.get("files") instanceof List ? (List<Object>) req.get("files") : new ArrayList<Object>();
        if (files.isEmpty()) {
            throw new Main.UserError("没有选择要导出的文件");
        }

        File temp = Files.createTempDirectory("nccstudio-patch").toFile();
        try {
            Export ex = new Export(home, project, temp, Boolean.TRUE.equals(req.get("includeSrc")),
                    new ClassOutputs(project, strings(req, "outputs")));
            for (Object o : files) {
                if (!(o instanceof Map)) {
                    continue;
                }
                Map<String, Object> row = (Map<String, Object>) o;
                File f = SafeFiles.absolute(JsonIn.str(row, "path"));
                String module = JsonIn.str(row, "module");
                if (!f.exists()) {
                    ex.warnings.add("已不存在，跳过：" + HomeCopy.relative(project, f));
                    continue;
                }
                // "" = each file to the component around it; a name = the user's choice for the whole entry.
                ex.add(f, module.isEmpty() ? null : SafeFiles.module(module, ""));
            }
            ex.check(Boolean.FALSE.equals(req.get("allowStale")));
            if (ex.count == 0) {
                throw new Main.UserError("所选文件里没有可以导出的内容");
            }
            writeMetadata(temp, req, ex);
            Path part = SafeFiles.temp(zip);
            try {
                zip(temp, part.toFile());
                SafeFiles.move(part, zip.toPath());
            } finally {
                Files.deleteIfExists(part);
            }
            return Json.obj().put("ok", true).put("zip", ProjectFiles.slashes(zip.getPath()))
                    .put("files", ex.count).put("classes", ex.classes.size())
                    .put("modules", Json.arr(new ArrayList<String>(ex.modules)))
                    .put("entries", Json.arr(ex.entries.size() > 60 ? ex.entries.subList(0, 60) : ex.entries))
                    .put("warnings", Json.arr(ex.warnings));
        } finally {
            delete(temp);
        }
    }

    /** One export: walks the selection and copies into `temp`. */
    static final class Export {
        final Home home;
        final File project;
        final File temp;
        final File replacement;
        final ClassOutputs outputs;
        /** The Home's own JDK, 0 when unknown. */
        final int jdk;
        final List<String> missing = new ArrayList<String>();
        final List<String> tooNew = new ArrayList<String>();
        final List<String> stale = new ArrayList<String>();
        final boolean includeSrc;
        final boolean nccHome;
        final List<String> classes = new ArrayList<String>();
        final List<String> warnings = new ArrayList<String>();
        final List<String> entries = new ArrayList<String>();
        final Set<String> modules = new LinkedHashSet<String>();
        final Set<String> done = new java.util.HashSet<String>();
        int count;

        Export(Home home, File project, File temp, boolean includeSrc, ClassOutputs outputs) {
            this.home = home;
            this.project = project;
            this.temp = temp;
            this.replacement = new File(temp, "replacement");
            this.outputs = outputs;
            this.jdk = home == null ? 0 : home.bundledJdkMajor();
            this.includeSrc = includeSrc;
            this.nccHome = home == null || home.file("hotwebs/nccloud").isDirectory();
        }

        void add(File f, String module) throws IOException {
            if (f.isDirectory()) {
                if (skippedFolder(f)) {
                    return;
                }
                File[] children = f.listFiles();
                if (children != null) {
                    Arrays.sort(children);
                    for (File c : children) {
                        add(c, module);
                    }
                }
                return;
            }
            if (skippedFile(f)) {
                return;
            }
            if (!done.add(f.getAbsolutePath())) {
                return;
            }
            SafeFiles.checkInput(project, f);
            File moduleRoot = Modules.enclosing(f, project);
            if (moduleRoot == null) {
                moduleRoot = project;
            }
            if (module == null) {
                module = SafeFiles.module(moduleName(f, project), "");
            }
            String rel = HomeCopy.relative(moduleRoot, f);
            modules.add(module);
            boolean hr = new File(moduleRoot, "pom.xml").isFile();
            if (hr) {
                addHr(f, rel, module);
            } else {
                addNcc(f, rel, module);
            }
        }

        private void addNcc(File f, String rel, String module) throws IOException {
            String mod = "modules/" + module;
            Matcher m = SRC.matcher(rel);
            if (m.find()) {
                String kind = m.group(1);
                String path = m.group(2);
                String base;
                if ("public".equals(kind)) {
                    base = mod + "/classes";
                } else if ("private".equals(kind)) {
                    base = mod + "/META-INF/classes";
                } else if (path.startsWith("yyconfig/")) {
                    put(f, "replacement/hotwebs/nccloud/WEB-INF/extend/" + path);
                    return;
                } else {
                    base = nccHome ? "hotwebs/nccloud/WEB-INF/classes" : mod + "/client/classes";
                }
                if (path.endsWith(".java")) {
                    classes(path, "replacement/" + base, f);
                    if (includeSrc) {
                        put(f, "replacement/" + base + "/" + path);
                    }
                } else {
                    put(f, "replacement/" + base + "/" + path);
                }
                return;
            }
            String lower = rel.toLowerCase();
            int at;
            if ((at = segment(rel, "resources")) >= 0) {
                put(f, "replacement/resources/" + rel.substring(at + "resources/".length()));
            } else if ((at = segment(rel, "META-INF")) >= 0) {
                put(f, "replacement/" + mod + "/META-INF/" + rel.substring(at + "META-INF/".length()));
            } else if ((at = segment(rel, "METADATA")) >= 0) {
                put(f, "replacement/" + mod + "/METADATA/" + rel.substring(at + "METADATA/".length()));
            } else if (f.getName().toLowerCase().contains(".sql")) {
                put(f, "sql/" + rel);
            } else if (lower.contains("hotwebs/src/api/") && lower.endsWith(".md")) {
                put(f, "replacement/hotwebs/nccloud/resources/" + rel.substring(lower.indexOf("hotwebs/src/") + "hotwebs/src/".length()));
            } else if ((lower.startsWith("script/") || lower.contains("/script/")) && lower.endsWith(".xml")) {
                // pre-built script definitions: not part of a patch
            } else {
                put(f, rel);
            }
        }

        /** HR components (Maven layout): classes go to ncchr. */
        private void addHr(File f, String rel, String module) throws IOException {
            Matcher m = HR_SRC.matcher(rel);
            String path = m.find() ? m.group(1) : rel;
            if (path.endsWith(".java")) {
                classes(path, "replacement/hotwebs/ncchr/WEB-INF/classes", f);
                if (includeSrc) {
                    put(f, "replacement/hotwebs/ncchr/WEB-INF/classes/" + path);
                }
            } else {
                put(f, "replacement/modules/" + module + "/classes/" + path);
            }
        }

        /** `a/b/C.java` → the compiled `a/b/C.class` and `C$*.class` under `base`. */
        private void classes(String javaPath, String base, File source) throws IOException {
            ClassOutputs.Found found = outputs.find(javaPath.substring(0, javaPath.length() - ".java".length()));
            String name = HomeCopy.relative(project, source);
            if (found == null) {
                missing.add(name);
                return;
            }
            String from = HomeCopy.relative(project, found.dir);
            int version = found.javaVersion();
            if (jdk > 0 && version > jdk) {
                tooNew.add(name + "（Java " + version + "，" + from + "）");
            } else if (found.stale(source)) {
                stale.add(name + "（" + from + "，" + new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date(found.main.lastModified())) + "）");
            }
            for (File c : found.files) {
                SafeFiles.checkInput(found.dir, c);
                String relClass = HomeCopy.relative(found.dir, c);
                put(c, base + "/" + relClass);
                classes.add(relClass.substring(0, relClass.length() - ".class".length()).replace('/', '.'));
            }
        }

        /** Refuses what must not be in a patch, all of it at once. */
        void check(boolean refuseStale) {
            if (!missing.isEmpty()) {
                throw new Main.UserError("以下文件没有编译后的 class，请先编译项目（Build › Build Project）再导出：" + listed(missing));
            }
            if (!tooNew.isEmpty()) {
                throw new Main.UserError("以下 class 的 Java 版本高于 Home 的 JDK " + jdk
                        + "，中间件加载不了。请用 JDK " + jdk + " 重新编译再导出：" + listed(tooNew));
            }
            if (!stale.isEmpty()) {
                if (refuseStale) {
                    throw new Main.UserError(STALE + "，可能没有重新编译：" + listed(stale));
                }
                for (String f : stale) {
                    warnings.add("class 比源码旧，可能没有重新编译：" + f);
                }
            }
        }

        private void put(File from, String to) throws IOException {
            File file = new File(temp, to);
            SafeFiles.write(temp, file, SafeFiles.read(from));
            file.setLastModified(from.lastModified());
            count++;
            entries.add(to);
        }
    }

    /** Index of `name/` as a whole path segment of `rel`, or -1. */
    private static int segment(String rel, String name) {
        if (rel.startsWith(name + "/")) {
            return 0;
        }
        int i = rel.indexOf("/" + name + "/");
        return i < 0 ? -1 : i + 1;
    }

    // ---------------------------------------------------------------- metadata

    @SuppressWarnings("unchecked")
    private static void writeMetadata(File temp, Map<String, Object> req, Export ex) throws IOException {
        String time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
        StringBuilder copies = new StringBuilder();
        String[] tops = ex.replacement.list();
        if (tops != null) {
            Arrays.sort(tops);
            for (String s : tops) {
                copies.append("<copy><from>/replacement/").append(s).append("/</from><to>/").append(s)
                        .append("/</to></copy>\r\n");
            }
        }
        write(new File(temp, "installpatch.xml"), "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<installpatch>\n    "
                + copies + "\n</installpatch>\n");

        List<String> bugNums = new ArrayList<String>();
        List<String> bugLines = new ArrayList<String>();
        if (req.get("bugs") instanceof List) {
            for (Object o : (List<Object>) req.get("bugs")) {
                if (o instanceof Map) {
                    String num = JsonIn.str((Map<String, Object>) o, "bugNum");
                    String desc = JsonIn.str((Map<String, Object>) o, "bugDesc");
                    if (!num.isEmpty() || !desc.isEmpty()) {
                        bugNums.add(num);
                        bugLines.add(num + " - " + desc);
                    }
                }
            }
        }
        StringBuilder classes = new StringBuilder();
        for (String c : ex.classes) {
            classes.append(classes.length() > 0 ? "," : "").append(c);
        }
        String editModule = JsonIn.str(req, "editModule");
        if (editModule.isEmpty()) {
            editModule = join(new ArrayList<String>(ex.modules));
        }
        Map<String, String> meta = new LinkedHashMap<String, String>();
        meta.put("canAppliedMiddleware", JsonIn.str(req, "canAppliedMiddleware"));
        meta.put("canAppliedDB", JsonIn.str(req, "canAppliedDB"));
        meta.put("patchType", JsonIn.str(req, "patchType"));
        meta.put("modifiedJavaClasses", classes.toString());
        meta.put("description", JsonIn.raw(req, "patchDesc"));
        meta.put("modifiedModules", editModule);
        meta.put("needRecreatedLoginJar", String.valueOf(Boolean.TRUE.equals(req.get("rebuildAppletJar"))));
        meta.put("applyVersion", JsonIn.str(req, "applyVersion"));
        meta.put("patchName", JsonIn.str(req, "patchName"));
        meta.put("bugs", join(bugNums));
        meta.put("provider", JsonIn.str(req, "provider"));
        meta.put("patchPriority", JsonIn.str(req, "priority"));
        meta.put("patchVersion", JsonIn.str(req, "referPatch"));
        meta.put("dependInfo", JsonIn.str(req, "relyPatch"));
        meta.put("canAppliedOS", JsonIn.str(req, "canAppliedOS"));
        meta.put("id", JsonIn.str(req, "patchId").isEmpty() ? UUID.randomUUID().toString() : JsonIn.str(req, "patchId"));
        meta.put("time", time);
        meta.put("department", JsonIn.str(req, "department"));
        meta.put("needDeploy", String.valueOf(Boolean.TRUE.equals(req.get("needDeploy"))));
        meta.put("searchKeys", JsonIn.str(req, "keyword"));
        StringBuilder pack = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<packmetadata>\n");
        for (Map.Entry<String, String> e : meta.entrySet()) {
            pack.append("  <").append(e.getKey()).append('>').append(xml(e.getValue())).append("</")
                    .append(e.getKey()).append(">\n");
        }
        write(new File(temp, "packmetadata.xml"), pack.append("</packmetadata>\n").toString());

        String sep = "==============================================================================";
        String sub = "\t======================================================================";
        StringBuilder readme = new StringBuilder("\n");
        readme.append(sep).append("\n1)补丁基本信息\n").append(sep).append("\n\n");
        line(readme, "补丁名称", JsonIn.str(req, "patchName"));
        line(readme, "补丁编号", meta.get("id"));
        line(readme, "产品版本", JsonIn.str(req, "applyVersion"));
        line(readme, "补丁修改模块", editModule);
        line(readme, "补丁依赖信息", JsonIn.str(req, "relyPatch"));
        line(readme, "适用的中间件平台", JsonIn.str(req, "canAppliedMiddleware"));
        line(readme, "适用的操作系统平台", JsonIn.str(req, "canAppliedOS"));
        line(readme, "适用的数据库平台", JsonIn.str(req, "canAppliedDB"));
        line(readme, "补丁创建时间", time);
        line(readme, "是否需要部署", meta.get("needDeploy"));
        line(readme, "是否需要重新生成客户端Applet Jar包", meta.get("needRecreatedLoginJar"));
        readme.append("\n").append(sep).append("\n2)补丁安装步骤说明\n").append(sep).append("\n\n");
        section(readme, sub, "补丁安装前置准备工作(比如数据备份)", JsonIn.raw(req, "preWork"));
        section(readme, sub, "补丁安装", JsonIn.raw(req, "patchInstall"));
        section(readme, sub, "补丁安装后置工作", JsonIn.raw(req, "lastWork"));
        section(readme, sub, "补丁安装成功的验证工作", JsonIn.raw(req, "verifyWork"));
        section(readme, sub, "其它信息", JsonIn.raw(req, "otherWork"));
        readme.append(sep).append("\n3)补丁修复bug列表说明\n").append(sep).append("\n\t");
        StringBuilder bugs = new StringBuilder();
        for (String b : bugLines) {
            bugs.append(bugs.length() > 0 ? "\n\t" : "").append(b);
        }
        readme.append(bugs).append('\n');
        write(new File(temp, "readme.txt"), readme.toString());
    }

    private static void line(StringBuilder sb, String label, String value) {
        sb.append('\t').append(label).append(" - ").append(value).append('\n');
    }

    private static void section(StringBuilder sb, String sub, String title, String body) {
        sb.append("\n\t").append(title).append('\n').append(sub).append("\n\t")
                .append(body.replace("\n", "\n\t")).append("\n\n");
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (String s : list) {
            sb.append(sb.length() > 0 ? "," : "").append(s);
        }
        return sb.toString();
    }

    private static String xml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static void write(File f, String text) throws IOException {
        FileOutputStream o = new FileOutputStream(f);
        try {
            o.write(text.getBytes("UTF-8"));
        } finally {
            o.close();
        }
    }

    // ---------------------------------------------------------------- zip

    /** Stored (uncompressed) entries relative to `dir`, as the IDEA plugin writes them. */
    static void zip(File dir, File zip) throws IOException {
        ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip.toPath(),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE));
        try {
            out.setMethod(ZipOutputStream.STORED);
            addToZip(dir, dir, out);
        } finally {
            out.close();
        }
    }

    private static void addToZip(File root, File f, ZipOutputStream out) throws IOException {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                Arrays.sort(children);
                for (File c : children) {
                    addToZip(root, c, out);
                }
            }
            return;
        }
        byte[] b = ApiIndex.readAll(new FileInputStream(f));
        ZipEntry e = new ZipEntry(HomeCopy.relative(root, f));
        e.setMethod(ZipEntry.STORED);
        e.setSize(b.length);
        e.setCompressedSize(b.length);
        CRC32 crc = new CRC32();
        crc.update(b);
        e.setCrc(crc.getValue());
        e.setTime(f.lastModified());
        out.putNextEntry(e);
        out.write(b);
        out.closeEntry();
    }

    static void delete(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                delete(c);
            }
        }
        f.delete();
    }
}
