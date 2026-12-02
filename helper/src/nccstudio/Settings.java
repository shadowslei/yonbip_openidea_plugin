package nccstudio;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** How the middleware is started: the options of the IDEA plugin's server configuration. */
final class Settings {
    static final String DEFAULT_HOTWEBS = "nccloud,fs,yonbip";

    /** IDEA plugin: added when the module's language level is 17. */
    static final String[] ADD_OPENS = {
        "java.base/java.lang", "java.base/java.lang.reflect", "java.base/jdk.internal.reflect",
        "java.base/java.lang.invoke", "java.base/java.io", "java.base/java.nio.charset", "java.base/java.net",
        "java.base/java.util.concurrent", "java.base/java.util.concurrent.atomic", "java.base/java.util",
        "java.xml/javax.xml", "java.xml/javax.xml.stream", "java.rmi/sun.rmi.transport",
        "java.prefs/java.util.prefs", "java.naming/javax.naming", "java.management/javax.management",
        "jdk.compiler/com.sun.tools.javac.comp", "jdk.compiler/com.sun.tools.javac.file",
        "jdk.compiler/com.sun.tools.javac.main", "jdk.compiler/com.sun.tools.javac.model",
        "jdk.compiler/com.sun.tools.javac.parser", "jdk.compiler/com.sun.tools.javac.processing",
        "jdk.compiler/com.sun.tools.javac.tree", "jdk.compiler/com.sun.tools.javac.util",
        "jdk.compiler/com.sun.tools.javac.jvm", "java.desktop/java.awt.image", "java.desktop/sun.awt",
        "java.base/java.security", "java.base/java.lang.ref", "java.desktop/javax.swing",
        "java.desktop/javax.accessibility", "java.desktop/java.beans", "java.desktop/java.awt",
        "java.desktop/sun.swing", "java.desktop/java.awt.color",
    };

    final String hotwebs;
    final String exModules;
    final String xmx;
    final boolean jdk17;
    /** The launcher for the run configuration: an absolute path, or `java` (OpenIDEA's project JDK). */
    final String javaCommand;
    /** Further VM options, appended after the template (e.g. -Dnc.HomeFront=true). */
    final List<String> vmExtra;

    private Settings(String hotwebs, String exModules, String xmx, boolean jdk17, String javaCommand,
            List<String> vmExtra) {
        this.vmExtra = vmExtra;
        this.hotwebs = hotwebs;
        this.exModules = exModules;
        this.xmx = xmx;
        this.jdk17 = jdk17;
        this.javaCommand = javaCommand;
    }

    static Settings from(Map<String, String> flags, Home home) {
        String hotwebs = orDefault(flags.get("hotwebs"), DEFAULT_HOTWEBS);
        String exModules = orDefault(flags.get("exmodules"), "");
        String xmx = orDefault(flags.get("xmx"), "1024m");
        if (!xmx.matches("\\d+[kKmMgG]?")) {
            throw new Main.UserError("最大堆内存格式不对（例如 1024m、4g）：" + xmx);
        }
        String jdk = orDefault(flags.get("jdk17"), "auto");
        boolean jdk17;
        if ("auto".equals(jdk)) {
            jdk17 = home.bundledJdkMajor() >= 17;
        } else {
            jdk17 = Boolean.parseBoolean(jdk);
        }
        String java = orDefault(flags.get("java"), "auto");
        if ("auto".equals(java)) {
            java = javaFor(home);
        } else if (!"java".equals(java) && !new File(java).canExecute()) {
            throw new Main.UserError("Java 命令不存在或不可执行：" + java);
        }
        List<String> vmExtra = splitOptions(orDefault(flags.get("vmextra"), ""));
        for (String o : vmExtra) {
            if (!o.startsWith("-")) {
                throw new Main.UserError("其他 VM 参数要以 - 开头：" + o);
            }
        }
        return new Settings(hotwebs, exModules, xmx, jdk17, java, vmExtra);
    }

