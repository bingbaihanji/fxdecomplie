# Soka

**Soka**（读音与日语「そうか」相同，意为“原来如此”）是一个基于 JDK 25 / JavaFX 25 的 Java 字节码反编译桌面工具。支持打开 JAR、ZIP、APK、DEX、目录和单个 class 文件，提供多引擎反编译、字节码视图、全局搜索、用法查找、继承分析、代码导出与 MCP 服务等能力。

## 功能

- **唯一内置引擎 bdec** — 自研 `bdec` 反编译引擎直接内置于 `soka-core`，开箱即用
- **插件化反编译引擎** — Vineflower / CFR / Procyon / JD-Core / JADX 以插件形式提供，按需加载；菜单与设置页中的可用引擎随插件动态变化
- **JADX 插件基于 Maven 依赖** — 使用 `io.github.skylot:jadx-core`、`jadx-java-input` 与 `jadx-dex-input`（1.5.6），不再在仓库内维护 JADX 内核源码；反编译引擎源码仅保留 `bdec`
- **APK/DEX 支持** — 打开 APK 或独立 DEX，自动展开 MultiDex 类、浏览 res/assets/lib/META-INF，并提供 APK 信息标签页；可直接查看原始 DEX 的 Smali，二进制清单和 res XML 解码由 JADX 插件提供
- **插件框架（Sunsen）** — `soka-plugin` 内嵌 Sunsen 插件框架，负责 `plugins/` 目录扫描、类加载隔离、扩展发现与生命周期管理
- **MCP 插件** — MCP 服务重构为独立插件（Jetty + MCP Java SDK），通过插件设置扩展向设置对话框提供 MCP 配置页
- **工作区管理** — 打开 JAR、ZIP、APK、DEX、目录、class 文件，按包树浏览，多工作区标签页
- **代码编辑器** — 语法高亮（VS Code 主题）、行号、代码折叠、Ctrl+Click / Ctrl+B 转到声明，Ctrl+Alt+B 查看实现
- **字节码视图** — javap 风格字节码/汇编展示，与源码视图并列
- **类信息面板** — 访问标志、常量池统计、方法/字段列表
- **全局搜索** — 类名、成员、方法签名、源码全文、注释、资源文件、字节码文本，7 种搜索模式
- **Find Usages** — 基于 ASM 的类、方法和字段引用分析，支持 JVM 描述符区分重载
- **继承引用** — 父类、接口、注解、实现类、子类及方法重写关系的树状展示，双击跳转
- **结构大纲** — 字段/方法/内部类实时列表，点击跳转
- **导出** — 反编译源码导出为目录或 ZIP，支持冲突策略（覆盖/跳过/重命名）
- **多窗口** — 代码标签页可拖拽到独立窗口，跨窗口拖回
- **配置持久化** — 窗口状态、引擎偏好、主题、最近文件自动保存
- **三级缓存** — L2 内存缓存 + L3 磁盘持久化缓存 + 实际反编译流水线，避免重复反编译
- **国际化** — 简体中文 / English 动态切换
- **暗色主题** — 内置 VS Code 暗色主题，支持外部主题 JSON

## 环境要求

- **JDK 25**；JavaFX 25.0.1 由 Maven 依赖提供
- Maven 3.9+（或使用项目内置 `mvnw`）
- 操作系统：Windows / Linux / macOS

## 快速开始

```bash
# 编译并打包
./mvnw clean package -DskipTests

# 运行（Windows PowerShell 使用 .\mvnw.cmd）
java -jar bin/soka.jar

# 启动时自动打开指定文件
java -jar bin/soka.jar --open /path/to/app.jar

# 运行测试
./mvnw test
```

打包成功后在仓库根目录的 `bin/` 下生成：

```
bin/
├── soka.jar                 # 可执行 fat JAR（soka-core + soka-api + soka-plugin + soka-ui 及依赖）
└── plugins/
    ├── soka-plugin-vineflower.jar
    ├── soka-plugin-cfr.jar
    ├── soka-plugin-procyon.jar
    ├── soka-plugin-jd.jar
    ├── soka-plugin-jadx.jar
    └── soka-plugin-mcp.jar
```

