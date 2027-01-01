package nccstudio;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.Charset;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Finds the class behind a REST address such as `uapbd/supplier/saveSupplier`
 * (or `/nccloud/api/uapbd/...`): every JAX-RS `@Path` of the project's sources and of
 * the Home's module jars and class folders, joined class path + method path.
 *
 * Results are cached per jar, class folder and action XML (path, size, modification time) under
 * `~/.nccstudio/api-index`, so only the first search reads them all.
 */
final class ApiIndex {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final byte[] PATH_MARK = "/ws/rs/Path;".getBytes(UTF8);
    private static final int LIMIT = 60;
    private static final int THREADS = 4;

    /** One endpoint. */
    static final class Api {
        final String path;      // normalized: no leading slash, no nccloud/api prefix
        final String verb;      // GET, POST, ... or ""
        final String className; // dotted
        final String method;    // "" for a class-level @Path without methods
        String where;           // jar or class folder, or the source file
        int line;               // source line, 0 for compiled classes and files outside the project
        /** The source file is UTF-8 (OpenIDEA only accepts locations in UTF-8 text). */
        boolean utf8 = true;
        /** An action's `<label>` (the XML's description), "" for REST resources. */
        String label = "";

        Api(String path, String verb, String className, String method, String where, int line) {
            this.path = path;
            this.verb = verb;
            this.className = className;
            this.method = method;
            this.where = where;
            this.line = line;
        }

        /** The address the browser requests. */
        String url() {
            return ACTION.equals(verb) ? "/nccloud/" + path + ".do" : "/nccloud/api/" + path;
        }
    }

    /** The verb of a front-end action (`yyconfig/.../action/*.xml`), requested as `/nccloud/a/b/c.do`. */
    static final String ACTION = "ACTION";

    private ApiIndex() {}

