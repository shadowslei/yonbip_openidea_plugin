package nccstudio;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Home's development classpath, in the order the IDEA plugin builds its
 * libraries: DB drivers, Ant, product common, middleware, framework, the
 * modules' public / client / private layers (extension and hyext first), the
 * language packs, generated EJB, the nccloud and ncchr web apps, resources.
 * Within a library every class folder comes before the jars: a class patched into any
 * module's `classes` wins over a copy of it in another module's jar.
 */
final class Classpath {
    /** One library: a jar or a class folder, with its sources when present. */
    static final class Entry {
        final String path;
        final String sourcePath;
        /** The IDEA plugin's library this belongs to, e.g. `Module_Public_Library`. */
        final String group;

        Entry(String path, String sourcePath, String group) {
            this.path = path;
            this.sourcePath = sourcePath;
            this.group = group;
        }
    }

    private static final Pattern VERSIONED = Pattern.compile("^(.+?)[-_](\\d+(?:[.\\-_]\\d+)*(?:[.\\-_][A-Za-z][\\w.]*)?)$");

    private final List<File> ordered = new ArrayList<File>();
    private final Set<String> seen = new LinkedHashSet<String>();
    private final Map<File, String> groups = new HashMap<File, String>();
    /** The library that files are being added to. */
    private String group;

    static List<Entry> collect(Home home) {
        Classpath cp = new Classpath();
        cp.group = "DB_Drive_Library";
        cp.jarsUnder(home.file("driver"), true);
        cp.group = "Ant_Library";
        cp.layer(home.file("ant"));
        cp.group = "Product_Common_Library";
        cp.layer(home.file("external"));
        cp.jarsIn(home.file("lib"));
        cp.group = "Middleware_Library";
        cp.layer(home.file("middleware"));
        cp.jarsIn(home.file("middleware"));
        cp.group = "Framework_Library";
        cp.layer(home.file("framework"));
        cp.jarsIn(home.file("framework"));

        File[] modules = home.file("modules").listFiles();
        List<File> moduleDirs = new ArrayList<File>();
        if (modules != null) {
            Arrays.sort(modules);
            for (File m : modules) {
                if (m.isDirectory()) {
                    moduleDirs.add(m);
                }
            }
        }
        List<File> clientDirs = new ArrayList<File>();
        List<File> privateDirs = new ArrayList<File>();
        for (File m : moduleDirs) {
            clientDirs.add(new File(m, "client"));
            privateDirs.add(new File(m, "META-INF"));
        }
        cp.moduleLayers("Public", moduleDirs);
        cp.moduleLayers("Client", clientDirs);
        cp.moduleLayers("Private", privateDirs);
        for (File meta : privateDirs) {
            cp.layer(new File(meta, "extra"));
        }
        cp.group = "Module_Lang_Library";
        cp.jarsUnder(home.file("langlib"), true);
        cp.group = "Generated_EJB";
        cp.classFolder(home.file("ejb"));
        cp.jarsIn(home.file("ejb"));
        cp.group = "NCCloud_Library";
        cp.layer(home.file("hotwebs/nccloud/WEB-INF"));
        cp.group = "NCCHr_Library";
        cp.layer(home.file("hotwebs/ncchr/WEB-INF"));
        cp.group = "resources";
        cp.classFolder(home.file("resources"));
        return cp.entries();
    }

    /** One side of every module: what extends the modules comes before the modules themselves. */
    private void moduleLayers(String side, List<File> dirs) {
        for (String kind : new String[] {"extension", "hyext"}) {
            group = Character.toUpperCase(kind.charAt(0)) + kind.substring(1) + "_" + side + "_Library";
            for (File d : dirs) {
                layer(new File(d, kind));
            }
        }
        group = "Module_" + side + "_Library";
        for (File d : dirs) {
            layer(d);
        }
    }

    /** `dir/classes` and `dir/lib/*.jar`, as each layer of a module is laid out. */
    private void layer(File dir) {
        classFolder(new File(dir, "classes"));
        jarsIn(new File(dir, "lib"));
    }

    private void classFolder(File dir) {
        if (dir.isDirectory()) {
            add(dir);
        }
    }

