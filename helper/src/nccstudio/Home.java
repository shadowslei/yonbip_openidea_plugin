package nccstudio;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.List;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** A YonBIP Premium (NC Cloud) Home directory. */
final class Home {
    static final String TOMCAT_MAIN = "ufmiddle.start.tomcat.StartDirectServer";
    static final String WJ_MAIN = "ufmiddle.start.wj.StartDirectServer";

    final File dir;
    private String mainClass;

    private Home(File dir) {
        this.dir = dir;
    }

    static Home open(String path) {
        File dir = new File(path).getAbsoluteFile();
        if (!dir.isDirectory()) {
            throw new Main.UserError("Home 目录不存在：" + dir);
        }
        Home home = new Home(dir);
        List<String> missing = new ArrayList<String>();
        for (String required : new String[] {"middleware", "modules", "ierp/bin/prop.xml"}) {
            if (!home.file(required).exists()) {
                missing.add(required);
            }
        }
        if (!missing.isEmpty()) {
            throw new Main.UserError("不是有效的 YonBIP 高级版 Home（缺少 " + missing + "）：" + dir);
        }
        return home;
    }

    File file(String relative) {
        return new File(dir, relative.replace('/', File.separatorChar));
    }

    /**
     * The server's main class: the plugin for IDEA looks for the WJ starter in
     * middleware/core.jar and otherwise uses the Tomcat one.
     */
    String mainClass() {
        if (mainClass != null) {
            return mainClass;
        }
        mainClass = TOMCAT_MAIN;
        File core = file("middleware/core.jar");
        if (core.isFile()) {
            JarFile jar = null;
            try {
                jar = new JarFile(core);
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (name.contains("ufmiddle") && name.contains("StartDirectServer.class") && name.contains("wj")) {
                        mainClass = WJ_MAIN;
                        break;
                    }
                }
            } catch (IOException ignored) {
                // keep the Tomcat starter
            } finally {
                closeQuietly(jar);
            }
        }
        return mainClass;
    }

    /** The modules installed in the Home (modules/<name>). */
    List<String> modules() {
        List<String> names = new ArrayList<String>();
        File[] children = file("modules").listFiles();
        if (children != null) {
            Arrays.sort(children);
            for (File c : children) {
                if (c.isDirectory()) {
                    names.add(c.getName());
                }
            }
        }
        return names;
    }

    /** The hot web applications present under hotwebs/. */
    List<String> hotwebs() {
        List<String> names = new ArrayList<String>();
        File[] children = file("hotwebs").listFiles();
        if (children != null) {
            Arrays.sort(children);
            for (File c : children) {
                if (c.isDirectory() && new File(c, "WEB-INF").isDirectory()) {
                    names.add(c.getName());
                }
            }
        }
        return names;
    }

    /** The major Java version of the Home's own JDK (ufjdk or jdk), 0 when unknown. */
    int bundledJdkMajor() {
        for (String candidate : new String[] {"ufjdk", "jdk", "ufjdk/Contents/Home"}) {
            File release = file(candidate + "/release");
            if (!release.isFile()) {
                continue;
            }
            Properties p = new Properties();
            InputStream in = null;
            try {
                in = new FileInputStream(release);
                p.load(in);
                String v = p.getProperty("JAVA_VERSION", "").replace("\"", "").trim();
                return javaMajor(v);
            } catch (IOException ignored) {
                // try the next one
            } finally {
                closeQuietly(in);
            }
        }
        return 0;
    }

    static int javaMajor(String version) {
        if (version == null || version.isEmpty()) {
            return 0;
        }
        String[] parts = version.split("[._+-]");
        try {
            int first = Integer.parseInt(parts[0]);
            if (first == 1 && parts.length > 1) {
                return Integer.parseInt(parts[1]);
            }
            return first;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    Json describe() {
        return Json.obj()
                .put("home", dir.getPath())
                .put("mainClass", mainClass())
                .put("modules", modules().size())
                .put("hotwebs", Json.arr(hotwebs()))
                .put("bundledJdk", bundledJdkMajor());
    }

    static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // nothing to do
            }
        }
    }

    static void closeQuietly(JarFile c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // nothing to do
            }
        }
    }
}
