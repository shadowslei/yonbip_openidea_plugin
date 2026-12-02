package nccstudio;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The front end's actions: `yyconfig/modules/.../action/*.xml` maps an action name such
 * as `pu.est.queryfeeexp` (requested as `/nccloud/pu/est/queryfeeexp.do`) to its class.
 *
 * Read from the project's `src/client/yyconfig`, and from the Home's
 * `hotwebs/nccloud/WEB-INF/extend/yyconfig`, `WEB-INF/classes`, `WEB-INF/lib/*.jar` and
 * `external/classes`. Jars are cached like the REST index (path, size, time).
 */
final class Actions {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Pattern ACTION = Pattern.compile("<action\\b[^>]*>(.*?)</action>", Pattern.DOTALL);
    private static final Pattern NAME = Pattern.compile("<name>\\s*([^<]*?)\\s*</name>");
    private static final Pattern CLAZZ = Pattern.compile("<clazz>\\s*([^<]*?)\\s*</clazz>");
    private static final Pattern LABEL = Pattern.compile("<la(?:bel|ble)>\\s*([^<]*?)\\s*</la(?:bel|ble)>");
    private static final Pattern TYPE_DECL = Pattern.compile("\\b(?:class|interface|enum)\\s+(\\w+)");

    private Actions() {}

    // ---------------------------------------------------------------- project

    /**
     * The project's actions. Each points at its class's source when the project has it
     * (else at the XML), so choosing one opens the code.
     */
    static List<ApiIndex.Api> project(File project, Map<String, File> classes) throws IOException {
        List<ApiIndex.Api> out = new ArrayList<ApiIndex.Api>();
        Map<File, Object[]> sourceLines = new HashMap<File, Object[]>();
        for (String[] src : ProjectFiles.findSources(project)) {
            walkProject(new File(project, src[0]), false, out, 0);
        }
        for (ApiIndex.Api a : out) {
            pointAtSource(a, classes, sourceLines);
        }
        return out;
    }

    private static void walkProject(File dir, boolean inConfig, List<ApiIndex.Api> out, int depth) throws IOException {
        File[] children = dir.listFiles();
        if (children == null || depth > 30) {
            return;
        }
        for (File c : children) {
            if (c.isDirectory()) {
                walkProject(c, inConfig || "yyconfig".equals(c.getName()), out, depth + 1);
            } else if (inConfig && c.getName().endsWith(".xml") && c.length() < 4 * 1024 * 1024) {
                byte[] b = ApiIndex.readAll(new FileInputStream(c));
                boolean utf8 = ApiIndex.isUtf8(b);
                String text = new String(b, utf8 ? UTF8 : Charset.forName("GBK"));
                for (String[] r : parse(text, ProjectFiles.slashes(c.getPath()))) {
                    ApiIndex.Api a = api(r);
                    a.utf8 = utf8;
                    out.add(a);
                }
            }
        }
    }

    /** Moves an action onto its class's source in the project, if there is one. */
    static void pointAtSource(ApiIndex.Api a, Map<String, File> classes, Map<File, Object[]> cache) {
        File f = classes.get(a.className);
        if (f == null) {
            return;
        }
        Object[] info = cache.get(f);
        if (info == null) {
            info = new Object[] {1, true};
            try {
                byte[] b = ApiIndex.readAll(new FileInputStream(f));
                boolean utf8 = ApiIndex.isUtf8(b);
                String text = new String(b, utf8 ? UTF8 : Charset.forName("GBK"));
                String simple = a.className.substring(a.className.lastIndexOf('.') + 1);
                Matcher m = TYPE_DECL.matcher(text);
                int line = 1;
                while (m.find()) {
                    if (simple.equals(m.group(1))) {
                        line = lineOf(text, m.start());
                        break;
                    }
                }
                info = new Object[] {line, utf8};
            } catch (IOException ignored) {
                return;
            }
            cache.put(f, info);
        }
        a.where = ProjectFiles.slashes(f.getPath());
        a.line = (Integer) info[0];
        a.utf8 = (Boolean) info[1];
    }

    // ---------------------------------------------------------------- Home

