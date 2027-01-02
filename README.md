# YonBuilder Premium Studio for OpenIDEA

把 IDEA 插件「YonBuilder-Premium-Studio」（YonBIP 高级版开发插件）移植到 [OpenIDEA](https://openidea.sh)。
当前是**第一阶段**：Home 配置、数据源配置与连接测试、更新 Home 类路径、生成中间件 Run/Debug 配置。

## 原理

OpenIDEA 的插件是沙箱里的 WebAssembly 组件，不能像 IDEA 插件那样直接改模块和类库。
但 OpenIDEA 自己能做三件事：

- 没有 Maven/Gradle 的项目，会读 Eclipse 的 `.classpath`：源码目录、输出目录和 jar 都从这里来（jdtls）；
- 默认的 Java 分析器 java-analyzer 不读 `.classpath`，只认 Project Structure › Libraries，它存在 `.openidea/settings.toml`；
- 运行配置存在 `.openidea/run.toml`，其中 Application 类型的配置用项目类路径 Run / Debug（调试走 java-debug，断点可用）。

所以插件只负责界面（命令、菜单、Home 配置对话框），实际工作交给插件自带的 `nccstudio-helper.jar`：
扫描 Home → 写 `.project`、`.classpath` 和 Libraries，并在 `.openidea/run.toml` 里写入（或更新）「YonBIP高级版中间件」这一项，其他运行配置不动。 OpenIDEA 只在打开项目时读取 run.toml：配置写入或变化后，要 File → Close Project 再重新打开项目，运行配置列表里才会出现它（配置没变时不重写）。

| 原插件功能 | 这里的做法 |
|---|---|
| Home配置（Alt+H） | 工具菜单 / 项目右键「YonBIP高级版项目工具」/ Alt+H 打开对话框，按项目保存；第一次打开时读取原插件的配置 |
| 数据源（Home配置里的数据库部分） | Home配置 › 数据源 页：选择数据源、设置基准库，修改类型/驱动/地址/端口/库名/OID/用户/密码；测试连接、保存数据源、复制为…、设为 design、删除（design 不能删）。类型和驱动来自 Home 的 `ierp/bin/dbdriverset.xml` |
| 更新Home类路径 | 生成 `.classpath`，并把同样的类库写入 Project Structure › Libraries；类库顺序与原插件一致：驱动、ant、external、lib、middleware、framework、各模块 public/client/private（每一层 extension、hyext 在前，private 含 extra）、langlib、ejb、nccloud、ncchr、resources；每组里所有 class 目录排在 jar 前面，所以放进任一模块 `classes` 的补丁类优先于 jar 里的同名类；同名不同版本的 jar 只保留最新版 |
| 中间件调试服务 | 生成 Application 运行配置：启动类自动识别（wj / tomcat），VM 参数沿用原插件模板，JDK 17 自动加 `--add-opens`；模块设为项目根（启动类在 Home 的 jar 里，OpenIDEA 自己找不到模块） |

## 安装

1. OpenIDEA（0.1.56 及以上）：设置 › 插件 › ⚙ › 从包文件安装插件…，选择从 [Releases](https://github.com/shadowslei/yonbip_openidea_plugin/releases) 下载的 `.oiplugin`；上架后也可以在 插件 › 可用 里搜索安装。
2. 安装时授予 `process:java`（运行辅助 jar，需要 Java 8+）。
3. 项目需要被信任（OpenIDEA 只在受信任的项目里运行外部程序）。

## 使用

1. 打开高级版项目（业务组件结构为 `<组件>/src/public|private|client`）。
2. Alt+H 打开 **Home配置**：选择 Home → 自动检查 → 点击「保存并更新类路径」。
   用原 IDEA 插件开发过的项目，第一次打开时会自动读取原来的配置，确认后保存即可：
   - `.idea/NCHomeConfigSetting.xml` 里的 Home 路径；
   - 原插件的中间件运行配置（`.idea/workspace.xml` 或 `.run/`）里的 hotwebs、排除模块、堆内存，以及标准模板以外的 VM 参数（放进「其他 VM 参数」）；
   - 以上没有的，再从 `.nc-home-config.json` 补 Home 路径、hotwebs、VM 参数。
   只读这些字段，开发者账号、密码、token、数据源密码都不读。
3. 在运行配置里选择「YonBIP高级版中间件」，Run 或 Debug。Debug 需要 OpenIDEA 的 Java 调试器（java-debug），第一次会提示安装。
4. 以后 Home 更新了（装了新盘），在项目右键 › YonBIP高级版项目工具 › 更新Home类路径。
5. 改数据库：Home配置 › **数据源** 页。改完先「测试连接」，再「保存数据源」；改动直接写入 Home 的 `ierp/bin/prop.xml`。

数据源说明：

- 只改动涉及的 `<dataSource>` 段和 `<securityDataSource>`，其余内容逐字保留；每次写入前把原文件备份为 `ierp/bin/prop.xml.nccstudio.bak`。
- 和原插件一样：保存后 `securityDataSource` 指向刚保存的数据源（删除后回到 design）；基准库在保存时生效。
- 密码不会发到对话框页面，也不会出现在命令行里（经 stdin 交给辅助 jar）。密码框留空表示沿用已保存的密码；类型、驱动、地址、端口、库名或用户改过后不能沿用，测试、保存、复制、设为 design 都要重新输入，已保存的密码不会发给别的服务器。
- `isEncode=true` 时用 Home 自己的 `nc.vo.framework.rsa.Encode`（lib/basic.jar）加密；也能读取 `#` 开头的 AES 密码（需要 `ierp/bin/key.properties`）。
- 测试连接用 dbdriverset.xml 指定的驱动 jar（Oracle 会加上 orai18n），30 秒超时。

说明：

- Libraries 存在项目的 `.openidea/settings.toml`（`projectStructure.libraries`）里，重新打开项目后仍在，也用于 Java 代码分析和运行配置的 `${classpath}`。本插件只管理名称以「YonBIP Home ·」开头的库：每次更新或切换 Home 时整组替换，所以不要在这些库里手工加 jar，请另建一个库；其他库和设置保持原样。设置文件不是有效的 TOML、刚被别处改过或是符号链接时不写入，并提示原因。
- 源码以 GBK 为主而项目没有设置编码时，把项目编码设为 GBK（`editor.encodings.project`）：OpenIDEA 整个项目用一种编码编译，默认 UTF-8，GBK 源码会报 `unmappable character`。已经设置过的不改。GBK 项目里有 UTF-8 的 Java 文件时，会列出来并询问是否转换成 GBK：同意后先备份到项目的 `.openidea/encoding-backup/<时间>/`（不进 Git），全部核对无误才写入，写入失败自动恢复。只改编码，GBK 没有的字（泰文、表情符号等）写成 `\uXXXX` 转义，编译结果不变。不同意就不改源码。源码或备份路径上有符号链接时不转换。
- 项目里原有的、不是本插件生成的 `.classpath` 会先备份成 `.classpath.bak`。
- 编译输出在 `out/classes`。
- 运行用的 JDK：Home 自带的 JDK 能在本机运行就用它；从 Linux 服务器拷来的 Home 自带的是 Linux JDK，这时在 macOS 上用 `java_home` 找本机同版本的 JDK（2312 是 17）；都找不到就用 OpenIDEA 的项目 JDK。
- 0.1.0 生成的 `.run/YonBIP高级版中间件.run.xml` 会在同步时自动删除。

### 按接口地址查找类

**全局搜索（推荐）**：按两次 Shift，切到「YonBIP接口」页，直接输入接口地址、类名或方法名。项目源码里的接口回车直接跳到那一行；Home jar 里的接口回车复制类名（需要 `clipboard` 权限），再用 ⌘O 粘贴打开。索引在「更新Home类路径」时自动重建，也可以在这一页选「重建索引」或运行命令「重建接口索引」。项目源码里的 `@Path` 接口还会出现在搜索的「All」和 Endpoints 中（随文件修改自动更新）。

**前端请求（action.xml）**：同一页也能查前端发到后端的请求。输入浏览器里看到的 `/nccloud/pu/est/queryfeeexp.do`（带 `http://host:port` 也行）、action 名 `pu.est.queryfeeexp` 或完整类名，标题以「前端」开头，描述里带 xml 里的 `<label>`。映射来自 `yyconfig/modules/**` 下所有带 `<clazz>` 的 xml：

- 项目里各模块的 `src/client/yyconfig`（同名 action 以项目为准）；
- Home 的 `hotwebs/nccloud/WEB-INF/extend/yyconfig`、`WEB-INF/classes/yyconfig`、`external/classes` 下的 `yyconfig`；
- Home 的 `hotwebs/nccloud/WEB-INF/lib/*.jar`、`external/lib/*.jar` 里的 `yyconfig/**.xml`（按 jar 缓存）。

Action 类在项目里有源码时，回车直接打开这个类；没有源码但 xml 在项目里时打开 xml 那一行；都在 Home 里时复制类名。

**对话框**：Tools → 「按接口地址查找类」（Ctrl+Alt+U）。输入 OpenAPI 地址（`uapbd/supplier/query`、`/nccloud/api/pu/invoice/save`，带 `http://host:port` 和 `?参数` 也可以）、类名或方法名，列出对应的类和方法：

- 来源：项目源码里的 `@Path`，加上 Home 的 `modules`、`hotwebs` 下所有 jar 和 `META-INF/classes` 里编译好的 `@Path`（类上的路径 + 方法上的路径）。项目源码里的同名类优先。
- 第一次查找读取所有 jar（mixue2305 约 3100 个，10 秒左右），结果按 jar、class 目录和 action xml 缓存在 `~/.nccstudio/api-index/`，之后约 1 秒；文件的大小或修改时间变了会自动重读，「重建索引」强制全部重读。
- 完全匹配排在最前（左侧绿条）；没有完全匹配时按路径段、方法名相近程度列出。
- 项目源码的结果可「打开源码」直接跳到行；Home 里的类点「复制类名」，再用 Navigate → Class（作用域 All Places）粘贴打开反编译的类。

### 复制到 Home

项目视图右键 →「YonBIP高级版项目工具」，选中组件目录（或项目根目录 = 全部组件）：

- **复制鉴权、upm、rest文件到Home**：每个组件（含 `META-INF/module.xml` 的目录）的 `src/client/yyconfig/**` → `hotwebs/nccloud/WEB-INF/extend/yyconfig/`；`META-INF` 里的 `*.upm`、`*.rest` → `modules/<module.xml 的 name>/META-INF/`。
- **复制resources目录下文件到Home**：组件里的每个 `resources` 目录 → `<Home>/resources/`。
- module.xml 的 `name` 必须是单个目录名（不能有 `..`、`/`、`\` 等）；源文件必须在项目里，目标必须在 Home 里，经符号链接指向外面的拒绝。全部检查通过才开始复制。
- 同名文件覆盖，内容相同的跳过；结果列出复制了哪些文件。中间件运行中需要重启。

### 导出补丁包

- 项目视图右键 →「YonBIP高级版项目工具 → 导出补丁包」：导出所选的文件/目录（没选 = 整个项目）。
- 提交窗口的提交信息菜单 →「导出补丁包（本次提交的文件）」：导出本次提交包含的文件（删除的不导出；需要 `vcs.read` 权限）。
- 对话框与原插件一致：补丁名称（默认 `patch_补丁_V1_提供者_时间`）、类型、优先级、提供者/部门（必填，会记住）、导出目录、是否带源码、适用版本/OS/中间件/数据库、BUG 列表、安装说明。
- 结构按 NCC 补丁：`src/public` → `replacement/modules/<模块>/classes`，`src/private` → `modules/<模块>/META-INF/classes`，`src/client` → `hotwebs/nccloud/WEB-INF/classes`，`yyconfig` → `replacement/hotwebs/nccloud/WEB-INF/extend/yyconfig`，`resources` → `replacement/resources`，`META-INF`/`METADATA` → `modules/<模块>/…`，`*.sql` → `sql/`；另生成 `installpatch.xml`、`packmetadata.xml`、`readme.txt`。
- class 取自项目的编译输出目录：`.classpath` 的 output（默认 `out/classes`）、`out/production/*`（OpenIDEA 和 IDEA 的编译输出），以及 Project Structure 里设置的输出目录。同一个类在多个目录里都有时取最近编译的那一份，内部类 `$*.class` 和主类取自同一个目录。对话框列出每个 Java 文件的 class 来自哪里、什么时候编译的。
- 模块名（module.xml 或对话框里填写的）必须是单个目录名；所选文件必须在项目里，不读取经符号链接指向外面的文件。
- 没有编译过的文件，或 class 的 Java 版本高于 Home 自带 JDK（中间件加载不了）时不导出；class 比源码旧时先列出来，确认后才导出。

## 权限说明

| 权限 | 用途 |
|---|---|
| `process:java` | 运行插件包里自带的 `nccstudio-helper.jar`（源码在 `helper/`，由 `build.sh` 构建后嵌入 wasm）。它在用户执行命令时：扫描 Home 的 jar 生成 `.classpath`、`.openidea/run.toml` 和 `.openidea/settings.toml` 里的 Libraries；读写 Home 的 `ierp/bin/prop.xml`（数据源，含加密的密码）；用 JDBC 测试用户配置的数据库连接；建立接口索引（缓存在项目的 `.openidea/` 下）；把组件的 yyconfig/upm/rest/resources 复制到 Home；把编译输出和源码打成补丁 zip。除测试数据库连接外不访问网络，不上传任何数据。 |
| `project.read` | 读取项目根目录和所选文件。 |
| `storage` | 按项目保存 Home 配置和补丁对话框的默认值。 |
| `clipboard` | 复制类名、补丁路径。 |
| `vcs.read` | 提交窗口「导出补丁包」时读取本次提交的文件列表。 |

## 构建

```bash
./build.sh                         # 构建辅助 jar → cargo test → 构建 wasm 并检查
./build.sh pack .keys/nccstudio.key  # 另外签名并打包到 dist/
```

需要：JDK 9+、Rust + `wasm32-wasip2` 目标、`openidea-plugin` 命令行工具（见 build.sh 开头）。
`vendor/openidea-plugin` 是 OpenIDEA v0.1.56 的 Rust SDK（Apache-2.0）。`.keys/` 下是本地签名私钥，不要提交。

## 许可

Apache-2.0，见 [LICENSE](LICENSE)。本项目是独立实现的社区工具，与用友网络科技股份有限公司无关，也不是其官方产品。

## 后续阶段

- 第二阶段：状态栏切换数据源、MCP 服务。
- 第三阶段：导出预制脚本、数据字典、OpenAPI 工具、跨层引用检查、提交检查、多语抽取。
