package nccstudio;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Home's development classpath, in the order the IDEA plugin builds its
 * libraries: DB drivers, Ant, product common, middleware, framework, the
 * modules' public / client / private layers (with extension and hyext), the
 * language packs, generated EJB, the nccloud and ncchr web apps, resources.
 */
final class Classpath {
    /** One library: a jar or a class folder, with its sources when present. */
    static final class Entry {
        final String path;
        final String sourcePath;

        Entry(String path, String sourcePath) {
            this.path = path;
            this.sourcePath = sourcePath;
        }
    }

    private static final Pattern VERSIONED = Pattern.compile("^(.+?)[-_](\\d+(?:[.\\-_]\\d+)*(?:[.\\-_][A-Za-z][\\w.]*)?)$");

    private final List<File> ordered = new ArrayList<File>();
    private final Set<String> seen = new LinkedHashSet<String>();

    static List<Entry> collect(Home home) {
        Classpath cp = new Classpath();
        cp.jarsUnder(home.file("driver"), true);
        cp.layer(home.file("ant"));
        cp.layer(home.file("external"));
        cp.jarsIn(home.file("lib"));
        cp.layer(home.file("middleware"));
        cp.jarsIn(home.file("middleware"));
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
        // public
        for (File m : moduleDirs) {
            cp.layer(new File(m, "extension"));
            cp.layer(new File(m, "hyext"));
            cp.layer(m);
        }
        // client
        for (File m : moduleDirs) {
            File client = new File(m, "client");
            cp.layer(new File(client, "extension"));
            cp.layer(new File(client, "hyext"));
            cp.layer(client);
        }
        // private
        for (File m : moduleDirs) {
            File meta = new File(m, "META-INF");
            cp.layer(new File(meta, "extension"));
            cp.layer(new File(meta, "hyext"));
            cp.layer(meta);
            cp.layer(new File(meta, "extra"));
        }
        cp.jarsUnder(home.file("langlib"), true);
        cp.classFolder(home.file("ejb"));
        cp.jarsIn(home.file("ejb"));
        cp.layer(home.file("hotwebs/nccloud/WEB-INF"));
        cp.layer(home.file("hotwebs/ncchr/WEB-INF"));
        cp.classFolder(home.file("resources"));
        return cp.entries();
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
            out.add(new Entry(chosen.getPath(), sourcesOf(chosen)));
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
