package nccstudio;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * The IDEA plugin's "复制鉴权、upm、rest文件到Home" and "复制resources目录下文件到Home":
 * project files the running middleware only sees once they are in the Home.
 *
 * - `src/client/yyconfig/**` of each component → `hotwebs/nccloud/WEB-INF/extend/yyconfig/`
 * - `*.upm` and `*.rest` of each component's `META-INF` → `modules/<module.xml name>/META-INF/`
 * - every `resources` folder of a component → `<Home>/resources/`
 *
 * Folders are merged and files overwritten, as the IDEA plugin does; files whose
 * content is already the same are left alone and counted as unchanged. Everything is
 * checked before the first file is written: sources must be in the project and targets in
 * the Home, also through symbolic links ({@link SafeFiles}).
 */
final class HomeCopy {
    private static final int LIST_LIMIT = 40;

    private HomeCopy() {}

    private static final class Copy {
        final File from;
        final File to;

        Copy(File from, File to) {
            this.from = from;
            this.to = to;
        }
    }

    static final class Result {
        int copied;
        int unchanged;
        final List<String> files = new ArrayList<String>();
        final java.util.Set<String> modules = new java.util.LinkedHashSet<String>();
        final List<String> skipped = new ArrayList<String>();

        Json json() {
            return Json.obj().put("ok", true).put("copied", copied).put("unchanged", unchanged)
                    .put("files", Json.arr(files)).put("more", Math.max(0, copied - files.size()))
                    .put("modules", Json.arr(new ArrayList<String>(modules))).put("skipped", Json.arr(skipped));
        }
    }

    /** yyconfig, upm and rest files. */
    static Json config(Home home, File project, List<String> paths) throws IOException {
        Result r = new Result();
        List<Copy> copies = new ArrayList<Copy>();
        File yyconfig = home.file("hotwebs/nccloud/WEB-INF/extend/yyconfig");
        Set<File> modules = Modules.covered(project, paths);
        if (modules.isEmpty()) {
            throw new Main.UserError("所选位置下没有业务组件（含 META-INF/module.xml 的目录）");
        }
        for (File m : modules) {
            String name = Modules.name(m);
            r.modules.add(name == null ? m.getName() : name);
            List<File> configs = new ArrayList<File>();
            findYyconfig(m, configs, 0);
            for (File dir : configs) {
                tree(dir, yyconfig, copies);
            }
            if (name == null) {
                r.skipped.add(m.getName() + "：module.xml 里没有 name，upm/rest 没有复制");
                continue;
            }
            File target = home.file("modules/" + name + "/META-INF");
            for (File f : upmAndRest(m)) {
                copies.add(new Copy(f, new File(target, f.getName())));
            }
        }
        copy(copies, home, project, r);
        return r.json();
    }

    /** Every `resources` folder of the components. */
    static Json resources(Home home, File project, List<String> paths) throws IOException {
        Result r = new Result();
        List<Copy> copies = new ArrayList<Copy>();
        Set<File> modules = Modules.covered(project, paths);
        if (modules.isEmpty()) {
            throw new Main.UserError("所选位置下没有业务组件（含 META-INF/module.xml 的目录）");
        }
        File target = home.file("resources");
        for (File m : modules) {
            String name = Modules.name(m);
            r.modules.add(name == null ? m.getName() : name);
            List<File> dirs = new ArrayList<File>();
            findNamed(m, "resources", dirs, 0);
            for (File dir : dirs) {
                tree(dir, target, copies);
            }
        }
        copy(copies, home, project, r);
        return r.json();
    }

    // ---------------------------------------------------------------- finding

    private static void findYyconfig(File dir, List<File> out, int depth) {
        File y = new File(dir, "src/client/yyconfig");
        if (y.isDirectory()) {
            out.add(y);
        }
        File[] children = dir.listFiles();
        if (children == null || depth > 8) {
            return;
        }
        Arrays.sort(children);
        for (File c : children) {
            if (c.isDirectory() && !Modules.skipped(c) && !Modules.nested(c) && !"src".equals(c.getName())) {
                findYyconfig(c, out, depth + 1);
            }
        }
    }

    /** `*.upm` / `*.rest` in every `META-INF` of the component. */
    private static List<File> upmAndRest(File module) {
        List<File> metaInfs = new ArrayList<File>();
        findNamed(module, "META-INF", metaInfs, 0);
        List<File> out = new ArrayList<File>();
        for (File d : metaInfs) {
            File[] files = d.listFiles();
            if (files == null) {
                continue;
            }
            Arrays.sort(files);
            for (File f : files) {
                String n = f.getName().toLowerCase();
                if (f.isFile() && (n.endsWith(".upm") || n.endsWith(".rest"))) {
                    out.add(f);
                }
            }
        }
        return out;
    }

    /** Folders called `name`, not looking inside one once found. */
    private static void findNamed(File dir, String name, List<File> out, int depth) {
        File[] children = dir.listFiles();
        if (children == null || depth > 10) {
            return;
        }
        Arrays.sort(children);
        for (File c : children) {
            if (!c.isDirectory() || Modules.skipped(c) || Modules.nested(c)) {
                continue;
            }
            if (c.getName().equals(name)) {
                out.add(c);
            } else {
                findNamed(c, name, out, depth + 1);
            }
        }
    }

    // ---------------------------------------------------------------- copying

    private static void tree(File from, File to, List<Copy> out) {
        File[] children = from.listFiles();
        if (children == null) {
            return;
        }
        Arrays.sort(children);
        for (File c : children) {
            String n = c.getName();
            if (n.startsWith(".")) {
                continue; // .DS_Store, .svn, .git
            }
            if (c.isDirectory()) {
                tree(c, new File(to, n), out);
            } else {
                out.add(new Copy(c, new File(to, n)));
            }
        }
    }

    private static void copy(List<Copy> copies, Home home, File project, Result r) throws IOException {
        for (Copy c : copies) {
            SafeFiles.checkInput(project, c.from);
            SafeFiles.checkOutput(home.dir, c.to);
        }
        for (Copy c : copies) {
            byte[] bytes = SafeFiles.read(c.from);
            if (c.to.isFile() && c.to.length() == bytes.length && Arrays.equals(bytes, SafeFiles.read(c.to))) {
                r.unchanged++;
                continue;
            }
            SafeFiles.write(home.dir, c.to, bytes);
            c.to.setLastModified(c.from.lastModified());
            r.copied++;
            if (r.files.size() < LIST_LIMIT) {
                r.files.add(relative(home.dir, c.to));
            }
        }
    }

    /** Copies one file, with its time; a link at `to` is replaced, not followed. */
    static void write(File from, File to) throws IOException {
        SafeFiles.mkdirs(to.getParentFile());
        SafeFiles.replace(to, SafeFiles.read(from), to);
        to.setLastModified(from.lastModified());
    }

    static String relative(File root, File f) {
        String r = ProjectFiles.slashes(root.getAbsolutePath());
        String p = ProjectFiles.slashes(f.getAbsolutePath());
        return p.startsWith(r + "/") ? p.substring(r.length() + 1) : p;
    }
}
