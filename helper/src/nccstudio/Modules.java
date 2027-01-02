package nccstudio;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Business components of a project: a folder with `META-INF/module.xml`, whose
 * `<module name="...">` is the Home module (`modules/<name>`) it deploys to.
 */
final class Modules {
    private static final Pattern NAME = Pattern.compile("<module\\b[^>]*?\\bname\\s*=\\s*[\"']([^\"']+)[\"']");
    /** Build output and tool folders, never part of a component's sources. */
    static final List<String> SKIP = Arrays.asList(
            "out", "bin", "build", "target", "node_modules", "dist", "classes");

    private Modules() {}

    static boolean isModule(File dir) {
        return new File(dir, "META-INF/module.xml").isFile();
    }

    /** The module.xml name, or null. It becomes a folder of the Home: refused unless it is one plain name. */
    static String name(File moduleRoot) {
        File xml = new File(moduleRoot, "META-INF/module.xml");
        if (!xml.isFile()) {
            return null;
        }
        String text;
        try {
            // module.xml is often gb2312; the name is ASCII either way.
            text = new String(ApiIndex.readAll(new FileInputStream(xml)), "ISO-8859-1");
        } catch (IOException e) {
            return null;
        }
        Matcher m = NAME.matcher(text);
        return m.find() ? SafeFiles.module(m.group(1).trim(), "（" + xml + " 的 name）") : null;
    }

    /** The component a file or folder belongs to: the nearest folder up to the project with module.xml. */
    static File enclosing(File f, File project) {
        File p = f.isDirectory() ? f : f.getParentFile();
        java.nio.file.Path root = project.getAbsoluteFile().toPath();
        while (p != null && p.getAbsoluteFile().toPath().startsWith(root)) {
            if (isModule(p)) {
                return p;
            }
            if (p.getAbsoluteFile().toPath().equals(root)) {
                break;
            }
            p = p.getParentFile();
        }
        return null;
    }

    /**
     * The components a selection covers: for a folder, every component in it (a
     * component may hold others, like a project root with its own module.xml), else
     * the one around it. No paths: the whole project.
     */
    static Set<File> covered(File project, List<String> paths) {
        Set<File> out = new LinkedHashSet<File>();
        if (paths.isEmpty()) {
            below(project, out, 0);
            return out;
        }
        for (String path : paths) {
            File f = SafeFiles.absolute(path);
            int before = out.size();
            if (f.isDirectory()) {
                below(f, out, 0);
            }
            File m = enclosing(f, project);
            if (out.size() == before && m != null) {
                out.add(m);
            }
        }
        return out;
    }

    private static void below(File dir, Set<File> out, int depth) {
        if (isModule(dir)) {
            out.add(dir);
        }
        File[] children = dir.listFiles();
        if (children == null || depth > 6) {
            return;
        }
        Arrays.sort(children);
        for (File c : children) {
            if (c.isDirectory() && !skipped(c) && !"src".equals(c.getName())) {
                below(c, out, depth + 1);
            }
        }
    }

    /** A folder of the component being scanned that is another component, scanned on its own. */
    static boolean nested(File dir) {
        return isModule(dir);
    }

    static boolean skipped(File dir) {
        String n = dir.getName();
        return n.startsWith(".") || SKIP.contains(n);
    }
}