    static List<ApiIndex.Api> home(Home home, boolean refresh, int[] stats, Map<String, File> classes)
            throws IOException {
        List<ApiIndex.Api> out = new ArrayList<ApiIndex.Api>();
        Map<File, Object[]> sourceLines = new HashMap<File, Object[]>();
        // Plain folders: read every time (a few thousand small files, well under a second).
        for (String dir : new String[] {
                "hotwebs/nccloud/WEB-INF/extend/yyconfig",
                "hotwebs/nccloud/WEB-INF/classes/yyconfig",
                "external/classes"}) {
            File f = home.file(dir);
            if (f.isDirectory()) {
                walkHome(f, f.getName().equals("yyconfig"), out, 0);
            }
        }
        // Jars: cached by path, size and time.
        File cacheFile = new File(ApiIndex.cacheFile(home).getPath().replaceFirst("\\.tsv$", "-actions.tsv"));
        Map<String, List<String[]>> cache = refresh ? new HashMap<String, List<String[]>>() : ApiIndex.readCache(cacheFile);
        Map<String, List<String[]>> next = new LinkedHashMap<String, List<String[]>>();
        int read = 0;
        for (String dir : new String[] {"hotwebs/nccloud/WEB-INF/lib", "external/lib"}) {
            File[] jars = home.file(dir).listFiles();
            if (jars == null) {
                continue;
            }
            java.util.Arrays.sort(jars);
            for (File jar : jars) {
                if (!jar.getName().endsWith(".jar")) {
                    continue;
                }
                String path = ProjectFiles.slashes(jar.getPath());
                String key = path + "\t" + jar.length() + "\t" + jar.lastModified();
                stats[0]++;
                List<String[]> rows = cache.get(key);
                if (rows == null) {
                    stats[1]++;
                    read++;
                    rows = new ArrayList<String[]>();
                    try {
                        scanJar(jar, path, rows);
                    } catch (IOException ignored) {
                        // unreadable jar: no actions
                    }
                }
                next.put(key, rows);
                for (String[] r : rows) {
                    out.add(api(r));
                }
            }
        }
        if (read > 0 || next.size() != cache.size()) {
            ApiIndex.writeCache(cacheFile, next);
        }
        for (ApiIndex.Api a : out) {
            pointAtSource(a, classes, sourceLines);
        }
        return out;
    }

    private static void walkHome(File dir, boolean inConfig, List<ApiIndex.Api> out, int depth) throws IOException {
        File[] children = dir.listFiles();
        if (children == null || depth > 30) {
            return;
        }
        for (File c : children) {
            if (c.isDirectory()) {
                walkHome(c, inConfig || "yyconfig".equals(c.getName()), out, depth + 1);
            } else if (inConfig && c.getName().endsWith(".xml") && c.length() < 4 * 1024 * 1024) {
                String text = decode(ApiIndex.readAll(new FileInputStream(c)));
                for (String[] r : parse(text, ProjectFiles.slashes(c.getPath()))) {
                    ApiIndex.Api a = api(r);
                    a.line = 0; // outside the project: OpenIDEA can't open it
                    out.add(a);
                }
            }
        }
    }

    private static void scanJar(File jar, String path, List<String[]> rows) throws IOException {
        ZipFile zip = new ZipFile(jar);
        try {
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry z = en.nextElement();
                String name = z.getName();
                if (!z.isDirectory() && name.endsWith(".xml") && name.contains("yyconfig/")) {
                    String text = decode(ApiIndex.readAll(zip.getInputStream(z)));
                    for (String[] r : parse(text, path + "!/" + name)) {
                        r[5] = "0";
                        rows.add(r);
                    }
                }
            }
        } finally {
            zip.close();
        }
    }

    // ---------------------------------------------------------------- XML

    /** Rows {path, verb, class, method, label, line, where} of one action file. */
    static List<String[]> parse(String text, String where) {
        List<String[]> rows = new ArrayList<String[]>();
        if (!text.contains("<clazz>")) {
            return rows;
        }
        Matcher m = ACTION.matcher(text);
        int at = 0;
        int lineAt = 1;
        while (m.find()) {
            String body = m.group(1);
            Matcher n = NAME.matcher(body);
            Matcher c = CLAZZ.matcher(body);
            if (!n.find() || !c.find()) {
                continue;
            }
            String name = n.group(1).trim();
            String cls = c.group(1).trim();
            if (name.isEmpty() || cls.isEmpty()) {
                continue;
            }
            Matcher l = LABEL.matcher(body);
            String label = l.find() ? l.group(1).trim() : "";
            int pos = m.start(1) + n.start();
            for (; at < pos; at++) {
                if (text.charAt(at) == '\n') {
                    lineAt++;
                }
            }
            int line = lineAt;
            rows.add(new String[] {path(name), ApiIndex.ACTION, cls, "", label, String.valueOf(line), where});
        }
        return rows;
    }

    /** `pu.est.queryfeeexp` → `pu/est/queryfeeexp`. */
    static String path(String name) {
        return ApiIndex.normalize(name.replace('.', '/'));
    }

    private static ApiIndex.Api api(String[] r) {
        ApiIndex.Api a = new ApiIndex.Api(r[0], r[1], r[2], r[3], r[6], parseInt(r[5]));
        a.label = r[4];
        return a;
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String decode(byte[] b) {
        return new String(b, ApiIndex.isUtf8(b) ? UTF8 : Charset.forName("GBK"));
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
}