    /** Every endpoint: the project's sources first, then the Home's (deduplicated). */
    static List<Api> all(final Home home, File project, final boolean refresh, int[] stats) throws IOException {
        List<Api> all = new ArrayList<Api>();
        Set<String> fromSource = new LinkedHashSet<String>();
        Map<String, File> classes = new HashMap<String, File>();
        if (project != null && project.isDirectory()) {
            for (Api a : sources(project)) {
                all.add(a);
                fromSource.add(a.className + "#" + a.method);
            }
            classes = projectClasses(project);
            for (Api a : Actions.project(project, classes)) {
                all.add(a);
                fromSource.add(a.path + "\t" + ACTION);
            }
        }
        List<Api> homeActions;
        List<Api> homeRest;
        // Mostly waiting for the disk: the actions and the class folders are checked side by side.
        ExecutorService pool = Executors.newFixedThreadPool(THREADS, new ThreadFactory() {
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "api-index");
                t.setDaemon(true);
                return t;
            }
        });
        try {
            final Map<String, File> projectClasses = classes;
            final int[] actionStats = new int[2];
            Future<List<Api>> actions = pool.submit(new Callable<List<Api>>() {
                public List<Api> call() throws IOException {
                    return Actions.home(home, refresh, actionStats, projectClasses);
                }
            });
            homeRest = compiled(home, refresh, stats, pool);
            homeActions = get(actions);
            stats[0] += actionStats[0];
            stats[1] += actionStats[1];
        } finally {
            pool.shutdownNow();
        }
        Set<String> seen = new LinkedHashSet<String>();
        for (Api a : homeActions) {
            // The project's action XML overrides the Home's of the same name.
            if (!fromSource.contains(a.path + "\t" + ACTION) && seen.add(a.path + "\t" + a.className)) {
                all.add(a);
            }
        }
        for (Api a : homeRest) {
            // The project's own copy wins over the one compiled into the Home; a class in
            // two jars (lib and META-INF/lib) is listed once.
            if (!fromSource.contains(a.className + "#" + a.method)
                    && seen.add(a.path + "\t" + a.className + "#" + a.method)) {
                all.add(a);
            }
        }
        return all;
    }

    /** A pool task's result; its failure is rethrown as it was. */
    private static <T> T get(Future<T> task) throws IOException {
        try {
            return task.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new IOException(cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("已中断", e);
        }
    }

    /**
     * The whole index as a TSV file for the plugin's Search Everywhere tab, which reads it
     * itself (a search must answer within two seconds, too short to start Java each time).
     * Line 1: `#nccstudio-api 2`, home, project, count; then path, verb, class, method,
     * where, line (0 for compiled classes), utf8|gbk, label (actions).
     */
    static Json export(Home home, File project, File out, boolean refresh) throws IOException {
        long start = System.currentTimeMillis();
        int[] stats = new int[2];
        List<Api> all = all(home, project, refresh, stats);
        writeExport(home, project, out, all);
        return Json.obj().put("ok", true).put("total", all.size()).put("file", out.getPath())
                .put("jars", stats[0]).put("jarsRead", stats[1]).put("ms", System.currentTimeMillis() - start);
    }

    static void writeExport(Home home, File project, File out, List<Api> all) throws IOException {
        File dir = out.getAbsoluteFile().getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("无法创建目录 " + dir);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("#nccstudio-api 2\t").append(clean(ProjectFiles.slashes(home.dir.getPath()))).append('\t')
                .append(project == null ? "" : clean(ProjectFiles.slashes(project.getPath()))).append('\t')
                .append(all.size()).append('\n');
        for (Api a : all) {
            sb.append(clean(a.path)).append('\t').append(clean(a.verb)).append('\t').append(clean(a.className))
                    .append('\t').append(clean(a.method)).append('\t').append(clean(a.where)).append('\t')
                    .append(a.line).append('\t').append(a.utf8 ? "utf8" : "gbk").append('\t').append(clean(a.label))
                    .append('\n');
        }
        File tmp = new File(out.getPath() + ".tmp");
        FileOutputStream o = new FileOutputStream(tmp);
        try {
            o.write(sb.toString().getBytes(UTF8));
        } finally {
            o.close();
        }
        if (out.exists() && !out.delete()) {
            throw new IOException("无法覆盖 " + out);
        }
        if (!tmp.renameTo(out)) {
            throw new IOException("无法写入 " + out);
        }
    }

    /** The project's own endpoints (for OpenIDEA's Endpoints / Search Everywhere "All"). */
    static Json projectEndpoints(File project) throws IOException {
        List<Json> list = new ArrayList<Json>();
        List<Api> apis = sources(project);
        apis.addAll(Actions.project(project, projectClasses(project)));
        for (Api a : apis) {
            list.add(Json.obj().put("path", a.path).put("url", a.url()).put("verb", a.verb)
                    .put("className", a.className).put("method", a.method).put("label", a.label)
                    .put("file", a.where).put("line", a.line).put("utf8", a.utf8));
        }
        return Json.obj().put("ok", true).put("endpoints", list);
    }

    static Json find(Home home, File project, String query, boolean refresh, File out) throws IOException {
        long start = System.currentTimeMillis();
        int[] stats = new int[2];
        List<Api> all = all(home, project, refresh, stats);
        if (out != null) {
            try {
                writeExport(home, project, out, all);
            } catch (IOException ignored) {
                // the dialog's answer matters more than the search tab's file
            }
        }

        String q = normalize(query);
        String dotted = dotted(q);
        List<Object[]> scored = new ArrayList<Object[]>();
        for (Api a : all) {
            int s = Math.max(score(q, a), dotted == null ? 0 : score(dotted, a));
            if (s > 0) {
                scored.add(new Object[] {s, a});
            }
        }
        Collections.sort(scored, new Comparator<Object[]>() {
            public int compare(Object[] x, Object[] y) {
                int c = (Integer) y[0] - (Integer) x[0];
                return c != 0 ? c : ((Api) x[1]).path.compareTo(((Api) y[1]).path);
            }
        });
        List<Json> results = new ArrayList<Json>();
        for (int i = 0; i < scored.size() && i < LIMIT; i++) {
            Api a = (Api) scored.get(i)[1];
            Json r = Json.obj()
                    .put("score", scored.get(i)[0])
                    .put("path", a.path)
                    .put("url", a.url())
                    .put("label", a.label)
                    .put("verb", a.verb)
                    .put("className", a.className)
                    .put("method", a.method)
                    .put("where", a.where)
                    .put("source", a.line > 0);
            if (a.line > 0) {
                r.put("line", a.line);
            }
            results.add(r);
        }
        return Json.obj()
                .put("ok", true)
                .put("query", q)
                .put("total", all.size())
                .put("matches", scored.size())
                .put("jars", stats[0])
                .put("jarsRead", stats[1])
                .put("ms", System.currentTimeMillis() - start)
                .put("results", results);
    }

    // ---------------------------------------------------------------- matching

    /**
     * An action name typed with dots (`pu.est.queryfeeexp`) as a path; null when the
     * query isn't one.
     */
    static String dotted(String q) {
        return q.indexOf('/') < 0 && q.indexOf('.') > 0 && !q.endsWith(".") ? q.replace('.', '/') : null;
    }

    /** `http://host:port/nccloud/api/a/b?x` → `a/b`; `/nccloud/a/b/c.do` → `a/b/c`. */
    static String normalize(String s) {
        s = s == null ? "" : s.trim();
        s = s.replaceFirst("^[a-zA-Z]+://[^/]*", "");
        int q = s.indexOf('?');
        if (q >= 0) {
            s = s.substring(0, q);
        }
        s = s.replace('\\', '/').replaceAll("/+", "/");
        s = s.replaceAll("^/+|/+$", "");
        s = s.replaceFirst("^(?i)nccloud/api/", "").replaceFirst("^(?i)nccloud/", "");
        s = s.replaceFirst("(?i)\\.do$", "");
        return s;
    }

    static String join(String a, String b) {
        String s = (a == null ? "" : a) + "/" + (b == null ? "" : b);
        return normalize(s);
    }

    static int score(String q, Api a) {
        if (q.isEmpty()) {
            return 0;
        }
        String ql = q.toLowerCase(Locale.ROOT);
        String p = a.path.toLowerCase(Locale.ROOT);
        if (p.equals(ql)) {
            return 1000;
        }
        if (p.endsWith("/" + ql) || ql.endsWith("/" + p)) {
            return 900;
        }
        if (p.contains(ql)) {
            return 800;
        }
        String cls = a.className.toLowerCase(Locale.ROOT);
        String simple = cls.substring(cls.lastIndexOf('.') + 1);
        String m = a.method.toLowerCase(Locale.ROOT);
        if (!ql.contains("/")) {
            // A class or method name.
            if (m.equals(ql) || simple.equals(ql) || cls.equals(ql)) {
                return 700;
            }
            if (m.contains(ql) || simple.contains(ql) || (ql.indexOf('.') > 0 && cls.contains(ql))) {
                return 500;
            }
            return 0;
        }
        // Segments: how many of the query's appear in the path, the method or the class.
        String[] segs = ql.split("/");
        List<String> pathSegs = java.util.Arrays.asList(p.split("/"));
        int hit = 0;
        int weight = 0;
        for (int i = 0; i < segs.length; i++) {
            String s = segs[i];
            boolean last = i == segs.length - 1;
            if (pathSegs.contains(s)) {
                hit++;
                weight += last ? 3 : 2;
            } else if (s.equals(m) || s.equals(simple)) {
                hit++;
                weight += 4;
            } else if (s.length() >= 4 && p.contains(s)) {
                hit++;
                weight += 2;
            } else if (s.length() >= 4 && (m.contains(s) || simple.contains(s))) {
                hit++;
                weight += 1;
            }
        }
        if (hit * 2 < segs.length || weight < 3) {
            return 0;
        }
        return 100 + weight * 40 / segs.length + hit;
    }

    // ---------------------------------------------------------------- project sources

    private static final Pattern PATH_ANN = Pattern.compile(
            "@(?:javax\\.ws\\.rs\\.|jakarta\\.ws\\.rs\\.)?Path\\s*\\(\\s*(?:value\\s*=\\s*)?\"([^\"]*)\"\\s*\\)");
    private static final Pattern PACKAGE = Pattern.compile("^\\s*package\\s+([\\w.]+)\\s*;", Pattern.MULTILINE);
    private static final Pattern TYPE = Pattern.compile(
            "^[ \\t]*(?:@[\\w.]+(?:\\([^)]*\\))?\\s*)*(?:(?:public|protected|private|abstract|final|static)\\s+)*"
                    + "(?:class|interface|enum)\\s+(\\w+)", Pattern.MULTILINE);
    private static final Pattern VERB = Pattern.compile("@(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\\b");

    /** The project's Java sources by class name (from the path under their source root). */
    static Map<String, File> projectClasses(File project) {
        Map<String, File> map = new HashMap<String, File>();
        for (String[] src : ProjectFiles.findSources(project)) {
            File root = new File(project, src[0]);
            listClasses(root, "", map, 0);
        }
        return map;
    }

    private static void listClasses(File dir, String pkg, Map<String, File> map, int depth) {
        File[] children = dir.listFiles();
        if (children == null || depth > 30) {
            return;
        }
        for (File c : children) {
            String name = c.getName();
            if (c.isDirectory()) {
                listClasses(c, pkg + name + ".", map, depth + 1);
            } else if (name.endsWith(".java")) {
                String cls = pkg + name.substring(0, name.length() - 5);
                if (!map.containsKey(cls)) {
                    map.put(cls, c);
                }
            }
        }
    }

    static List<Api> sources(File project) throws IOException {
        List<Api> out = new ArrayList<Api>();
        for (String[] src : ProjectFiles.findSources(project)) {
            walkSources(new File(project, src[0]), project, out);
        }
        return out;
    }

    private static void walkSources(File dir, File project, List<Api> out) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File c : children) {
            if (c.isDirectory()) {
                walkSources(c, project, out);
            } else if (c.getName().endsWith(".java") && c.length() < 4 * 1024 * 1024) {
                byte[] bytes = readAll(new FileInputStream(c));
                boolean utf8 = isUtf8(bytes);
                String text = new String(bytes, utf8 ? UTF8 : Charset.forName("GBK"));
                if (text.contains("Path")) {
                    int from = out.size();
                    parseSource(text, ProjectFiles.slashes(c.getPath()), out);
                    for (int i = from; i < out.size(); i++) {
                        out.get(i).utf8 = utf8;
                    }
                }
            }
        }
    }

    static boolean isUtf8(byte[] b) {
        try {
            UTF8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(b));
            return true;
        } catch (java.nio.charset.CharacterCodingException e) {
            return false;
        }
    }

    static String readSource(File f) throws IOException {
        byte[] b = readAll(new FileInputStream(f));
        String s = new String(b, UTF8);
        if (s.indexOf('\uFFFD') >= 0) {
            s = new String(b, Charset.forName("GBK"));
        }
        return s;
    }

    /** `@Path`s of one Java source: the type's, then each method's joined to it. */
    static void parseSource(String text, String file, List<Api> out) {
        Matcher pk = PACKAGE.matcher(text);
        String pkg = pk.find() ? pk.group(1) + "." : "";
        Matcher type = TYPE.matcher(text);
        if (!type.find()) {
            return;
        }
        int typeAt = type.start(1);
        String cls = pkg + type.group(1);
        String classPath = "";
        List<int[]> methodAnns = new ArrayList<int[]>();
        List<String> methodPaths = new ArrayList<String>();
        Matcher m = PATH_ANN.matcher(text);
        while (m.find()) {
            if (m.start() < typeAt) {
                classPath = m.group(1);
            } else {
                methodAnns.add(new int[] {m.start(), m.end()});
                methodPaths.add(m.group(1));
            }
        }
        boolean any = false;
        for (int i = 0; i < methodAnns.size(); i++) {
            int end = methodAnns.get(i)[1];
            int paren = text.indexOf('(', skipAnnotations(text, end));
            if (paren < 0) {
                continue;
            }
            Matcher name = Pattern.compile("(\\w+)\\s*$").matcher(text.substring(Math.max(end, paren - 200), paren));
            if (!name.find()) {
                continue;
            }
            int from = i == 0 ? typeAt : methodAnns.get(i - 1)[1];
            int to = paren;
            String verb = lastVerb(text.substring(from, to));
            out.add(new Api(join(classPath, methodPaths.get(i)), verb, cls, name.group(1), file,
                    lineOf(text, methodAnns.get(i)[0])));
            any = true;
        }
        if (!any && !classPath.isEmpty()) {
            out.add(new Api(normalize(classPath), "", cls, "", file, lineOf(text, typeAt)));
        }
    }

    /** Position after further annotations (with balanced arguments) following `at`. */
    private static int skipAnnotations(String text, int at) {
        int i = at;
        while (true) {
            while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
                i++;
            }
            if (i >= text.length() || text.charAt(i) != '@') {
                return i;
            }
            i++;
            while (i < text.length() && (Character.isJavaIdentifierPart(text.charAt(i)) || text.charAt(i) == '.')) {
                i++;
            }
            int j = i;
            while (j < text.length() && Character.isWhitespace(text.charAt(j))) {
                j++;
            }
            if (j < text.length() && text.charAt(j) == '(') {
                int depth = 0;
                for (i = j; i < text.length(); i++) {
                    char c = text.charAt(i);
                    if (c == '(') {
                        depth++;
                    } else if (c == ')' && --depth == 0) {
                        i++;
                        break;
                    }
                }
            }
        }
    }

    private static String lastVerb(String s) {
        Matcher v = VERB.matcher(s);
        String verb = "";
        while (v.find()) {
            verb = v.group(1);
        }
        return verb;
    }

    private static int lineOf(String text, int pos) {
        int line = 1;
        for (int i = 0; i < pos && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    // ---------------------------------------------------------------- Home jars

    /** Module jars and class folders (and hotwebs), where the REST resources live. */
    static List<Api> compiled(Home home, boolean refresh, int[] stats, ExecutorService pool) throws IOException {
        File cacheFile = cacheFile(home);
        Map<String, List<String[]>> cache = refresh ? new HashMap<String, List<String[]>>() : readCache(cacheFile);
        Map<String, List<String[]>> next = new LinkedHashMap<String, List<String[]>>();
        List<Api> out = new ArrayList<Api>();
        String modules = ProjectFiles.slashes(home.file("modules").getPath()) + "/";
        String hotwebs = ProjectFiles.slashes(home.file("hotwebs").getPath()) + "/";
        List<File> files = new ArrayList<File>();
        List<Future<Long>> stamps = new ArrayList<Future<Long>>();
        for (Classpath.Entry e : Classpath.collect(home)) {
            String path = ProjectFiles.slashes(e.path);
            if (!path.startsWith(modules) && !path.startsWith(hotwebs)) {
                continue;
            }
            final File f = new File(e.path);
            files.add(f);
            stamps.add(pool.submit(new Callable<Long>() {
                public Long call() throws IOException {
                    return stamp(f);
                }
            }));
        }
        for (int i = 0; i < files.size(); i++) {
            File f = files.get(i);
            String path = ProjectFiles.slashes(f.getPath());
            String key = path + "\t" + f.length() + "\t" + get(stamps.get(i));
            stats[0]++;
            List<String[]> rows = cache.get(key);
            if (rows == null) {
                stats[1]++;
                rows = new ArrayList<String[]>();
                try {
                    if (f.isDirectory()) {
                        scanFolder(f, f, rows);
                    } else {
                        scanJar(f, rows);
                    }
                } catch (IOException ignored) {
                    // unreadable jar: no endpoints
                }
            }
            next.put(key, rows);
            for (String[] r : rows) {
                out.add(new Api(r[0], r[1], r[2], r[3], path, 0));
            }
        }
        if (stats[1] > 0 || next.size() != cache.size()) {
            writeCache(cacheFile, next);
        }
        return out;
    }

    /** A class folder's stamp: the newest class file in it (folders change in place). */
    static long stamp(File f) throws IOException {
        if (!f.isDirectory()) {
            return f.lastModified();
        }
        final long[] newest = {f.lastModified()};
        // Reads the times along with the listing, not file by file.
        Files.walkFileTree(f.toPath(), EnumSet.of(FileVisitOption.FOLLOW_LINKS), 21, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                return visitFile(dir, a);
            }

            @Override
            public FileVisitResult visitFile(Path p, BasicFileAttributes a) {
                newest[0] = Math.max(newest[0], a.lastModifiedTime().toMillis());
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path p, IOException e) {
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException e) {
                return FileVisitResult.CONTINUE;
            }
        });
        return newest[0];
    }

    private static void scanJar(File jar, List<String[]> rows) throws IOException {
        ZipFile zip = new ZipFile(jar);
        try {
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry z = en.nextElement();
                if (!z.isDirectory() && z.getName().endsWith(".class")) {
                    InputStream in = zip.getInputStream(z);
                    byte[] b = readAll(in);
                    if (contains(b, PATH_MARK)) {
                        parseClass(b, rows);
                    }
                }
            }
        } finally {
            zip.close();
        }
    }

    private static void scanFolder(File root, File dir, List<String[]> rows) throws IOException {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File c : children) {
            if (c.isDirectory()) {
                scanFolder(root, c, rows);
            } else if (c.getName().endsWith(".class")) {
                byte[] b = readAll(new FileInputStream(c));
                if (contains(b, PATH_MARK)) {
                    parseClass(b, rows);
                }
            }
        }
    }

    /** Rows {path, verb, class, method} of one class file's JAX-RS annotations. */
    static void parseClass(byte[] bytes, List<String[]> rows) throws IOException {
        DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(bytes));
        if (in.readInt() != 0xCAFEBABE) {
            return;
        }
        in.readUnsignedShort();
        in.readUnsignedShort();
        int n = in.readUnsignedShort();
        Object[] pool = new Object[n];
        for (int i = 1; i < n; i++) {
            int tag = in.readUnsignedByte();
            switch (tag) {
                case 1: pool[i] = in.readUTF(); break;
                case 3: case 4: in.readInt(); break;
                case 5: case 6: in.readLong(); i++; break;
                case 7: case 8: case 16: case 19: case 20: pool[i] = in.readUnsignedShort(); break;
                case 9: case 10: case 11: case 12: case 17: case 18: in.readInt(); break;
                case 15: in.readUnsignedByte(); in.readUnsignedShort(); break;
                default: return; // unknown constant: give up on this class
            }
        }
        in.readUnsignedShort(); // access
        int thisClass = in.readUnsignedShort();
        String cls = ((String) pool[(Integer) pool[thisClass]]).replace('/', '.');
        in.readUnsignedShort(); // super
        int interfaces = in.readUnsignedShort();
        for (int i = 0; i < interfaces; i++) {
            in.readUnsignedShort();
        }
        int fields = in.readUnsignedShort();
        for (int i = 0; i < fields; i++) {
            in.skipBytes(6);
            skipAttributes(in);
        }
        int methods = in.readUnsignedShort();
        List<String[]> methodRows = new ArrayList<String[]>(); // {path, verb, name}
        for (int i = 0; i < methods; i++) {
            in.readUnsignedShort();
            String name = (String) pool[in.readUnsignedShort()];
            in.readUnsignedShort();
            String[] ann = readAnnotations(in, pool);
            if (ann[0] != null) {
                methodRows.add(new String[] {ann[0], ann[1], name});
            }
        }
        String[] classAnn = readAnnotations(in, pool);
        String classPath = classAnn[0] == null ? "" : classAnn[0];
        if (classAnn[0] == null && methodRows.isEmpty()) {
            return;
        }
        for (String[] m : methodRows) {
            rows.add(new String[] {join(classPath, m[0]), m[1], cls, m[2]});
        }
        if (methodRows.isEmpty()) {
            rows.add(new String[] {normalize(classPath), "", cls, ""});
        }
    }

    private static void skipAttributes(DataInputStream in) throws IOException {
        int count = in.readUnsignedShort();
        for (int i = 0; i < count; i++) {
            in.readUnsignedShort();
            in.skipBytes(in.readInt());
        }
    }

    /** {@Path value, HTTP verb} among the attributes that follow, skipping the rest. */
    private static String[] readAnnotations(DataInputStream in, Object[] pool) throws IOException {
        String[] found = new String[2];
        found[1] = "";
        int count = in.readUnsignedShort();
        for (int i = 0; i < count; i++) {
            String name = (String) pool[in.readUnsignedShort()];
            int len = in.readInt();
            byte[] body = new byte[len];
            in.readFully(body);
            if ("RuntimeVisibleAnnotations".equals(name)) {
                DataInputStream a = new DataInputStream(new java.io.ByteArrayInputStream(body));
                int k = a.readUnsignedShort();
                for (int j = 0; j < k; j++) {
                    readAnnotation(a, pool, found);
                }
            }
        }
        return found;
    }

    private static void readAnnotation(DataInputStream a, Object[] pool, String[] found) throws IOException {
        String type = (String) pool[a.readUnsignedShort()];
        boolean isPath = type.endsWith("/ws/rs/Path;");
        if (type.matches("L(javax|jakarta)/ws/rs/(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS);")) {
            found[1] = type.substring(type.lastIndexOf('/') + 1, type.length() - 1);
        }
        int pairs = a.readUnsignedShort();
        for (int i = 0; i < pairs; i++) {
            String key = (String) pool[a.readUnsignedShort()];
            String v = readValue(a, pool);
            if (isPath && "value".equals(key) && v != null) {
                found[0] = v;
            }
        }
    }

    /** One element value; its text when it is a string constant. */
    private static String readValue(DataInputStream a, Object[] pool) throws IOException {
        int tag = a.readUnsignedByte();
        switch (tag) {
            case 's': {
                Object v = pool[a.readUnsignedShort()];
                return v instanceof String ? (String) v : null;
            }
            case 'B': case 'C': case 'D': case 'F': case 'I': case 'J': case 'S': case 'Z': case 'c':
                a.readUnsignedShort();
                return null;
            case 'e':
                a.readUnsignedShort();
                a.readUnsignedShort();
                return null;
            case '@':
                readAnnotation(a, pool, new String[2]);
                return null;
            case '[': {
                int n = a.readUnsignedShort();
                for (int i = 0; i < n; i++) {
                    readValue(a, pool);
                }
                return null;
            }
            default:
                throw new IOException("bad annotation value " + tag);
        }
    }

    // ---------------------------------------------------------------- cache

    static File cacheFile(Home home) {
        String id;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(ProjectFiles.slashes(home.dir.getCanonicalPath()).getBytes(UTF8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            id = sb.toString();
        } catch (Exception e) {
            id = Integer.toHexString(home.dir.getPath().hashCode());
        }
        return new File(System.getProperty("user.home"), ".nccstudio/api-index/" + id + ".tsv");
    }

    static Map<String, List<String[]>> readCache(File f) {
        Map<String, List<String[]>> map = new HashMap<String, List<String[]>>();
        if (!f.isFile()) {
            return map;
        }
        try {
            String text = new String(readAll(new FileInputStream(f)), UTF8);
            List<String[]> cur = null;
            for (String line : text.split("\n")) {
                String[] p = line.split("\t", -1);
                if (p.length == 4 && "J".equals(p[0])) {
                    cur = new ArrayList<String[]>();
                    map.put(p[1] + "\t" + p[2] + "\t" + p[3], cur);
                } else if (p.length >= 5 && "E".equals(p[0]) && cur != null) {
                    cur.add(java.util.Arrays.copyOfRange(p, 1, p.length));
                }
            }
        } catch (IOException e) {
            map.clear();
        }
        return map;
    }

    static void writeCache(File f, Map<String, List<String[]>> map) {
        File dir = f.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return;
        }
        // Its own name: the dialog and the search tab may write at the same time.
        File tmp = new File(f.getPath() + "." + Long.toHexString(System.nanoTime()) + ".tmp");
        try {
            Writer w = new OutputStreamWriter(new FileOutputStream(tmp), UTF8);
            try {
                for (Map.Entry<String, List<String[]>> e : map.entrySet()) {
                    w.write("J\t" + e.getKey() + "\n");
                    for (String[] r : e.getValue()) {
                        StringBuilder line = new StringBuilder("E");
                        for (String field : r) {
                            line.append('\t').append(clean(field));
                        }
                        w.write(line.append('\n').toString());
                    }
                }
            } finally {
                w.close();
            }
            if (f.exists()) {
                f.delete();
            }
            tmp.renameTo(f);
        } catch (IOException ignored) {
            tmp.delete();
        }
    }

    static String clean(String s) {
        return s.replace('\t', ' ').replace('\n', ' ');
    }

    // ---------------------------------------------------------------- bytes

    static byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            for (int n; (n = in.read(b)) > 0; ) {
                out.write(b, 0, n);
            }
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    private static boolean contains(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