> 插件 JAR 是独立产物，可在不重建 `soka.jar` 的情况下增删；删除某个引擎插件后，对应引擎会从菜单和设置页中消失，普通浏览自动回退内置 `bdec`，严格引擎对比不回退。MCP 设置页仅在插件加载后提供。

## 技术栈

| 类别 | 技术 |
|------|------|
| 语言 / 运行时 | Java 25 + JavaFX 25.0.1 |
| 界面 | jfx.incubator.richtext CodeArea（位于 `soka-ui`） |
| 默认反编译引擎 | bdec 1.0.0（内置于 `soka-core`） |
| 插件反编译引擎 | Vineflower 1.12.0 / CFR 0.152 / Procyon 0.6.0 / JD-Core 1.1.3 / JADX 1.5.6（Maven 依赖） |
| 插件框架 | Sunsen（内嵌于 `soka-plugin`） |
| DEX 转换 | dex2jar 2.4.28（`dex-translator`、`d2j-smali`） |
| 字节码分析 | ASM 9.9 |
| 类扫描（vendored） | ClassGraph 4.8.184（`com.bingbaihanji.classgraph`） |
| 缓存 | 自定义 L2/L3 缓存 |
| JSON | Jackson 2.22.4 |
| MCP 插件 | MCP Java SDK 2.2.0 + Jetty 12.1.15 EE11（`soka-plugin-mcp`） |
| 日志 | SLF4J 2.0.17 + Logback 1.5.18 |
| 原生窗口 | JNA 5.17.0（Windows DWM 边框/圆角/标题栏，位于 `soka-ui`） |
| 测试 | JUnit Jupiter 5.12.1 |
| 构建 | Maven 多模块 + Shade Plugin 3.6.0 |

## 项目结构

```
.
├── pom.xml                       # Soka 父 POM：版本、依赖管理、模块聚合
├── soka-api/                     # 插件契约 API（无 JavaFX、无业务实现）
│   └── com/bingbaihanji/soka/api/
│       ├── decompiler/           # Decompiler / DecompilerContext / DecompilerTypeEnum
│       │                         # DecompilerExtension / ApkManifestDecoder / DecompilerParameter
│       └── util/                 # ClassNameUtil
├── soka-plugin/                  # 基于 Sunsen 的插件框架与插件宿主运行时
│   └── com/bingbaihanji/
│       ├── sunsen/               # 内嵌 Sunsen 插件框架：core / api / server 与注解处理器
│       └── soka/plugin/          # SokaPlugins / SokaPluginPaths：plugins 目录解析、插件启停、扩展查询
├── soka-core/                    # 非 UI 核心业务模块（不依赖 JavaFX）
│   ├── com/bingbaihanji/soka/
│   │   ├── app/                  # ApplicationServices：缓存与任务服务装配
│   │   ├── bytecode/             # 字节码签名/元数据解析
│   │   ├── config/               # AppConfig、DecompilerOptions、配置迁移/校验
│   │   ├── constants/            # 应用目录、启动路径与环境变量
│   │   ├── context/              # AppContext 全局生命周期
│   │   ├── decompiler/           # bdec 内置引擎、DecompilerFactory、EngineParameters
│   │   ├── model/                # 数据模型（workspace/comment/search/export/decompiler/reference/android）
│   │   ├── rename/               # 项目级重命名门面与存储/匹配/源码应用/映射编解码
│   │   ├── service/              # 业务服务：android/archive/cache/classscan/comment/decompile/
│   │   │                         # discovery/export/index/navigation/reference/search/task/workspace
│   │   └── util/                 # 国际化、集合、IO、JVM/文本、LruCache 等
│   └── com/bingbaihanji/         # vendored：bdec 内核、ClassGraph、utils(JSONUtils)
├── soka-ui/                      # JavaFX 界面模块 + Application 实现 + 启动器
│   ├── com/bingbaihanji/soka/
│   │   ├── ui/                   # SokaApplication / SokaLauncher、编辑器、树、对话框、设置页等
│   │   ├── controller/           # MainWindow、工作区/搜索/引擎/设置/导出控制器
│   │   └── ui/plugin/            # SettingsExtension：插件设置页扩展点
│   ├── com/bingbaihanji/windows/ # Windows 原生窗口外观（JNA）
│   └── resources/                # 图标、字体、内置主题 CSS/JSON
├── plugin-soka/                  # 插件实现聚合模块（子模块均为薄 JAR，第三方依赖打入各自插件 JAR）
│   ├── plugin-vineflower/        # Vineflower 引擎插件
│   ├── plugin-cfr/               # CFR 引擎插件
│   ├── plugin-procyon/           # Procyon 引擎插件
│   ├── plugin-jd/                # JD-Core 引擎插件
│   ├── plugin-jadx/              # JADX 引擎插件（Maven jadx-core / jadx-java-input / jadx-dex-input）+ APK 清单解码扩展
│   └── plugin-mcp/               # MCP 服务插件（Jetty + MCP SDK + 独立配置 + 设置页扩展）
└── bin/                          # 打包输出（gitignored）：soka.jar 与 plugins/
```

