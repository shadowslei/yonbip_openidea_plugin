package nccstudio;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Which classes a patch takes, on a made-up project; run by build.sh, fails with an exception. */
public final class PatchTest {
    private static final long T = 1700000000000L;
    private static final String IN_ZIP = "replacement/modules/m/classes/a/";
    private static File root;
    private static File project;
    private static Home home;
    private static int exports;

    public static void main(String[] args) throws IOException {
        root = Files.createTempDirectory("nccstudio-patch-test").toFile();
        try {
            project = new File(root, "be");
            write("be/META-INF/module.xml", "<module name=\"m\"/>", T);
            write("home/ierp/bin/prop.xml", "", T);
            write("home/ufjdk/release", "JAVA_VERSION=\"1.8.0_202\"\n", T);
            new File(root, "home/middleware").mkdirs();
            new File(root, "home/modules").mkdirs();
            new File(root, "home/hotwebs/nccloud").mkdirs();
            new File(root, "out").mkdirs();
            home = Home.open(new File(root, "home").getPath());

            // The latest build wins, and its inner classes only.
            source("A", T);
            cls("out/classes", "A", "old", 52, T + 10000);
            cls("out/classes", "A$Gone", "old", 52, T + 10000);
            cls("out/production/be", "A", "new", 52, T + 20000);
            cls("out/production/be", "A$1", "new", 52, T + 20000);
            cls("out/production/idea", "A", "idea", 52, T + 15000);
            Map<String, String> zip = export(false, "A");
            eq(zip.get("A.class") + zip.get("A$1.class") + zip.containsKey("A$Gone.class"), "newnewfalse");
            // Whichever folder that is.
            cls("out/classes", "A", "newest", 52, T + 30000);
            eq(export(false, "A").get("A.class"), "newest");
            // An output set in Project Structure counts too.
            cls("bin", "A", "configured", 52, T + 40000);
            eq(export(false, "A").get("A.class"), "configured");
            eq(plan("A").get("rows").toString().contains("bin") + "", "true");

            // Older than the source: refused, exported on request, only reported without the flag.
            source("B", T + 50000);
            cls("out/classes", "B", "b", 52, T);
            refused(Patch.STALE, "B.java", false, "A", "B");
            eq(export(true, "B").get("B.class"), "b");
            eq(export(null, "B").get("B.class"), "b");

            // Every source without a class, at once.
            source("C", T);
            source("D", T);
            refused("没有编译后的 class", "C.java", true, "C", "D");
            refused("没有编译后的 class", "D.java", true, "C", "D");

            // Too new for the Home's JDK, in an inner class as well; fine when the Home's JDK is unknown.
            source("E", T);
            cls("out/classes", "E", "e", 52, T + 1);
            cls("out/classes", "E$1", "e", 65, T + 1);
            refused("Java 21", "E.java", true, "E");
            Home known = home;
            home = null;
            eq(export(false, "E").get("E.class"), "e");
            home = known;

            Json plan = plan("A", "B", "C", "E");
            eq(plan.get("total") + " " + plan.get("stale") + " " + plan.get("missing") + " " + plan.get("version"), "4 1 1 1");
            eq(new File(root, "out").list().length + "", exports + ""); // a refusal leaves no file
            System.out.println("patch classes ok");
        } finally {
            delete(root);
        }
    }

    private static Map<String, Object> request(String... names) {
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        List<Object> files = new ArrayList<Object>();
        List<Object> paths = new ArrayList<Object>();
        for (String n : names) {
            String path = new File(project, "src/public/a/" + n + ".java").getPath();
            files.add(new LinkedHashMap<String, Object>(Collections.singletonMap("path", path)));
            paths.add(path);
        }
        req.put("files", files);
        req.put("paths", paths);
        req.put("outputs", new ArrayList<Object>(Arrays.asList("bin")));
        req.put("patchName", "p" + exports);
        req.put("exportPath", new File(root, "out").getPath());
        req.put("provider", "p");
        req.put("department", "d");
        return req;
    }

    /** Class file name → the text written into it. */
    private static Map<String, String> export(Boolean allowStale, String... names) throws IOException {
        Map<String, Object> req = request(names);
        if (allowStale != null) {
            req.put("allowStale", allowStale);
        }
        Json result = Patch.export(home, project, req);
        exports++;
        Map<String, String> out = new LinkedHashMap<String, String>();
        ZipFile zip = new ZipFile(String.valueOf(result.get("zip")));
        try {
            for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                ZipEntry entry = e.nextElement();
                if (entry.getName().startsWith(IN_ZIP)) {
                    byte[] b = ApiIndex.readAll(zip.getInputStream(entry));
                    out.put(entry.getName().substring(IN_ZIP.length()), new String(b, 8, b.length - 8, StandardCharsets.UTF_8));
                }
            }
        } finally {
            zip.close();
        }
        return out;
    }

    private static Json plan(String... names) throws IOException {
        return (Json) Patch.plan(home, project, request(names)).get("classes");
    }

    private static void refused(String why, String file, boolean allowStale, String... names) throws IOException {
        try {
            export(allowStale, names);
        } catch (Main.UserError e) {
            if (e.getMessage().contains(why) && e.getMessage().contains(file) && !e.getMessage().contains("A.java")) {
                return;
            }
            throw new AssertionError("unexpected refusal: " + e.getMessage());
        }
        throw new AssertionError("not refused: " + why);
    }

    private static void source(String name, long time) throws IOException {
        write("be/src/public/a/" + name + ".java", "class " + name + " {}", time);
    }

    private static void cls(String dir, String name, String text, int major, long time) throws IOException {
        byte[] t = text.getBytes(StandardCharsets.UTF_8);
        byte[] b = new byte[8 + t.length];
        System.arraycopy(new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE, 0, 0, 0, (byte) major}, 0, b, 0, 8);
        System.arraycopy(t, 0, b, 8, t.length);
        File f = new File(project, dir + "/a/" + name + ".class");
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), b);
        f.setLastModified(time);
    }

    private static void write(String path, String text, long time) throws IOException {
        File f = new File(root, path);
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
        f.setLastModified(time);
    }

    private static void eq(String got, String want) {
        if (!want.equals(got)) {
            throw new AssertionError("got " + got + ", want " + want);
        }
    }

    private static void delete(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                delete(c);
            }
        }
        f.delete();
    }
}
