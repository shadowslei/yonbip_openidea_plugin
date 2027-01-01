package nccstudio;

import java.io.File;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Helper process for the OpenIDEA YonBuilder Premium plugin.
 *
 * The OpenIDEA plugin runs as a sandboxed WebAssembly component and can neither
 * scan an arbitrary Home directory nor write binary files. It starts this jar
 * (`java -jar nccstudio-helper.jar <command> --flag value ...`) and reads one
 * line of JSON from stdout: {"ok":true,...} or {"ok":false,"error":"..."}.
 *
 * Commands:
 *   version                         helper version
 *   inspect --home H                validate a Home and describe it
 *   sync    --home H --project R    write .project / .classpath / .openidea/run.toml
 *           --libraries-out F       also write the Home's libraries, grouped, as JSON to F
 *   convert-gbk --project R         convert the UTF-8 sources on stdin ({"files": [...]}) to GBK
 *   write-settings --project R --from F --expect HASH|absent
 *                                   replace .openidea/settings.toml with F unless it changed meanwhile
 *           [--hotwebs nccloud,fs,yonbip] [--exmodules a,b] [--xmx 1024m]
 *           [--jdk17 auto|true|false] [--java auto|java|/path/to/bin/java]
 *           [--vmextra "-Da=b -Dc=d"] [--no-classpath] [--no-runconfig]
 *   legacy  --project R             settings the original IDEA plugin left in the project
 *   db-list --home H                the Home's data sources (prop.xml), types and drivers
 *   db-test --home H                test a connection; request JSON on stdin
 *   db-save --home H                save / copy / design / delete a data source; JSON on stdin
 *   copy-config    --home H --project R   yyconfig / upm / rest of the components → Home; {"paths":[...]} on stdin
 *   copy-resources --home H --project R   the components' resources folders → Home/resources; same stdin
 *   patch-plan     --project R            the selection's components and module names; same stdin
 *   patch-export   --project R [--home H] build <exportPath>/<patchName>.zip; the patch form as JSON on stdin
 *
 * Zed (tasks print text, see Zed): zed-init, zed-classpath, zed-run, zed-copy, zed-patch, zed-find, zed-db
 *   mcp [--project R]                MCP server over stdio for Zed's AI agent (see Mcp)
 *
 * Requests with passwords come on stdin so they never appear in a process listing.
 *
 * Compiled for Java 8 so it runs on the JDK of older Homes as well.
 */
public final class Main {
    public static final String VERSION = "0.9.0";