### 模块依赖方向

```
soka-plugin  ←  soka-api  ←  soka-core  ←  soka-ui
                    ↑              ↑            ↑
                    └──── plugin-soka/*（编译期 provided，运行期由宿主 ClassLoader 提供宿主类）─┘
```

- `soka-core` 不依赖 JavaFX；所有界面组件、控制器和 `Application` 实现均在 `soka-ui`。
- `plugin-soka/*` 仅以 `provided` 依赖宿主模块（`soka-api` / `soka-core` / `soka-ui`），运行期宿主类由父 ClassLoader 提供；第三方引擎依赖由 Shade 打入各自插件 JAR，并在 `plugin.json#packagePrefixes` 中声明隔离范围。
- 插件之间的类加载隔离使同一引擎依赖的不同版本互不干扰；宿主 API 与 JavaFX 由父 ClassLoader 统一提供。

## 架构亮点

### 插件机制与内置引擎

`DecompilerTypeEnum` 是轻量引擎元数据（`name` + `version`），其中 `name` 统一作为引擎标识、界面显示名称与配置持久化名称；API 中默认仅内置 `bdec`，其余引擎的类型对象由各自的 `Decompiler` 实现类自行构建并暴露（例如 Vineflower 插件中的 `VineflowerDecompiler.TYPE`），新增引擎插件无需修改 `DecompilerTypeEnum`。修改插件 `TYPE` 的 `name` 后，菜单、状态栏、设置页与配置解析会同步使用新名称。

`DecompilerFactory` 始终注册内置 `bdec`；其余引擎由插件中的 `@Extension` 实现 `DecompilerExtension` 提供，启动时由 Sunsen 扫描并注册。`DecompilerFactory.availableTypes()` / `displayName()` / `EngineParameters.forType()` 统一驱动主菜单、设置页引擎下拉框、导出对话框、引擎对比和回退顺序。普通浏览时，缺失的引擎回退到 `bdec`。插件可通过 `DecompilerExtension.maxClassVersion()` 声明支持的最高 class 版本；旧插件无需实现该默认方法。JD-Core 遇到 Java 21 及以上字节码时优先选用可用的 Vineflower，否则使用 bdec。引擎运行失败后允许尝试其他可用引擎，界面显示实际引擎；MCP 严格对比只执行指定引擎，不使用缓存。

### Android 支持范围

