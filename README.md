# Soka

**Soka**（そうか，意为“原来如此”）是基于 JDK 25 和 JavaFX 的桌面反编译工具。可打开 JAR、ZIP、APK、DEX、目录和单个 `.class`，在 Java 源码、JVM 字节码或 Smali 之间查看和定位代码。

**bdec 是唯一内置引擎，也是首次启动的默认引擎。** 打开 APK 或 DEX 后，bdec 优先直接从 DEX 还原整类 Java 源码。只有候选通过独立指令校验和内存复编才采用；未通过时，普通请求回退到 dex2jar 转换后的 JVM 字节码。打开 APK 不会自动切换到 JADX。

[快速开始](#快速开始) · [APK 反编译流程](#apk-反编译流程) · [Android 资源浏览器](#android-资源浏览器) · [源码导航](#源码导航) · [MCP 服务插件](#mcp-服务插件) · [项目结构](#项目结构) · [配置与数据](#配置与数据)

## 快速开始

安装 **JDK 25**，在仓库根目录使用 Maven Wrapper 构建。JavaFX 25.0.1 由 Maven 引入，无需单独安装 JavaFX SDK。以下为 Windows PowerShell 命令；Linux / macOS 将 `.\mvnw.cmd` 换成 `./mvnw`。

```powershell
# 打包宿主及插件
.\mvnw.cmd clean package -DskipTests

# 启动，或在启动时打开指定文件（二选一）
java -jar bin/soka.jar
java -jar bin/soka.jar --open "D:\samples\app.apk"
```

根目录的 [父 POM](pom.xml) 聚合宿主和插件。完整打包后目录如下：

```text
bin/
├── soka.jar                    # 可独立运行，内置 bdec
└── plugins/                    # 以下均为可选插件
    ├── soka-plugin-vineflower.jar
    ├── soka-plugin-cfr.jar
    ├── soka-plugin-procyon.jar
    ├── soka-plugin-jd.jar
    ├── soka-plugin-jadx.jar    # 另提供二进制清单与资源 XML 解码
    ├── soka-plugin-android-resources.jar  # 资源表、交叉引用与导出
    └── soka-plugin-mcp.jar     # MCP 服务与设置页
```

只使用 bdec 时可单独部署 `soka.jar`。需要插件时，将对应 JAR 放入插件目录并重启。**安装插件和选择反编译引擎是两件事**：例如，安装 JADX 后可用它解码清单，同时继续用 bdec 查看源码。

## 常用操作

| 目标 | 操作 |
|---|---|
| 切换引擎 | 在「引擎」菜单选择已加载的引擎；设置页可调整默认引擎和各引擎选项 |
| 阅读代码 | 使用包树、结构大纲、类信息、折叠和语法高亮；可将代码标签拖到独立窗口，或拖回主窗口 |
| 定位符号 | `Ctrl+点击` / `Ctrl+B` 转到声明，`Ctrl+Alt+B` 查看实现，`Alt+←` / `Alt+→` 在当前窗口后退或前进 |
| 搜索与分析 | 按类名、成员、方法签名、源码、注释、资源或字节码搜索，也可查找用法、查看继承关系和 UML 类图 |
| 核对实现 | JVM 类查看 JVM 指令，Android 类查看 Smali；在方法内右键选择「查看控制流图 (CFG)」 |
| 导出源码 | 选择引擎、目录或 ZIP 以及覆盖、跳过或重命名策略。未单独配置导出引擎时，导出对话框跟随当前引擎 |

## APK 反编译流程

### 打开工作区

1. [ApkWorkspaceLoader](soka-core/src/main/java/com/bingbaihanji/soka/service/android/ApkWorkspaceLoader.java) 枚举 APK 根目录中的 `classes.dex`、`classes2.dex` 等文件，按编号排序。独立 `.dex` 使用 [DexWorkspaceLoader](soka-core/src/main/java/com/bingbaihanji/soka/service/android/DexWorkspaceLoader.java)，不需要 APK 清单。
2. [DexClassProvider](soka-core/src/main/java/com/bingbaihanji/soka/service/android/DexClassProvider.java) 读取各份 DEX 的类和成员声明，记录类所在的 DEX。同名类保留先遇到的定义，并记录重复项。树中的 `com/example/Foo.class` 是工作区路径，不代表 APK 中已有该 class 文件。
3. Soka 建立类树、资源树和 APK 摘要。安装资源插件后，打开 APK 时解析一次 `resources.arsc`，用同一份表解码清单；引用索引等到首次查找用法时才建立。此时**不批量生成 Java 源码，也不把整个 APK 转成 class**。可单独浏览 `res/`、`assets/`、`lib/`、`META-INF/` 和原始 DEX 条目。

若包树中缺少预期的类，先检查 APK 信息页中的 DEX 列表和警告。当前加载器最多收集 64 份 DEX，单份大小上限为 256 MiB；超出单份上限或解析失败的 DEX 会被跳过。

### 查看整类源码

浏览、刷新、独立窗口、源码全文搜索、工作区导出及 MCP 源码工具按各自选择的引擎处理。以下为普通请求未命中源码缓存时的流程，严格对比不执行回退。

```mermaid
flowchart TD
    IDX[工作区 DEX 索引] --> SEL{所选引擎}
    SEL -->|默认 bdec| NATIVE[原生 DEX 整类候选]
    NATIVE --> CHECK{独立解码与内存复编通过?}
    CHECK -->|是| JAVA[Java 源码]
    CHECK -->|否| JVM[dex2jar 转换目标类所在的 DEX]
    SEL -->|仅支持 class 的插件| JVM
    JVM --> CLS[bdec JVM 前端或所选 class 插件]
    CLS --> JAVA
    SEL -->|JADX 插件| DIRECT[插件直接读取 DEX]
    DIRECT --> JAVA
    DIRECT -->|允许回退时| JVM
    IDX --> RAW[Smali 与 Android CFG]
```

| 所选引擎 | 整类反编译的输入 | 说明 |
|---|---|---|
| **bdec（默认）** | 优先原始 DEX | [BdecDecompiler](soka-core/src/main/java/com/bingbaihanji/soka/decompiler/BdecDecompiler.java) 实现 `DexDecompiler`。无法验证时整类转入 `BdecEngine` 的 JVM 路径，不拼接两种源码 |
| Vineflower、CFR、Procyon、JD-Core | JVM class | 继续共用 dex2jar 转换产物，无需插件自行解析 DEX |
| **JADX 插件** | 优先原始 DEX | [JadxDecompiler](plugin-soka/plugin-jadx/src/main/java/com/bingbaihanji/soka/plugins/jadx/JadxDecompiler.java) 按需读取目标类族和同一 DEX 内的有限依赖，不等同于完整的跨 DEX 分析 |

**读取 DEX 不等于转换 DEX。** bdec 的原生整类评估需要完整的 DEX 集合，首次使用时会读取工作区中的所有 DEX，按请求生成目标类源码。原生成功时不需要把 DEX 转换为 JVM class；为检查候选而在内存中生成的复编产物不会用作反编译输入。只有走 class 路径或使用依赖 JVM 字节码的分析功能时，[DexConversionService](soka-core/src/main/java/com/bingbaihanji/soka/service/android/DexConversionService.java) 才按需转换相应的整份 DEX，后续类可复用转换产物。

主窗口打开或刷新 Android 类成功后，状态栏显示实际引擎及 `DEX` 或 `JVM`。例如 `bdec · JVM` 表示仍使用 bdec，但输入来自转换后的 class。JAR 和普通 class 的处理方式不变。

### 缓存、失败与回退

- [ClassSourceService](soka-core/src/main/java/com/bingbaihanji/soka/service/decompile/ClassSourceService.java) 根据 Android 工作区和引擎是否支持 `DexDecompiler` 选择输入。普通浏览取得 class 字节或 DEX 标识后，再查对应的源码缓存。**转换缓存和源码缓存相互独立**。原生 bdec 的源码缓存还区分工作区全部 DEX 摘要、索引完整性及所选 SDK 和外部库的文件标识。回退结果不写入原生源码缓存。
- [DecompilerRunner](soka-core/src/main/java/com/bingbaihanji/soka/service/decompile/DecompilerRunner.java) 在普通请求中允许回退。原始 DEX 反编译失败时，若不是取消、中断或暂时性失败且能取得 class，可先用同一引擎处理 class，再尝试其他可用引擎。普通 class 引擎失败时尝试的是其他引擎的 **class 入口**，不会因此自动改走原生 DEX。
- DEX 只转换成功一部分时，产物仅在当前工作区临时复用。出现方法转换错误的类不作为完整 class 提供。打开 Android 类时若读取 class 抛出转换异常，编辑器保留错误说明并切到 Smali；也可手动改用 JADX 直接读取 DEX。
- MCP `start_engine_comparison` 使用严格模式，绕过源码缓存，不换引擎或输入。普通 `get_class_source` 和 `resolve_symbol` 返回 `requestedEngine`、实际 `engine`、`inputFormat`（`class` 或 `dex`）和 `fallback`。即使引擎名相同，输入也可能从 DEX 降级为 class。

### Smali、控制流图与源码定位

在 Java 源码或 Smali 的方法内右键选择 **查看控制流图 (CFG)**。[EngineController.showDexCfg](soka-ui/src/main/java/com/bingbaihanji/soka/controller/EngineController.java) 从原始 DEX 的跳转指令、switch 表和异常表构图。Smali 和构图本身不依赖 dex2jar 转换成功。源码中不能唯一确定重载时，可从 Smali 中的完整签名打开。

- **正向定位**：点击基本块，可在 Java / Smali 之间选择跳转目标。没有可靠 Java 行时使用 Smali。图中数字是方法内从 0 开始的指令序号，不是字节偏移。
- **反向定位**：保持 CFG 打开，单击来源编辑器中的 Java 语句或 Smali 指令可高亮对应基本块。同一行可以对应多个块；刷新源码后需重新打开 CFG。
- **精确映射**：JADX 可直接提供 DEX 位置。bdec 原生整类行表使用所属类、完整方法签名和代码单元偏移定位，排除结构推断位置。JVM 回退时，bdec 按需重放目标方法的 DEX 转换，核对实际 JVM 指令、操作数、跳转目标、异常表及局部变量来源，再将指令关联到当前 Java 源码。只有通过校验的位置才标为精确，不直接把调试行当作反编译行。
- **结构推断**：纯 `nop` / `goto` 块可沿唯一正常后继定位，空构造器或隐式返回可定位到声明或方法结束行。界面分别统计精确与推断的块，不能证明的对应关系不标为精确。

<details>
<summary>表达式、同步块与异常处理的定位规则</summary>

表达式级定位保留合并构造调用、循环头、折叠条件及 `catch` / `finally` 入口的来源。对内联参数，结合优化前的 DEX 定义和 JVM 栈来源核对。遇到重复调用签名、来源不唯一或超出分析预算时，不补猜测位置。

对已验证的同步块，`monitor-enter`、正常释放、异常释放和隐式重抛可定位到同一条 `synchronized` 语句。多个 DEX 异常入口被转换器合并时，只有异常类型、汇合指令和异常对象寄存器一致，且能唯一匹配 JVM 处理器与源码行，才共享 `catch` 或 `finally` 的位置。

</details>

### bdec 原生 DEX 前端

[BdecDexClasses](soka-core/src/main/java/com/bingbaihanji/soka/decompiler/BdecDexClasses.java) 在引擎与编辑器之间执行以下检查：

1. **输入完整**：DEX 集合不能有重复定义或因解析错误、数量限额而缺失。整类评估的 DEX 解压总预算为 64 MiB，超限直接放弃原生整类路径。独立请求含 `$` 的内部类时也走 JVM 路径；外层类的原生候选可以包含成员类。
2. **候选完整**：调用 [DexFrontend.assessClass](soka-core/src/main/java/com/bingbaihanji/bdec/dex/DexFrontend.java)，只继续处理 `CANDIDATE`，不发布局部成功的方法。用独立的 DEX 解码器对照目标类的方法集、每条指令的地址和行号范围，对带保护区的方法额外核对异常表。
3. **复编与声明一致**：[DexCandidateCompiler](soka-core/src/main/java/com/bingbaihanji/soka/decompiler/DexCandidateCompiler.java) 使用 `javac --release 17 -proc:none` 在内存中编译候选，不提供原始目标类或其内部类作为依赖。按需从原始 DEX 补充依赖类、方法和字段的泛型签名及受检异常，再对照顶层类型、父类、接口与非合成字段和方法的擦除签名。验证失败、缺少编译器或依赖不足时不采用候选。复编通过不能证明运行行为完全等价。

**CFG 方法片段与主编辑器的整类 Java 源码独立。** 当前类使用 bdec 时，打开 Android CFG 会调用 `BdecDecompiler.previewWorkspace`。单份 DEX 使用 `DexFrontend.decompileWorkspace`，MultiDex 使用 `decompileIndexed` 按类型加载依赖，额外解压预算为 64 MiB。只有通过校验才显示「bdec 原生 DEX · Java 方法片段」。片段行号只在片段内有效；无法验证、类定义重复或依赖超出预算时，仍可查看 CFG 和 Smali。

原生整类评估与方法预览共用本机 `android.jar` 和外部库配置，用于核对类型、成员与受检异常。这些配置不是打开 APK 的前提：

- SDK 依次查找 `-Dbdec.android.sdk`、`ANDROID_HOME`、`ANDROID_SDK_ROOT` 和常规安装目录。优先匹配清单的 `compileSdk`，缺失时用 `targetSdk`；两者都缺失才选择最新稳定平台。无匹配平台时仍可使用已有的 DEX 分析。
- `-Dbdec.dex.libraries` 接受本机 JAR / AAR 的绝对路径，Windows 用 `;` 分隔，其他平台用 `:`。原生引擎只索引 AAR 根目录的 `classes.jar`。宿主复编使用工作区声明、SDK 和外部 JAR；若必须依赖 AAR 中的类才能复编，请另行提供对应 JAR。

```powershell
java "-Dbdec.android.sdk=D:\Android\Sdk" "-Dbdec.dex.libraries=D:\libs\api.jar;D:\libs\ui.aar" -jar bin/soka.jar
```

**历史独立验证与宿主验收的区别**：以下数据来自引擎单独验证，未统计本节新增的宿主校验和整类回退。

2026-12-29 使用 diting 的 Debug 和 Release APK 单独验收 `DexFrontend.assessClass`。按应用源码目录中的 52 个顶级声明逐一对照，两版各 **52/52** 个候选通过整批复编。验证时从类路径移除了候选类及其内部类的原始字节码，并用 JVM 桩对照关键路径的返回值、调用顺序和异常。结果不含第三方库，不单独计内部类和合成类。**这个比例仅适用于该样本的原生整类候选**，不能作为 Soka 默认链路或其他 APK 的复编率，也不能证明 Android 真机上的行为等价。

### 清单、资源与类信息

- 清单与资源 XML 优先使用 Android 资源插件解码。未安装或解码失败时，尝试可选 JADX 插件的 `ApkManifestDecoder`；仍无法解码时保留原始二进制视图。这不改变 Java 源码的引擎选择。
- APK 信息页可打开 Application、主 Activity 和组件。解码后的清单、布局和导航图中，可用 `Ctrl+点击` 或 `Ctrl+B` 跳转到组件、Fragment 和自定义 View；`activity-alias` 跳到 `targetActivity`。
- 源码导航可直接使用 DEX 的类、方法、字段签名解析声明。供 javac 分析的声明头不是可导出的 class。ASM 指令分析、桥接委托和 class Hex 等仍需要 JVM 字节码。

## Android 资源浏览器

将 `soka-plugin-android-resources.jar` 放入插件目录后重启，打开 APK。点击 APK 信息页的「Android 资源浏览器」或双击树中的 `resources.arsc`。该插件不依赖 JADX，也不要求先将 DEX 转成 class。独立 `.dex` 没有 APK 资源表。

- **查找与预览**：按 `Ctrl+F` 搜索名称、ID、配置或内容。可粘贴 `R.string.app_name`、`@string/app_name`、`Lcom/example/R$string;->app_name:I`、十进制或十六进制 ID。遇到重名时使用 `包名:类型/名称` 或编号。右侧按配置对照多语言字符串，预览可解码的位图和颜色，查看样式的父子关系、继承属性和来源。
- **编辑器跳转**：在 Java、Smali 或 XML 中悬停查看资源卡片，`Ctrl+单击` 打开资源；只有一个文件配置的布局直接打开 XML。`Alt+F7` 查询光标处资源的用法。双击用法可跳到资源定义、解码后的 XML 或唯一可验证的 Java 源码行；没有可靠源码映射时定位到 Smali，也可直接点击「Smali」。
- **用法可信度**：Java 和 Smali 共用原始 DEX 指令记录。资源字段、部分已核实的平台调用参数和类型化 XML 引用与单纯数值匹配分开展示。常量、数组、分支中的同值整数可能不是资源，标为「候选」。运行时拼接名称、动态 ID、缺失的外部包和依赖主题环境的属性不保证能解析；不模拟 Android 的完整设备配置匹配或复杂 Drawable 渲染。
- **导出 ZIP**：可导出选中资源、筛选结果、全部资源，或当前资源及已加载的用法。`ids.json` 列出配置与实际文件路径，`raw/` 保存原件，`decoded/` 保存 XML 文本，`strings/`、`strings.csv` 用于语言对照，`usages.json` 保存所选用法。忽略大小写会发生冲突的路径自动改名，以索引为准。导出结果不是可直接构建的 Android 工程。

## 技术栈

| 类别 | 技术 |
|------|------|
| 语言 / 运行时 | Java 25 + JavaFX 25.0.1 |
| 界面 | jfx.incubator.richtext CodeArea（位于 `soka-ui`） |
| 默认反编译引擎 | bdec 1.0.0（内置于 `soka-core`，具体构建标识见 `DecompilerTypeEnum.BDEC`） |
| 插件反编译引擎 | Vineflower 1.12.0 / CFR 0.152 / Procyon 0.6.0 / JD-Core 1.1.3 / JADX 1.5.6（Maven 依赖） |
| 插件框架 | Sunsen（内嵌于 `soka-plugin`） |
| DEX 转换 | dex2jar 2.4.28（`dex-translator`、`d2j-smali`） |
| 字节码分析 | ASM 9.9 |
| 类扫描（vendored） | ClassGraph 4.8.184（`com.bingbaihanji.classgraph`） |
| 缓存 | 自定义 L2/L3 缓存 |
| JSON | Jackson 2.22.4 |
| Android 资源插件 | ARSCLib 1.4.0（Apache-2.0，随插件分发） |
| MCP 插件 | MCP Java SDK 2.2.0 + Jetty 12.1.15 EE11（`soka-plugin-mcp`） |
| 日志 | SLF4J 2.0.17 + Logback 1.5.18 |
| 原生窗口 | JNA 5.17.0（Windows DWM 边框/圆角/标题栏，位于 `soka-ui`） |
| 测试 | JUnit Jupiter 5.12.1 |
| 构建 | Maven 多模块 + Shade Plugin 3.6.0 |

## 项目结构

| Maven 模块 | 职责与主要入口 |
|---|---|
| [soka-plugin](soka-plugin/) | 内嵌 Sunsen 插件框架。`SokaPluginPaths` 定位插件目录，`SokaPlugins` 管理加载、启停和扩展发现 |
| [soka-api](soka-api/) | [反编译契约](soka-api/src/main/java/com/bingbaihanji/soka/api/decompiler/)及上下文、参数、引擎元数据和可选 Android 能力，不依赖 JavaFX |
| [soka-core](soka-core/) | 宿主业务与内置 bdec、ClassGraph。`ApplicationServices` 装配服务；`service/` 负责工作区、Android、反编译、索引、搜索、导航、引用和导出 |
| [soka-ui](soka-ui/) | JavaFX 启动器 `SokaLauncher`、`SokaApplication`、`MainWindow`、代码编辑器、图形与设置页扩展点 `SettingsExtension`，以及 Windows 窗口适配 |
| [plugin-soka](plugin-soka/) | 聚合五个外部反编译引擎、Android 资源插件和 MCP 服务。每个子模块单独打包，第三方依赖随对应插件分发 |

宿主的主要依赖方向是 `soka-ui → soka-core → soka-api → soka-plugin`。核心业务不依赖 JavaFX 或具体插件实现。插件按需以 `provided` 引用宿主模块，宿主 API 和 JavaFX 由父类加载器提供；插件私有依赖由 Shade 打入各自的 JAR，通过 `plugin.json` 的 `packagePrefixes` 声明隔离范围。

### 引擎注册与兼容性

- [DecompilerFactory](soka-core/src/main/java/com/bingbaihanji/soka/decompiler/DecompilerFactory.java) 始终提供 bdec，启动时再发现插件的 `@Extension` / `DecompilerExtension`。菜单、设置和导出列表以实际加载的引擎为准。普通浏览中，已保存的引擎不可用时使用 bdec。
- `DecompilerTypeEnum` 是引擎名称和版本组成的元数据，不是所有引擎的固定清单。名称用于配置识别，版本用于区分缓存。新增引擎无需修改内置列表；只实现 `Decompiler` 的插件继续接收 class 字节。
- 插件可通过 `DecompilerExtension.maxClassVersion()` 声明可处理的最高 class 版本。普通浏览中，JD-Core 遇到 Java 21 及以上字节码时优先使用兼容的 Vineflower，否则使用 bdec。

### 并发与缓存

JavaFX 线程负责界面更新。文件发现、索引、搜索和缓存写入由 `BackgroundTasks` 分池执行；`DecompilerRunner` 使用独立的固定线程池，并发数为 `max(2, min(核数/2, 8))`。导出另用有序、有界的流水线。切换类时取消过期请求，防止旧结果覆盖新标签。

| 缓存 | 默认预算 | 复用范围 |
|---|---:|---|
| L2 内存源码 / L3 磁盘源码 | 50 / 500 MiB | 按工作区、输入指纹、内部名、引擎及版本、选项和缓存键版本区分，class 与原始 DEX 分开 |
| DEX 转换 | 512 MiB | 按转换器版本、工作区和 DEX 哈希区分，持久化完整的转换产物 |
| 工作区索引 | 200 MiB | 持久化压缩索引，与反编译源码分开 |
| 全文搜索快照 | 128 MiB | 复用搜索用的源码快照 |

普通源码请求依次查询 L2、L3，未命中才调用引擎。磁盘写入异步执行；超时、失败、取消、不完整的 bdec / JADX 源码及运行时回退结果不会写入请求引擎的源码缓存。刷新会绕过对应源码缓存，无需删除 DEX 转换产物。

### 索引与搜索

- 包树按可见层级创建 JavaFX 节点。打开 JAR 不会把全部 class 读入内存。Android 打开时读取的 DEX 声明与后续搜索、引用分析使用的工作区索引是两层数据。
- 工作区索引按需构建，JVM 节点扫描最多并行执行 8 个任务。继承面板按需建立类级索引；全量扫描时不将所有 class 字节留在树节点上。
- `SearchService` 聚合七种搜索方式，支持大小写、正则、全词、排除路径和结果上限。查符号可先用类名、成员或签名搜索；源码全文搜索可能触发大量反编译。

## MCP 服务插件

安装 `soka-plugin-mcp.jar` 并重启，在设置的「MCP 服务」页启用服务、复制客户端配置或执行健康检查。插件与宿主共享工作区，`open_workspace` / `select_workspace` 通过 `WorkspaceSessionRegistry` 同步 GUI 标签页。未安装插件时不会出现该设置页，Jetty 与 MCP SDK 也不打入宿主 JAR。

**服务默认关闭，导出写文件需单独允许。** 启用后默认使用 Streamable HTTP（`http://127.0.0.1:8765/mcp`）。旧版 HTTP+SSE 需另外启用，端点为 `/sse` 和 `/message`。服务不使用 Token 鉴权，建议保持本机监听，不要直接暴露给不可信网络。

当前插件注册 42 个工具。先用 `get_server_info` 确认可用引擎，再选择工作区；读取源码前可先查询声明，避免不必要的反编译。

| 场景 | 工具 |
|---|---|
| 服务与工作区 | `get_server_info`、`list_workspaces`、`open_workspace`、`select_workspace`、`get_workspace_summary`、`set_engine` |
| 浏览与资源 | `list_packages`、`list_classes`、`list_resources`、`get_resource`、`get_android_info`、`open_class_view` |
| Android 清单与组件 | `get_android_manifest`、`list_android_components` |
| Android 资源表 | `resolve_android_resource`、`search_android_resources`、`get_android_strings`、`get_android_resource`、`find_android_resource_usages`、`get_android_style` |
| 索引与局部源码 | `get_class_summary`、`list_members`、`get_code_slice`、`get_method_context`、`search_code_snippets` |
| 类与源码 | `get_class_info`、`get_class_source`、`get_class_bytecode`、`get_rename_mapping` |
| 符号与调用关系 | `search_symbols`、`resolve_symbol`、`find_usages`、`find_implementations`、`get_inheritance`、`get_method_calls` |
| 启动长任务 | `start_full_text_search`、`start_engine_comparison`、`start_deobfuscation_scan`、`start_export` |
| 查询与取消 | `get_job`、`get_job_result`、`cancel_job` |

**Android 请求参数**

- `get_class_info` 默认使用 `format: "class"`。指定 `format: "dex"` 可直接查询原始类与成员的访问标志和描述符，不包含注解或依赖分析。
- `get_class_bytecode` 指定 `format: "smali"` 可直接读取原始指令，无需转换成功。`format: "asm"` 和 `format: "smali"` 均可用 `method` 指定方法；重载时请传方法名和完整描述符。
- `get_resource` 可传 `decodeXml: true` 请求解码资源 XML。`get_android_info` 返回组件名 `name`、声明名 `declaredName` 和可用时的 `classPath`。`conversionWarnings` 只反映已触发的转换，空列表不代表全部类都能转换。

- `get_android_manifest` 可按 `section` 读取 `sdk`、`permissions`、`components`、`intent-filters` 等部分。`list_android_components` 支持按类型、名称、`enabled` 和 `exported` 筛选。清单工具依赖可用的清单信息，不强制安装资源插件。
- 六个资源表工具与界面共享同一份 APK 索引。缺少资源表时返回 `ANDROID_RESOURCES_UNAVAILABLE`。`resource` 可用编号或资源表达式。如 `resolve_android_resource` 传 `{"resource":"R.string.app_name","locales":["default","zh-CN","en-US"]}`，可查看实际命中的语言与别名链。`get_android_style` 从子到父列出定义，包括被覆盖的属性。资源查询用 `offset` 和 `limit` 分页，默认 20 项，最多 50 项。
- `find_android_resource_usages` 的 `instruction` 是方法内从 0 开始的指令序号，XML `line` 从 1 开始。`candidate: true` 只表示编号相同，不能直接当作已确认引用。

**减少模型上下文占用**

1. 先用 `get_class_summary` 和 `list_members` 读取索引，不反编译整类。可传 `kind: "method"`、`filter`、`namesOnly: true` 缩小候选范围。
2. 已知方法时用 `get_method_context`，例如 `{"class":"com.example.Player","method":"play(I)V"}`。原生 DEX 默认不附加 JVM 出站调用，避免为此触发转换。只知道关键词时用 `search_code_snippets` 在单类中搜索并合并重叠窗口。
3. 已知行号时用 `get_code_slice`，例如 `{"class":"com.example.Player","line":120,"before":3,"after":8}`。三个源码工具的 `maxChars` 默认 8000、最高 24000。切片限制返回内容，首次读取仍可能需要反编译目标类。
4. `get_method_calls` 传 `compact: true` 只返回去重后的目标签名。`find_usages` 传 `contextLines: 1` 至 `5` 自动启用源码映射；相同窗口用 `contextRef` 引用当前页 `items` 的零基下标。

**分页与定位**

`get_class_source` 与 `get_class_bytecode` 优先返回完整行。若 `hasMore: true`，使用 `nextStartLine` 和 `nextStartColumn` 续读。行号从 1 开始，UTF-16 列从 0 开始。方法切片保留文件绝对行号，首行列相对切片起点。查询重载方法时建议给出完整 JVM 签名，例如 `com/example/Target#call(I)V`；字段用 `com/example/Target#value:I`。`resolve_symbol` 应与读取源码时使用相同的引擎、选项和重命名设置。

## 源码导航

- 主编辑器与独立代码窗口的 **Ctrl+Click / Ctrl+B** 和右键转到声明共用位置解析。支持类、字段、构造器、重载方法、局部变量和参数。在成员或类声明处触发可查找用法；**Ctrl+Alt+B** 查看实现。多个候选交由用户选择。
- 后台使用 JDK 25 编译器分析当前显示的源码，禁用注解处理，按需从工作区索引提供类签名。跨类跳转等待目标源码就绪后再按所属类、名称和 JVM 描述符定位。没有显式无参构造器时可定位到类声明。
- 内部类与匿名类按 class 的归属信息在外层源码中定位，不能只按 `$` 拆分。**Alt+← / Alt+→** 在当前窗口的工作区历史中恢复行列，跳转到新目标后清空前进记录。
- 用法结果显示 `LineNumberTable` 原始调试行。双击时按所在方法、目标 JVM 签名和求值顺序匹配显示源码；折叠、混淆或缺失依赖导致无法匹配时，退到所在声明或提示定位失败，不直接使用调试行跳转。
- MCP `find_usages` 保留兼容字段 `lineNumber`，`bytecodeLine` 为原始调试行（缺失时为 0）。可选 `mapSource: true`、`engine`，每页最多 5 项。`mapping` 为 `reference`、`declaration` 或 `unavailable`，有效位置为 `mappedSourcePath` 对应源码的 `sourceLine`（从 1 起）和 `sourceColumn`（UTF-16，从 0 起）。

### UML 类图

从 class 声明的内部名开始，向上展开父类和接口，向下展示直接子类型；最多 100 个节点、20 层，成员关系只展开目标类和相邻层。实线空心三角表示继承（含接口继承），虚线空心三角表示实现。字段形成有向关联，数组与已知集合元素标 `*`；方法签名、普通泛型实参和类注解形成依赖。相同方向已有结构关系时不重复显示依赖。图形与 PlantUML 导出共享关系集合，不从字段擅自推断组合或聚合。

## 配置与数据

`-Dsoka.appDir=<dir>` 可指定宿主数据根目录。未指定时，运行 JAR 使用 `soka.jar` 所在目录，开发期从模块 `target/classes/` 启动则使用仓库根目录。两种启动方式可能读取不同的 `config/config.json`，因此默认引擎和最近文件也可能不同。以下为打包运行时的默认布局：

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
    ├── soka-plugin-*.jar # 反编译引擎 / Android 资源 / MCP 插件
    └── com.bingbaihanji.soka.plugin.mcp/config.json   # MCP 插件独立配置
```

插件目录独立解析：优先使用 `-Dsoka.plugins.dir=<dir>`，否则在打包模式下使用 JAR 同级的 `plugins/`，在开发模式下使用仓库的 `bin/plugins/`。修改 `soka.appDir` 不会自动迁移插件及其配置。

支持简体中文与英文动态切换。语言文件优先从 JAR 同级的 `language/` 读取，未找到时使用 [内置语言包](soka-core/src/main/resources/language/)。主题可使用内置暗色主题或 `themes/` 中的外部主题 JSON。

## 开发与维护

```powershell
# 运行 Maven 测试
.\mvnw.cmd test

# 构建指定插件及其依赖，以 JADX 为例
.\mvnw.cmd -pl plugin-soka/plugin-jadx -am package -DskipTests
```

- 宿主加载编译后的插件 JAR，不直接加载插件源码。更新插件后确认实际插件目录中的文件已替换，再重启应用。
- 修改 bdec 时，先在独立仓库实现和验证，再同步到 `soka-core`，同步更新 `DecompilerTypeEnum.BDEC` 的构建标识，以免复用旧版源码缓存。区分原生前端独立验证与 Soka 默认链路验收。
- 耗时工作放到后台，界面更新回到 JavaFX 线程。`soka-core` 不依赖 UI；新增插件能力优先扩展可选契约，保留既有 class 插件的输入和行为。
- 新增界面文本同步维护 `language_zh_CN.properties` 和 `language_en.properties`。不要提交 `bin/`、`target/`、缓存、运行日志或本地配置。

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