    /**
     * The JDK the middleware should run on: the Home's own JDK when it runs on this machine
     * (a Home copied from a Linux server carries a Linux JDK), else on macOS an installed JDK
     * of the same major version, else `java`, which OpenIDEA resolves to the project JDK.
     */
    static String javaFor(Home home) {
        String exe = System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java";
        for (String dir : new String[] {"ufjdk", "jdk", "ufjdk/Contents/Home"}) {
            File java = home.file(dir + "/bin/" + exe);
            if (java.isFile() && runs(java.getPath(), "-version")) {
                return java.getPath().replace('\\', '/');
            }
        }
        int major = home.bundledJdkMajor();
        File javaHome = new File("/usr/libexec/java_home");
        if (major > 0 && javaHome.canExecute()) {
            String java = pickInstalled(output(javaHome.getPath(), "-V"), major, System.getProperty("os.arch", ""));
            if (java != null) {
                return java;
            }
        }
        return "java";
    }

    /**
     * From `java_home -V` output, the bin/java of the first installed JDK of `major`:
     * this machine's architecture first, never the browser plug-in's JRE.
     */
    static String pickInstalled(String listing, int major, String osArch) {
        if (listing == null) {
            return null;
        }
        String arch = osArch.contains("aarch64") || osArch.contains("arm") ? "arm64" : "x86_64";
        java.util.regex.Pattern line = java.util.regex.Pattern.compile(
                "^\\s*(\\S+)\\s+\\(([^)]*)\\).*?(/\\S.*)$");
        String fallback = null;
        for (String l : listing.split("\\r?\\n")) {
            java.util.regex.Matcher m = line.matcher(l);
            if (!m.matches() || Home.javaMajor(m.group(1)) != major || m.group(3).contains("Internet Plug-Ins")) {
                continue;
            }
            File java = new File(m.group(3).trim(), "bin/java");
            if (!java.canExecute()) {
                continue;
            }
            if (m.group(2).equals(arch)) {
                return java.getPath();
            }
            if (fallback == null) {
                fallback = java.getPath();
            }
        }
        return fallback;
    }

    private static boolean runs(String... cmd) {
        return output(cmd) != null;
    }

    /** Output (stdout and stderr) of `cmd` when it exits with 0, else null. */
    private static String output(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getOutputStream().close();
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            java.io.InputStream in = p.getInputStream();
            byte[] b = new byte[4096];
            for (int n; (n = in.read(b)) > 0; ) {
                buf.write(b, 0, n);
            }
            return p.waitFor() == 0 ? new String(buf.toByteArray(), "UTF-8") : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String orDefault(String v, String d) {
        return v == null || v.trim().isEmpty() ? d : v.trim();
    }

    /** The VM options of the IDEA plugin's server template, with the values filled in. */
    List<String> vmOptions(Home home) {
        String h = home.dir.getPath().replace('\\', '/');
        List<String> o = new ArrayList<String>();
        o.add("-Dnc.exclude.modules=" + exModules);
        o.add("-Dnc.runMode=develop");
        o.add("-Dnc.server.location=" + h);
        o.add("-DEJBConfigDir=" + h + "/ejbXMLs");
        o.add("-Dorg.owasp.esapi.resources=" + h + "/ierp/bin/esapi");
        o.add("-DExtServiceConfigDir=" + h + "/ejbXMLs");
        o.add("-Duap.hotwebs=" + hotwebs);
        o.add("-Duap.disable.codescan=false");
        o.add("-Xmx" + xmx);
        o.add("-Dfile.encoding=UTF-8");
        o.add("-Duser.timezone=GMT+8");
        if (System.getProperty("os.name", "").toLowerCase().contains("mac")) {
            o.add("-Dapple.awt.UIElement=true");
        }
        if (jdk17) {
            for (String pkg : ADD_OPENS) {
                o.add("--add-opens=" + pkg + "=ALL-UNNAMED");
            }
        }
        o.addAll(vmExtra);
        return o;
    }

    /** A VM option line split like a shell would: whitespace-separated, "double quotes" group. */
    static List<String> splitOptions(String line) {
        List<String> out = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        boolean any = false;
        for (char c : line.toCharArray()) {
            if (c == '"') {
                quoted = !quoted;
                any = true;
            } else if (Character.isWhitespace(c) && !quoted) {
                if (any) {
                    out.add(cur.toString());
                    cur.setLength(0);
                    any = false;
                }
            } else {
                cur.append(c);
                any = true;
            }
        }
        if (any) {
            out.add(cur.toString());
        }
        return out;
    }

    static String joinOptions(List<String> options) {
        StringBuilder sb = new StringBuilder();
        for (String o : options) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(o.matches(".*\\s.*") ? '"' + o + '"' : o);
        }
        return sb.toString();
    }
}