- 选择 **JADX 插件** 时，浏览、刷新、源码搜索、工作区导出及 MCP 源码工具优先读取原始 DEX。可选接口 `DexDecompiler` 不改变旧引擎的 class 输入。插件只复用最近一份 DEX 的软引用索引，按需加载目标类族和同一 DEX 内的有限依赖，不等同于完整的跨 DEX 分析。
- 普通请求在原生输入失败时可降级到转换后的 class，并标出回退；严格引擎对比不切换输入。`get_class_source` 和 `resolve_symbol` 返回 `inputFormat`（`dex` 或 `class`）及 `fallback`。`get_class_info(format="dex")` 可读取原始类和成员访问标志、描述符，不含注解或依赖分析；默认仍为 `class`。
- bdec 和其他 class 引擎、ASM 分析、class Hex 按需触发 dex2jar，不再在打开工作区时转换整个 APK。部分转换仅在当前工作区临时复用，转换失败的方法所在类不作为完整 class 提供。`get_android_info` 的 `conversionWarnings` 只反映已触发的 JVM 转换，空列表不代表所有类均可转换。
- 源码导航可以直接用 DEX 的类、方法、字段签名解析声明。仅供 javac 分析的声明头不作为 class 输出。调用指令分析、桥接委托等仍需转换后的字节码。
- APK 信息页可打开 Application、主 Activity 和组件。解码后的清单、布局、导航图中，使用 Ctrl+点击或 Ctrl+B 跳转到组件、Fragment 和自定义 View；`activity-alias` 跳到 `targetActivity`。`get_android_info` 保留组件 `name`，另返回清单声明名 `declaredName` 和存在时的 `classPath`。
- Android 标签的 **Smali** 直接从原始 DEX 按类反汇编，不由 JVM 指令模拟。普通 class 的同一标签为 **JVM 指令**。MCP 可用 `get_class_bytecode(format="smali")` 分页读取原始指令，不要求 class 转换成功；`method` 过滤仅支持 `asm`。
- 在 Android 源码或 **Smali** 的方法内右键选择 **查看控制流图 (CFG)**。构图直接使用原始 DEX 的跳转指令、switch 表和异常表，不依赖 class 转换。点击基本块默认跳到打开图时使用的视图，可在图中切换 **Java / Smali**，查看已选块的源码行或指令范围。
- bdec 的 **原生 DEX 方法预览** 可以用本机 `android.jar` 和外部库核对类型、成员和受检异常。SDK 搜索顺序为 JVM 参数 `-Dbdec.android.sdk`、`ANDROID_HOME`、`ANDROID_SDK_ROOT` 和常规安装目录。优先匹配清单的 `compileSdk`，缺失时用 `targetSdk`；两者均缺失时才选最新稳定平台。没有匹配平台时仍可使用原有 DEX 分析。
- 可选参数 `-Dbdec.dex.libraries` 只接受本机 JAR / AAR 的绝对路径（Windows 用 `;` 分隔，其他平台用 `:`）。AAR 只索引根目录的 `classes.jar`。例如 `java "-Dbdec.android.sdk=D:\Android\Sdk" "-Dbdec.dex.libraries=D:\libs\api.jar;D:\libs\ui.aar" -jar bin/soka.jar`。指定的库损坏时不生成原生片段，仍可查看 CFG 和 Smali。该功能不改变整类反编译引擎或插件配置。
- CFG 窗口打开时，单击来源编辑器的 Java 语句或 Smali 指令即可反查基本块，同一行对应多个块时会全部高亮。JADX 插件直接提供 DEX 位置；bdec 按需重放目标方法的 DEX 转换，将原始指令关联到最终 Java 行号，不依赖 DEX 调试行。
- bdec 会核对实际 class 的指令、操作数、跳转目标和异常表。局部变量槽号不同时，还会检查每次读取是否来自相同的参数或写入指令。表达式级定位保留合并构造调用、循环头、折叠条件及 `catch` / `finally` 入口的来源。对于内联参数，结合优化前的 DEX 定义和 JVM 栈来源核对；重复调用签名、来源不唯一或超出分析预算时，不补猜测位置。
- 对已验证的同步块，`monitor-enter`、正常释放、异常释放和隐式重抛定位到同一条 `synchronized` 语句。多个 DEX 异常入口被转换器合并时，只有异常类型、汇合指令和异常对象寄存器一致，且能唯一匹配 JVM 处理器与源码行时，才共享 `catch` 或 `finally` 的位置。
- 只有引擎提供并通过源码校验的指令位置才标注“精确映射”。纯 `nop` / `goto` 块可沿唯一正常后继定位，空构造器和隐式返回可定位到声明或方法结束行，这些均标注“结构推断”。反查同一行时会分别显示两类块的数量。没有对应源码行时回退到 Smali，源码刷新后请重新打开 CFG。图中数字是方法内从 0 开始的指令序号，不是字节偏移。源码无法唯一匹配重载时，可直接在 Smali 中选择目标方法。
- `ApkManifestDecoder` 由可选 JADX 插件提供。默认方法 `decodeXml` 允许扩展解码 `res/**/*.xml`；不支持时可查看原始二进制。MCP 的 `get_resource` 可传 `decodeXml: true`。这不等于完整解析 `resources.arsc` 或支持全部资源引用跳转。

