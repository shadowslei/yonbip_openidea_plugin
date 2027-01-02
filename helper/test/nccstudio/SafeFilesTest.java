package nccstudio;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Nothing is read or written outside the project and the Home; run by build.sh, fails with an exception. */
public final class SafeFilesTest {
    private interface Action {
        Object run() throws IOException;
    }

    private static File root;
    private static File project;
    private static Home home;

    public static void main(String[] args) throws IOException {
        root = Files.createTempDirectory("nccstudio-safe").toFile();
        try {
            project = file("proj");
            write("home/ierp/bin/prop.xml", "");
            file("home/middleware").mkdirs();
            file("home/hotwebs/nccloud").mkdirs();
            file("home/modules").mkdirs();
            file("out").mkdirs();
            write("outside/secret.upm", "OUTSIDE");
            home = Home.open(file("home").getPath());
            names();
            copies();
            patches();
            conversions();
            settings();
            eq(read("outside/secret.upm"), "OUTSIDE");
            eq(Arrays.toString(file("outside").list()), "[secret.upm]");
            System.out.println("safe files ok");
        } finally {
            Patch.delete(file("proj"));
            for (Path p : walk(root.toPath())) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static void names() {
        for (String good : new String[] {"pu", "uapbd", "my-mod_1", "a.b", "a..b", "采购"}) {
            eq(SafeFiles.module(good, ""), good);
        }
        for (String bad : new String[] {"", ".", "..", "...", "../x", "a/b", "a\\b", "/abs", "C:", "a\nb", "a\0b", "x."}) {
            eq(SafeFiles.isSegment(bad) + " " + bad, "false " + bad);
        }
    }

    private static void copies() throws IOException {
        component("pu");
        write("proj/c/META-INF/a.upm", "A");
        write("proj/c/resources/r/x.txt", "X");
        write("proj/c/src/client/yyconfig/modules/y.xml", "Y");
        eq(String.valueOf(config().get("copied")), "2");
        eq(read("home/modules/pu/META-INF/a.upm") + read("home/hotwebs/nccloud/WEB-INF/extend/yyconfig/modules/y.xml"), "AY");
        eq(config().get("copied") + " " + config().get("unchanged"), "0 2");
        eq(String.valueOf(HomeCopy.resources(home, project, none()).get("copied")), "1");

        // The module name of a project file must not lead out of the Home.
        for (String name : new String[] {"../../outside", "..", "/tmp/x", "a\\..\\..\\b"}) {
            component(name);
            refused("模块名称不合法", SafeFilesTest::config);
            refused("模块名称不合法", () -> HomeCopy.resources(home, project, none()));
        }
        component("pu");

        // A folder of the Home that is elsewhere, and a file that is a link.
        component("linked");
        link("home/modules/linked", "outside");
        refused("外面", SafeFilesTest::config);
        file("home/modules/linked").delete();
        component("pu");
        write("proj/c/META-INF/a.upm", "B");
        file("home/modules/pu/META-INF/a.upm").delete();
        link("home/modules/pu/META-INF/a.upm", "outside/secret.upm");
        refused("符号链接", SafeFilesTest::config);
        file("home/modules/pu/META-INF/a.upm").delete();
        link("home/modules/pu/META-INF/a.upm", "outside/new.upm"); // dangling
        refused("符号链接", SafeFilesTest::config);
        file("home/modules/pu/META-INF/a.upm").delete();
        // Links inside the Home stay usable.
        write("home/real/.keep", "");
        component("inner");
        link("home/modules/inner", "home/real");
        eq(String.valueOf(config().get("copied")), "1");
        eq(read("home/real/META-INF/a.upm"), "B");
        component("pu");

        // A source that is elsewhere; nothing else of the selection is copied either.
        write("proj/c/META-INF/b.upm", "B2");
        link("proj/c/META-INF/z.upm", "outside/secret.upm");
        refused("没有读取", SafeFilesTest::config);
        eq(file("home/modules/pu/META-INF/b.upm").exists() + "", "false");
        file("proj/c/META-INF/z.upm").delete();
        link("proj/c/resources/dir", "outside");
        refused("没有读取", () -> HomeCopy.resources(home, project, none()));
        file("proj/c/resources/dir").delete();

        // `/proj-other` only starts like `/proj`.
        write("proj-other/META-INF/module.xml", "<module name=\"other\"/>");
        write("proj-other/META-INF/o.upm", "O");
        eq(String.valueOf(Modules.enclosing(file("proj-other/META-INF/o.upm"), project)), "null");
        refused("没有读取", () -> HomeCopy.config(home, project, Arrays.asList(file("proj-other").getPath())));
        refused("没有读取", () -> HomeCopy.config(home, project, Arrays.asList(project.getPath() + "/../proj-other")));
    }

    private static void patches() throws IOException {
        String upm = file("proj/c/META-INF/a.upm").getPath();
        eq(String.valueOf(export(upm, "").get("files")), "1");
        eq(String.valueOf(export(upm, "typed").get("entries")).contains("modules/typed/") + "", "true");
        for (String name : new String[] {"../../../../outside", "..", "a/b"}) {
            refused("模块名称不合法", () -> export(upm, name));
            component(name);
            refused("模块名称不合法", () -> export(upm, ""));
            component("pu");
        }
        refused("没有读取", () -> export(file("outside/secret.upm").getPath(), "pu"));
        refused("没有读取", () -> export(project.getPath() + "/c/../../outside/secret.upm", "pu"));
        link("proj/c/META-INF/z.upm", "outside/secret.upm");
        refused("没有读取", () -> export(file("proj/c").getPath(), ""));
        file("proj/c/META-INF/z.upm").delete();
        // A class that is a link out of its output folder.
        write("proj/c/src/public/a/K.java", "class K {}");
        file("proj/out/classes/a").mkdirs();
        link("proj/out/classes/a/K.class", "outside/secret.upm");
        refused("没有读取", () -> export(file("proj/c/src/public/a/K.java").getPath(), ""));
        // The zip replaces a link of its name.
        link("out/p.zip", "outside/secret.upm");
        link("out/p.zip.part", "outside/secret.upm");
        eq(String.valueOf(export(upm, "").get("ok")), "true");
        eq(Files.isSymbolicLink(file("out/p.zip").toPath()) + "", "false");
        file("out/p.zip").delete();
        file("out/p.zip.part").delete();
        eq(Arrays.toString(file("out").list()), "[]"); // refusals leave nothing
    }

    private static void conversions() throws IOException {
        final String java = "c/src/public/a/K.java";
        final String text = "// 甲 \u0e01";
        write("proj/" + java, text);
        final File backups = file("proj/" + GbkConverter.BACKUPS);
        Action convert = () -> GbkConverter.convert(project, Arrays.asList(java));

        backups.mkdirs();
        link("proj/" + GbkConverter.BACKUPS + "/.gitignore", "outside/secret.upm");
        refused("符号链接", convert);
        new File(backups, ".gitignore").delete();
        Patch.delete(backups);
        link("proj/" + GbkConverter.BACKUPS, "outside");
        refused("符号链接", convert);
        backups.delete();
        Patch.delete(file("proj/.openidea"));
        link("proj/.openidea", "outside");
        refused("符号链接", convert);
        file("proj/.openidea").delete();
        // Also a source reached through one, and a name that would put the backup elsewhere.
        link("proj/alias", "proj/c");
        refused("符号链接", () -> GbkConverter.convert(project, Arrays.asList("alias/src/public/a/K.java")));
        file("proj/alias").delete();
        eq(read("proj/" + java), text);

        write("proj/" + GbkConverter.BACKUPS + "/.gitignore", "mine");
        Json done = GbkConverter.convert(project, Arrays.asList("c/../../proj/" + java));
        eq(read("proj/" + GbkConverter.BACKUPS + "/.gitignore"), "mine");
        eq(new String(Files.readAllBytes(new File(String.valueOf(done.get("backup")), java).toPath()), "UTF-8"), text);
        Patch.delete(file("proj/.openidea"));
    }

    private static void settings() throws IOException {
        write("new.toml", "a = 1\n");
        Action settings = () -> ProjectSettings.replace(project, file("new.toml"), ProjectSettings.ABSENT);
        link("proj/.openidea", "outside");
        refused("符号链接", settings);
        file("proj/.openidea").delete();
        eq(String.valueOf(((Json) settings.run()).get("ok")), "true");
        eq(read("proj/.openidea/settings.toml"), "a = 1\n");

        for (String name : new String[] {".classpath", ".project"}) {
            file("proj/" + name).delete();
            link("proj/" + name, "outside/" + (".project".equals(name) ? "absent" : "secret.upm"));
            refused("符号链接", () -> ProjectFiles.writeEclipse(project, new ArrayList<Classpath.Entry>()));
            file("proj/" + name).delete();
        }
        write("proj/.classpath", "<mine/>");
        link("proj/.classpath.bak", "outside/secret.upm");
        refused("符号链接", () -> ProjectFiles.writeEclipse(project, new ArrayList<Classpath.Entry>()));
        eq(read("proj/.classpath"), "<mine/>");
        file("proj/.classpath.bak").delete();
        ProjectFiles.writeEclipse(project, new ArrayList<Classpath.Entry>());
        eq(read("proj/.classpath.bak"), "<mine/>");

        link("proj/.openidea/run.toml", "outside/secret.upm");
        refused("符号链接", () -> ProjectFiles.writeServerRunConfig(project, home,
                Settings.from(new LinkedHashMap<String, String>(), home)));
    }

    // ---------------------------------------------------------------- helpers

    private static List<String> none() {
        return Collections.<String>emptyList();
    }

    private static Json config() throws IOException {
        return HomeCopy.config(home, project, none());
    }

    private static void component(String name) throws IOException {
        write("proj/c/META-INF/module.xml", "<module name=\"" + name + "\"/>");
    }

    private static Json export(String path, String module) throws IOException {
        Map<String, Object> row = new LinkedHashMap<String, Object>();
        row.put("path", path);
        row.put("module", module);
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("files", new ArrayList<Object>(Collections.singletonList(row)));
        req.put("patchName", "p");
        req.put("overwrite", true);
        req.put("exportPath", file("out").getPath());
        req.put("provider", "p");
        req.put("department", "d");
        Json r = Patch.export(home, project, req);
        if (!Files.exists(file("out/p.zip.part").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            file("out/p.zip").delete();
        }
        return r;
    }

    private static void refused(String why, Action action) throws IOException {
        try {
            action.run();
        } catch (Main.UserError e) {
            if (e.getMessage().contains(why)) {
                return;
            }
            throw new AssertionError("unexpected refusal: " + e.getMessage());
        }
        throw new AssertionError("not refused: " + why);
    }

    private static void link(String path, String target) throws IOException {
        file(path).getParentFile().mkdirs();
        Files.createSymbolicLink(file(path).toPath(), file(target).toPath());
    }

    private static File file(String path) {
        return new File(root, path);
    }

    private static void write(String path, String text) throws IOException {
        file(path).getParentFile().mkdirs();
        Files.write(file(path).toPath(), text.getBytes("UTF-8"));
    }

    private static String read(String path) throws IOException {
        return new String(Files.readAllBytes(file(path).toPath()), "UTF-8");
    }

    /** Deepest first, links not followed. */
    private static List<Path> walk(Path dir) throws IOException {
        List<Path> all = new ArrayList<Path>();
        try (java.util.stream.Stream<Path> s = Files.walk(dir)) {
            s.forEach(all::add);
        }
        Collections.reverse(all);
        return all;
    }

    private static void eq(String got, String want) {
        if (!want.equals(got)) {
            throw new AssertionError("got " + got + ", want " + want);
        }
    }
}