    public static void main(String[] args) {
        if (args.length > 0 && "mcp".equals(args[0])) {
            try {
                Mcp.serve(args);
            } catch (Exception e) {
                System.err.println("mcp: " + e);
                System.exit(1);
            }
            return;
        }
        if (args.length > 0 && args[0].startsWith("zed-")) {
            try {
                System.setOut(new PrintStream(System.out, true, "UTF-8"));
                System.setErr(new PrintStream(System.err, true, "UTF-8"));
            } catch (UnsupportedEncodingException ignored) {
                // default encoding
            }
            System.exit(Zed.main(args));
        }
        PrintStream out;
        try {
            out = new PrintStream(System.out, true, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            out = System.out;
        }
        Json result;
        try {
            result = run(args);
        } catch (UserError e) {
            result = Json.obj().put("ok", false).put("error", e.getMessage());
        } catch (Exception e) {
            result = Json.obj().put("ok", false).put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        out.println(result.toString());
        out.flush();
        System.exit(Boolean.TRUE.equals(result.get("ok")) ? 0 : 1);
    }

    static Json run(String[] args) throws Exception {
        if (args.length == 0) {
            throw new UserError("缺少命令：version | inspect | sync | write-settings | convert-gbk | legacy | db-list | db-test | db-save | api-find | api-export | api-sources | copy-config | copy-resources | patch-plan | patch-export");
        }
        String command = args[0];
        Map<String, String> flags = parseFlags(args);
        if ("version".equals(command)) {
            return Json.obj().put("ok", true).put("version", VERSION).put("java", System.getProperty("java.version"));
        }
        if ("inspect".equals(command)) {
            Home home = Home.open(require(flags, "home"));
            return home.describe().put("ok", true);
        }
        if ("db-list".equals(command)) {
            return new Datasources(Home.open(require(flags, "home"))).list();
        }
        if ("db-test".equals(command)) {
            return new Datasources(Home.open(require(flags, "home"))).test(JsonIn.object(stdin()));
        }
        if ("db-save".equals(command)) {
            return new Datasources(Home.open(require(flags, "home"))).save(JsonIn.object(stdin()));
        }
        if ("api-find".equals(command)) {
            String project = flags.get("project");
            String out = flags.get("out");
            return ApiIndex.find(Home.open(require(flags, "home")),
                    project == null ? null : new File(project).getAbsoluteFile(),
                    require(flags, "query"), flags.containsKey("refresh"), out == null ? null : new File(out));
        }
        if ("api-export".equals(command)) {
            String project = flags.get("project");
            return ApiIndex.export(Home.open(require(flags, "home")),
                    project == null ? null : new File(project).getAbsoluteFile(),
                    new File(require(flags, "out")), flags.containsKey("refresh"));
        }
        if ("api-sources".equals(command)) {
            return ApiIndex.projectEndpoints(new File(require(flags, "project")).getAbsoluteFile());
        }
        if ("copy-config".equals(command) || "copy-resources".equals(command)) {
            Home home = Home.open(require(flags, "home"));
            File project = projectDir(flags);
            List<String> paths = paths(JsonIn.object(stdin()));
            return "copy-config".equals(command) ? HomeCopy.config(home, project, paths)
                    : HomeCopy.resources(home, project, paths);
        }
        if ("patch-plan".equals(command)) {
            String home = flags.get("home");
            return Patch.plan(home == null ? null : Home.open(home), projectDir(flags), JsonIn.object(stdin()));
        }
        if ("patch-export".equals(command)) {
            String home = flags.get("home");
            return Patch.export(home == null ? null : Home.open(home), projectDir(flags), JsonIn.object(stdin()));
        }
        if ("legacy".equals(command)) {
            return Legacy.read(new File(require(flags, "project")).getAbsoluteFile());
        }
        if ("convert-gbk".equals(command)) {
            return GbkConverter.convert(projectDir(flags), strings(JsonIn.object(stdin()), "files"));
        }
        if ("write-settings".equals(command)) {
            return ProjectSettings.replace(projectDir(flags), new File(require(flags, "from")), require(flags, "expect"));
        }
        if ("sync".equals(command)) {
            Home home = Home.open(require(flags, "home"));
            File project = new File(require(flags, "project")).getAbsoluteFile();
            if (!project.isDirectory()) {
                throw new UserError("项目目录不存在：" + project);
            }
            Settings settings = Settings.from(flags, home);
            Json result = Json.obj().put("ok", true);
            if (!flags.containsKey("no-classpath")) {
                List<Classpath.Entry> libraries = Classpath.collect(home);
                ProjectFiles.Written written = ProjectFiles.writeEclipse(project, libraries);
                result.put("libraries", libraries.size())
                        .put("sources", Json.arr(written.sources))
                        .put("encodings", SourceEncodings.scan(project, written.sources).json())
                        .put("classpathFile", written.classpath.getPath())
                        .put("backup", written.backup == null ? null : written.backup.getPath());
                String out = flags.get("libraries-out");
                if (out != null) {
                    ProjectSettings.writeLibraries(new File(out), libraries);
                }
            }
            if (!flags.containsKey("no-runconfig")) {
                boolean changed = ProjectFiles.writeServerRunConfig(project, home, settings);
                result.put("runConfig", new File(project, ".openidea/run.toml").getPath())
                        .put("runConfigChanged", changed)
                        .put("mainClass", home.mainClass())
                        .put("javaCommand", settings.javaCommand)
                        .put("vmOptions", settings.vmOptions(home));
            }
            return result;
        }
        throw new UserError("未知命令：" + command);
    }

    static File projectDir(Map<String, String> flags) {
        File project = new File(require(flags, "project")).getAbsoluteFile();
        if (!project.isDirectory()) {
            throw new UserError("项目目录不存在：" + project);
        }
        return project;
    }

    /** The request's `paths` list (absolute paths). */
    static List<String> paths(Map<String, Object> req) {
        return strings(req, "paths");
    }

    static List<String> strings(Map<String, Object> req, String key) {
        List<String> out = new java.util.ArrayList<String>();
        Object v = req.get(key);
        if (v instanceof List) {
            for (Object o : (List<?>) v) {
                if (o != null && !String.valueOf(o).trim().isEmpty()) {
                    out.add(String.valueOf(o).trim());
                }
            }
        }
        return out;
    }

    static String stdin() throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[8192];
        for (int n; (n = System.in.read(b)) > 0; ) {
            out.write(b, 0, n);
        }
        return new String(out.toByteArray(), "UTF-8");
    }

    static Map<String, String> parseFlags(String[] args) {
        Map<String, String> flags = new HashMap<String, String>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("--")) {
                throw new UserError("无法识别的参数：" + a);
            }
            String key = a.substring(2);
            // --vmextra's value may itself start with "--" (--add-opens=...).
            if (i + 1 < args.length && ("vmextra".equals(key) || !args[i + 1].startsWith("--"))) {
                flags.put(key, args[++i]);
            } else {
                flags.put(key, "true");
            }
        }
        return flags;
    }

    static String require(Map<String, String> flags, String key) {
        String v = flags.get(key);
        if (v == null || v.trim().isEmpty()) {
            throw new UserError("缺少参数 --" + key);
        }
        return v.trim();
    }

    /** An error whose message is shown to the user as is. */
    static final class UserError extends RuntimeException {
        UserError(String message) {
            super(message);
        }
    }
}