#### 原生 DEX 前端的验证范围

Soka 使用原生方法预览辅助 CFG 定位。bdec 的整类浏览和导出仍按需走 dex2jar 与 class 反编译链路，不会用实验性候选替换默认输出。原生前端可以核验部分多路分支、共享标签、查找循环、成员构造和嵌套回调。枚举映射表需要完整的 DEX 引用证据；按需加载的 MultiDex 索引无法证明数组未被其他方法修改时，不折叠该分派。

2026-12-29 使用 diting 的 Debug 和 Release APK 单独验收 `DexFrontend.assessClass`：按应用源码目录中的 52 个顶级声明逐一对照，两版各 **52/52** 个候选通过整批复编。验证时从类路径移除了候选类及其内部类的原始字节码，并用 JVM 桩对照关键路径的返回值、调用顺序和异常。该比例不包含第三方库，也不把内部类和合成类单独计数；它不代表任意 APK 的成功率或 Android 真机行为等价。

### 线程模型

耗时操作按任务类型分流，而不是共用单一线程池：文件发现、索引、搜索、缓存写入等通过 `BackgroundTasks` 的 INTERACTIVE / IO / INDEX / EXPORT 池执行；反编译由 `DecompilerRunner` 的独立固定线程池（`max(2, min(核数/2, 8))`）执行；导出流水线另建有序有界线程池；索引构建使用独立的单线程 INDEX 池，并以虚拟线程并行处理节点。UI 更新通过 `Platform.runLater()` 回到 JavaFX Application Thread。切换类文件时先取消当前反编译任务再提交新任务，避免过期结果覆盖。

### 三级缓存

反编译结果走 `L2 内存缓存 → L3 磁盘缓存 → 实际反编译` 三级流水线。缓存键由 workspaceId（绝对路径 + 内容戳）、输入指纹（class 与原生 DEX 分开计算）、内部名、引擎及其版本、选项 hash 和 key version 组成。L3 写入为异步、尽力而为；超时、失败、取消、bdec / JADX 不完整源码和运行时回退结果不会写入请求引擎的缓存。class 字节码按需从文件树或归档懒加载，不在打开 JAR 时全量预加载；工作区索引另有独立的 GZIP 持久化缓存（`cache/index/v1`，200 MB 配额）。

### 懒加载与内存控制

- 打开工作区时不自动预热工作区索引；全局搜索、Find Usages、继承引用、反混淆、大纲中显式展开方法实现等真正需要索引的操作才按需触发一次构建
- 文件树 `TreeItem` 按可见层级懒加载，打开大型 JAR 时不再一次性创建数万个 JavaFX 节点
- 底部工具窗口只刷新当前选中的面板（大纲/继承/注释）；继承引用面板仅在切到继承标签或打开它时才构建继承索引
- 继承引用索引仅扫描类级元数据（`CLASS_LEVEL_ONLY`），跳过字段/方法收集；全量扫描读取 class 字节时不写入节点缓存，避免把大量字节码留在内存中
- 工作区索引并行任务上限为 8 个工作线程；全文本搜索快照缓存默认预算 128 MB