    private void jarsIn(File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        Arrays.sort(files);
        for (File f : files) {
            if (isJar(f)) {
                add(f);
            }
        }
    }

    private void jarsUnder(File dir, boolean recursive) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        Arrays.sort(files);
        for (File f : files) {
            if (f.isDirectory() && recursive) {
                jarsUnder(f, true);
            } else if (isJar(f)) {
                add(f);
            }
        }
    }

    private static boolean isJar(File f) {
        String n = f.getName().toLowerCase();
        return f.isFile() && n.endsWith(".jar") && !n.endsWith("_src.jar") && !n.endsWith("-sources.jar");
    }

    private void add(File f) {
        String key = f.getAbsolutePath();
        if (seen.add(key)) {
            ordered.add(f.getAbsoluteFile());
            groups.put(f.getAbsoluteFile(), group);
        }
    }

    /**
     * Keeps one jar per artifact when several versions of it are on the path
     * (the newest, at the place of the first one), like the IDEA plugin's
     * de-duplication; class folders and unversioned jars are kept as they are.
     */
    private List<Entry> entries() {
        Map<String, File> newest = new HashMap<String, File>();
        for (File f : ordered) {
            String[] nv = nameAndVersion(f);
            if (nv == null) {
                continue;
            }
            File best = newest.get(nv[0]);
            if (best == null || compareVersions(nv[1], nameAndVersion(best)[1]) > 0) {
                newest.put(nv[0], f);
            }
        }
        Set<String> placed = new LinkedHashSet<String>();
        List<Entry> out = new ArrayList<Entry>();
        for (File f : ordered) {
            String[] nv = nameAndVersion(f);
            File chosen = f;
            if (nv != null) {
                if (!placed.add(nv[0])) {
                    continue;
                }
                chosen = newest.get(nv[0]);
            }
            out.add(new Entry(chosen.getPath(), sourcesOf(chosen), groups.get(f)));
        }
        return foldersFirst(out);
    }

    /** Each library's class folders, then its jars; otherwise in the same order. */
    private static List<Entry> foldersFirst(List<Entry> entries) {
        Map<String, List<Entry>> folders = new LinkedHashMap<String, List<Entry>>();
        Map<String, List<Entry>> jars = new HashMap<String, List<Entry>>();
        for (Entry e : entries) {
            if (!folders.containsKey(e.group)) {
                folders.put(e.group, new ArrayList<Entry>());
                jars.put(e.group, new ArrayList<Entry>());
            }
            (new File(e.path).isDirectory() ? folders : jars).get(e.group).add(e);
        }
        List<Entry> out = new ArrayList<Entry>();
        for (String group : folders.keySet()) {
            out.addAll(folders.get(group));
            out.addAll(jars.get(group));
        }
        return out;
    }

    /** ["artifact", "1.2.3"] for a versioned jar, else null. */
    static String[] nameAndVersion(File f) {
        if (!f.isFile()) {
            return null;
        }
        String base = f.getName().substring(0, f.getName().length() - 4);
        Matcher m = VERSIONED.matcher(base);
        if (!m.matches()) {
            return null;
        }
        return new String[] {m.group(1).toLowerCase(), m.group(2)};
    }

    static int compareVersions(String a, String b) {
        String[] pa = a.split("[.\\-_]");
        String[] pb = b.split("[.\\-_]");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            String x = i < pa.length ? pa[i] : "0";
            String y = i < pb.length ? pb[i] : "0";
            int c;
            if (x.matches("\\d+") && y.matches("\\d+")) {
                c = Long.compare(Long.parseLong(x.length() > 18 ? x.substring(0, 18) : x),
                        Long.parseLong(y.length() > 18 ? y.substring(0, 18) : y));
            } else {
                c = x.compareTo(y);
            }
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    private static String sourcesOf(File jar) {
        if (!jar.isFile()) {
            return null;
        }
        String base = jar.getName().substring(0, jar.getName().length() - 4);
        for (String suffix : new String[] {"_src.jar", "-sources.jar"}) {
            File src = new File(jar.getParentFile(), base + suffix);
            if (src.isFile()) {
                return src.getPath();
            }
        }
        return null;
    }
}
