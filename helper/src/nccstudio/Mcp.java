package nccstudio;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An MCP server over stdio (newline-delimited JSON-RPC 2.0), started by the Zed
 * extension as a context server: `java -jar nccstudio-helper.jar mcp [--project R]`.
 * Its tools are the plugin's features, so Zed's AI agent can find APIs, copy
 * files to the Home and export patches.
 *
 * Tools take `project` (the project root); without it, the `--project` the server
 * was started with, else the working directory.
 */
final class Mcp {
    private static final String PROTOCOL = "2024-11-05";

    private final PrintStream out;
    private final File defaultProject;

    private Mcp(PrintStream out, File defaultProject) {
        this.out = out;
        this.defaultProject = defaultProject;
    }

    static void serve(String[] args) throws Exception {
        PrintStream real = new PrintStream(System.out, true, "UTF-8");
        // Nothing but protocol messages may reach stdout.
        System.setOut(new PrintStream(System.err, true, "UTF-8"));
        String p = Main.parseFlags(args).get("project");
        File project = p == null || p.trim().isEmpty() ? null : new File(p.trim()).getAbsoluteFile();
        Mcp server = new Mcp(real, project);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
        for (String line; (line = in.readLine()) != null; ) {
            if (!line.trim().isEmpty()) {
                server.handle(line);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void handle(String line) {
        Map<String, Object> msg;
        try {
            msg = JsonIn.object(line);
        } catch (RuntimeException e) {
            send(Json.obj().put("jsonrpc", "2.0").put("id", null)
                    .put("error", Json.obj().put("code", -32700).put("message", "Parse error")));
            return;
        }
        Object id = msg.get("id");
        String method = JsonIn.str(msg, "method");
        if (id == null) {
            return; // notifications (initialized, cancelled) need no answer
        }
        Map<String, Object> params = msg.get("params") instanceof Map ? (Map<String, Object>) msg.get("params")
                : new LinkedHashMap<String, Object>();
        Object result;
        try {
            if ("initialize".equals(method)) {
                String version = JsonIn.str(params, "protocolVersion");
                result = Json.obj().put("protocolVersion", version.isEmpty() ? PROTOCOL : version)
                        .put("capabilities", Json.obj().put("tools", Json.obj()))
                        .put("serverInfo", Json.obj().put("name", "yonbip-premium").put("version", Main.VERSION))
                        .put("instructions", "YonBIP 高级版（NC Cloud）开发工具：按接口地址/action 查找类、复制配置到 Home、"
                                + "导出补丁包、更新 Home 类路径、数据源。每个工具的 project 参数是项目根目录的绝对路径。");
            } else if ("ping".equals(method)) {
                result = Json.obj();
            } else if ("tools/list".equals(method)) {
                result = Json.obj().put("tools", tools());
            } else if ("tools/call".equals(method)) {
                Map<String, Object> arguments = params.get("arguments") instanceof Map
                        ? (Map<String, Object>) params.get("arguments") : new LinkedHashMap<String, Object>();
                result = call(JsonIn.str(params, "name"), arguments);
            } else {
                send(Json.obj().put("jsonrpc", "2.0").put("id", id)
                        .put("error", Json.obj().put("code", -32601).put("message", "Method not found: " + method)));
                return;
            }
        } catch (Exception e) {
            send(Json.obj().put("jsonrpc", "2.0").put("id", id)
                    .put("error", Json.obj().put("code", -32603).put("message", String.valueOf(e.getMessage()))));
            return;
        }
        send(Json.obj().put("jsonrpc", "2.0").put("id", id).put("result", result));
    }

    private void send(Json message) {
        synchronized (out) {
            out.println(message.toString());
            out.flush();
        }
    }

    // ---------------------------------------------------------------- tools

    private static Json tools() {
        List<Json> t = new ArrayList<Json>();
        t.add(tool("yonbip_find_api",
                "按接口地址查找 YonBIP 高级版的类：OpenAPI 地址（uapbd/supplier/query、/nccloud/api/...）、前端请求"
                        + "（/nccloud/pu/est/queryfeeexp.do 或 pu.est.queryfeeexp）、类名或方法名。项目源码给出文件和行号，Home 里的给出类名和 jar。",
                props(prop("query", "string", "接口地址、action 名、类名或方法名"), project(),
                        prop("limit", "integer", "最多列出几个（默认 15）")),
                "query"));
        t.add(tool("yonbip_copy_to_home",
                "把项目文件复制到 Home，供运行中的中间件使用。kind=config：组件的 src/client/yyconfig → hotwebs/nccloud/WEB-INF/extend/yyconfig，"
                        + "META-INF 里的 *.upm/*.rest → modules/<模块>/META-INF；kind=resources：组件的 resources 目录 → Home/resources。"
                        + "会覆盖 Home 里的同名文件，调用前先告诉用户。",
                props(prop("kind", "string", "config 或 resources"),
                        array("paths", "组件目录或其中的文件（绝对路径）；不传 = 整个项目"), project()),
                "kind"));
        t.add(tool("yonbip_export_patch",
                "导出 NCC 补丁包（zip）：class 取自编译输出，含 installpatch.xml、packmetadata.xml、readme.txt。"
                        + "默认值（提供者、部门、导出目录、适用版本等）来自项目的 .zed/yonbip.json 的 patch 部分。",
                props(array("paths", "要导出的文件或目录（绝对路径）；不传且 git=false = 整个项目"),
                        prop("git", "boolean", "导出 Git 里未提交的修改（不含删除和未跟踪文件）"),
                        prop("patchName", "string", "补丁名称（默认 patch_补丁_V1_提供者_时间）"),
                        prop("patchDesc", "string", "补丁描述"),
                        prop("patchType", "string", "BUG修复补丁 / 新增功能补丁 / 适应性补丁 / 多语言补丁 / 升级补丁 / 文档补丁 / 诊断补丁"),
                        prop("exportPath", "string", "导出目录（默认 .zed/yonbip.json 里的，再没有就是 项目/out/patches）"),
                        prop("provider", "string", "提供者"), prop("department", "string", "提供者部门"),
                        prop("includeSrc", "boolean", "包含源码（默认 true）"),
                        bugs(), project()),
                null));
        t.add(tool("yonbip_update_classpath",
                "按 Home 重新生成项目的 .classpath（源码目录 + Home 的所有类库），Zed 的 Java 扩展据此提供补全和跳转。",
                props(project()), null));
        t.add(tool("yonbip_home_info", "Home 的情况：版本、中间件类型、hotwebs、JDK。", props(project()), null));
        t.add(tool("yonbip_datasources", "列出 Home 的数据源（ierp/bin/prop.xml），不含密码。", props(project()), null));
        t.add(tool("yonbip_test_datasource", "用 Home 里保存的配置和密码测试一个数据源的连接。",
                props(prop("name", "string", "数据源名称"), project()), "name"));
        t.add(tool("yonbip_init_project",
                "初始化项目：写 .zed/yonbip.json（Home 等设置）、.classpath、.zed/tasks.json（启动中间件、复制到 Home、导出补丁等任务）"
                        + "和 .zed/debug.json（调试中间件）。",
                props(project(), prop("home", "string", "YonBIP 高级版 Home 目录（第一次初始化时需要，除非项目里有原 IDEA 插件的配置）")),
                null));
        return Json.arr(t);
    }

    private static Json tool(String name, String description, Json properties, String required) {
        Json schema = Json.obj().put("type", "object").put("properties", properties);
        if (required != null) {
            schema.put("required", Collections.singletonList(required));
        }
        return Json.obj().put("name", name).put("description", description).put("inputSchema", schema);
    }

    private static Json props(Object[]... entries) {
        Json o = Json.obj();
        for (Object[] e : entries) {
            o.put((String) e[0], e[1]);
        }
        return o;
    }

    private static Object[] prop(String name, String type, String description) {
        return new Object[] {name, Json.obj().put("type", type).put("description", description)};
    }

    private static Object[] array(String name, String description) {
        return new Object[] {name, Json.obj().put("type", "array").put("items", Json.obj().put("type", "string"))
                .put("description", description)};
    }

    private static Object[] bugs() {
        Json item = Json.obj().put("type", "object").put("properties", Json.obj()
                .put("bugNum", Json.obj().put("type", "string"))
                .put("bugDesc", Json.obj().put("type", "string")));
        return new Object[] {"bugs", Json.obj().put("type", "array").put("items", item).put("description", "BUG 号和描述")};
    }

    private static Object[] project() {
        return prop("project", "string", "项目根目录的绝对路径（含业务组件的目录，例如 .../mxbc/be）");
    }

    private Json call(String name, Map<String, Object> a) {
        try {
            String text;
            File project = project(a);
            if ("yonbip_init_project".equals(name)) {
                String home = JsonIn.str(a, "home");
                text = Zed.init(project, home.isEmpty() ? null : home);
            } else {
                Map<String, Object> config = Zed.config(project);
                if ("yonbip_find_api".equals(name)) {
                    text = Zed.find(project, config, JsonIn.str(a, "query"), Zed.intOf(a.get("limit"), 15));
                } else if ("yonbip_copy_to_home".equals(name)) {
                    text = Zed.copy(project, config, JsonIn.str(a, "kind"), paths(a));
                } else if ("yonbip_export_patch".equals(name)) {
                    List<String> paths = Boolean.TRUE.equals(a.get("git")) ? Zed.gitChanges(project) : paths(a);
                    if (paths.isEmpty() && !Boolean.TRUE.equals(a.get("git"))) {
                        paths = Collections.singletonList(project.getPath());
                    }
                    Map<String, Object> req = new LinkedHashMap<String, Object>();
                    for (String k : Arrays.asList("patchName", "patchDesc", "patchType", "exportPath", "provider",
                            "department", "includeSrc", "bugs")) {
                        if (a.get(k) != null && !"".equals(a.get(k))) {
                            req.put(k, a.get(k));
                        }
                    }
                    text = Zed.patch(project, config, paths, req);
                } else if ("yonbip_update_classpath".equals(name)) {
                    text = Zed.classpath(project, config);
                } else if ("yonbip_home_info".equals(name)) {
                    text = Json.pretty(JsonIn.object(Zed.home(config).describe().toString()));
                } else if ("yonbip_datasources".equals(name)) {
                    text = Zed.datasources(config);
                } else if ("yonbip_test_datasource".equals(name)) {
                    text = Zed.testDatasource(config, JsonIn.str(a, "name"));
                } else {
                    throw new Main.UserError("未知工具：" + name);
                }
            }
            return Json.obj().put("content", Collections.singletonList(text(text)));
        } catch (Main.UserError e) {
            return error(e.getMessage());
        } catch (Exception e) {
            return error(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private File project(Map<String, Object> a) {
        String p = JsonIn.str(a, "project");
        File f = !p.isEmpty() ? new File(p) : defaultProject != null ? defaultProject : new File(System.getProperty("user.dir"));
        f = f.getAbsoluteFile();
        if (!f.isDirectory()) {
            throw new Main.UserError("项目目录不存在：" + f + "（请传 project：项目根目录的绝对路径）");
        }
        return f;
    }

    private static List<String> paths(Map<String, Object> a) {
        return Main.paths(a);
    }

    private static Json text(String s) {
        return Json.obj().put("type", "text").put("text", s);
    }

    private static Json error(String message) {
        return Json.obj().put("content", Collections.singletonList(text("✗ " + message))).put("isError", true);
    }
}