### 搜索系统

`SearchService` 聚合 7 个独立 `SearchProvider`，支持 200ms 防抖输入、组合框过滤、大小写/正则/全词匹配选项、排除路径模式、结果上限配置。

### MCP 服务插件

MCP 服务作为 `soka-plugin-mcp.jar` 插件提供。插件启用后，设置对话框会增加由 `SettingsExtension` 扩展点创建并注入的「MCP 服务」标签页：支持开关、监听地址/端口、Streamable HTTP（`/mcp`）与旧版 HTTP+SSE（`/sse`+`/message`）、导出开关、客户端配置 JSON 和健康检查；不启用 Token 鉴权，启用服务后即可直接连接使用（默认仅绑定 `127.0.0.1`）。插件配置独立保存于 `plugins/com.bingbaihanji.soka.plugin.mcp/config.json`（不再写入宿主 `config/config.json`）。工具覆盖工作区、包/资源列表、类信息/方法级源码/字节码/资源、APK 信息、继承、用法、搜索、重命名映射读取，以及 GUI 类标签页、异步引擎对比、反混淆建议和导出；MCP 打开/切换工作区通过 `WorkspaceSessionRegistry` 同步到 GUI 标签页。插件 JAR 未安装时对应设置页不会出现；Jetty / MCP SDK 依赖只存在于 `soka-plugin-mcp.jar` 内，不会进入 `soka.jar`。

插件定义 29 个工具。用于代码导航和调用分析的入口：

| 工具 | 用法 |
|---|---|
| `resolve_symbol` | 使用与 `get_class_source` 一致的引擎和重命名设置；行号从 1 开始，UTF-16 列从 0 开始 |
| `find_usages` | 查询类、方法或字段，例如 `com/example/Target#call(I)V`、`com/example/Target#value:I` |
| `find_implementations` | 从工作区索引查询子类型或方法实现 |
| `get_method_calls` | 查看指定方法的出站调用和动态调用句柄 |

`get_class_source` 与 `get_class_bytecode` 的文本分页优先返回完整行。收到 `hasMore: true` 时用 `nextStartLine` 和 `nextStartColumn` 续读；超长单行按 UTF-16 列分页。方法源码切片的行号为文件绝对行号，第一行的列相对于切片起点。

方法级源码查询建议指定完整签名。同名重载无法唯一确定时返回歧义，不按参数个数猜测。`get_class_source` 返回 `requestedEngine`、实际 `engine` 和 `fallback`。

### 源码导航

- 主编辑器与独立代码窗口的 **Ctrl+Click / Ctrl+B** 和右键转到声明共用位置解析。支持类、字段、构造器、重载方法、局部变量和参数。在成员或类声明处触发可查找用法；**Ctrl+Alt+B** 查看实现。多个候选交由用户选择。
- 后台使用 JDK 25 编译器分析当前显示的源码，禁用注解处理，按需从工作区索引提供类签名。跨类跳转等待目标源码就绪后再按所属类、名称和 JVM 描述符定位。没有显式无参构造器时可定位到类声明。
- 内部类与匿名类按 class 的归属信息在外层源码中定位，不能只按 `$` 拆分。**Alt+← / Alt+→** 在当前窗口的工作区历史中恢复行列，跳转到新目标后清空前进记录。
- 用法结果显示 `LineNumberTable` 原始调试行。双击时按所在方法、目标 JVM 签名和求值顺序匹配显示源码；折叠、混淆或缺失依赖导致无法匹配时，退到所在声明或提示定位失败，不直接使用调试行跳转。
- MCP `find_usages` 保留兼容字段 `lineNumber`，`bytecodeLine` 为原始调试行（缺失时为 0）。可选 `mapSource: true`、`engine`，每页最多 5 项。`mapping` 为 `reference`、`declaration` 或 `unavailable`，有效位置为 `mappedSourcePath` 对应源码的 `sourceLine`（从 1 起）和 `sourceColumn`（UTF-16，从 0 起）。

### UML 类图

从 class 声明的内部名开始，向上展开父类和接口，向下展示直接子类型；最多 100 个节点、20 层，成员关系只展开目标类和相邻层。实线空心三角表示继承（含接口继承），虚线空心三角表示实现。字段形成有向关联，数组与已知集合元素标 `*`；方法签名、普通泛型实参和类注解形成依赖。相同方向已有结构关系时不重复显示依赖。图形与 PlantUML 导出共享关系集合，不从字段擅自推断组合或聚合。

## 配置与数据

fat JAR 运行时应用根目录为 `soka.jar` 所在目录（即 `bin/`）；开发期若 classpath 位于某模块 `target/classes/`，会回退到仓库根目录。应用根目录可通过 `-Dsoka.appDir=<dir>` 影响日志配置（`BootstrapPaths` / logback），其余路径由根目录派生：

```
<appDir>/
├── config/config.json    # 窗口/主题/引擎/导出/搜索/平台偏好（宿主配置，不再含 MCP 配置）
├── cache/
│   ├── decompile/v1/     # L3 磁盘反编译缓存
│   ├── dex/v1/           # DEX 转 class 缓存（按 DEX 哈希）
│   ├── index/v1/         # 工作区索引缓存（GZIP）
│   ├── jadx/runtime/     # JADX 插件运行期临时目录（不参与缓存清理）
│   ├── tmp/              # 统一临时目录
│   └── javafx/           # JavaFX / Prism 缓存
├── logs/                 # application.log / error.log / startup-error.log
├── soka/
│   ├── comments/         # 注释持久化
│   └── renames/          # 重命名映射
├── themes/               # 外部主题 JSON
└── plugins/
    ├── soka-plugin-*.jar # 反编译引擎 / MCP 插件
    └── com.bingbaihanji.soka.plugin.mcp/config.json   # MCP 插件独立配置
```

插件目录解析优先级：系统属性 `-Dsoka.plugins.dir=<dir>` > fat JAR 同目录 `plugins/` > 开发模式仓库根 `bin/plugins/`。

> 运行时插件从 `bin/plugins/*.jar` 加载，而不是直接读取源码。修改插件源码（例如 `XxxDecompiler.TYPE` 的 `name`/`version`）后，需要重新执行 `./mvnw package -DskipTests`（或构建对应插件模块）更新插件 JAR，重启应用后菜单、状态栏、设置页中的引擎名称才会同步变化。

## 国际化

支持简体中文和英文动态切换。语言文件优先级：

1. JAR 同级目录 `language/` 文件夹（外部文件，方便用户自定义）
2. classpath `resources/language/`（`soka-core` 内置默认）

当前中英文语言包各 639 个 key，覆盖全部 UI 文本。

## 维护约定

- JavaFX 线程只做 UI 更新，耗时操作一律放入 `BackgroundTasks`
- `soka-core` 禁止引入 JavaFX / UI 依赖；界面与控制器只能放在 `soka-ui`
- 新增插件能力通过 `soka-api` 契约 + `@Extension` 实现，插件仅以 `provided` 依赖宿主模块，第三方依赖打入插件 JAR 并声明 `packagePrefixes`
- 反编译引擎源码仅保留 `bdec`；其他引擎以 Maven 依赖 + 插件适配器形式接入
- class 字节懒加载，避免打开大型 JAR 时一次性占用大量内存
- 新增 UI 文本需同步更新 `language_zh_CN.properties` 和 `language_en.properties`
- `bin/`、`target/`、运行日志和构建副产物不应提交到仓库

## License

MIT License

Copyright (c) 2026 冰白寒祭

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
