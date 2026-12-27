# bdec P0-P1 实施计划 / Implementation Plan

> 执行状态: 本轮回归基线已建立. [x] 表示下列样本范围内已验证, [ ] 表示部分完成或尚未覆盖. 真实 APK 仅静态分析, 行为差分另用受控样本.

**Goal:** 以真实 APK/JAR 的可重复审计和受控语义差分为依据, 改善 JVM/DEX 反编译正确性, 可读性及双向定位.

**Architecture:** 独立 bdec 负责 JVM 分析和质量审计, Soka 通过已有工作区服务提取 Android 字节码和 DEX 指令. 不向引擎引入 UI 或插件依赖. 仅在本地 master 提交, 独立引擎先提交再同步 Soka, 不接管已有改动.

**Tech Stack:** JDK 25, javac, Maven, Soka, Android SDK 35, JavaFX.

---

## 执行顺序与验收门槛

### 1. P0 质量基线
- [x] 固定 diting 的 debug/release APK 和配套 javac 编译产物, 比对包名和源码清单. 只读, 不运行 APK, 不上传源码和产物.
- [x] 在 bdec `tools/QualityAudit.java` 用 `JavacTask.parse()` 区分语法与编译失败, `-proc:none` 隔离注解处理, 单类审计记录类名, 方法规模, 耗时, 诊断及错误位置. 使用原始依赖类路径, 单独记录缺包和不可访问诊断, 人工区分依赖与错误导入. 不以有输出代表成功.
- [x] Soka `tools/AndroidQuality.java` 通过 `WorkspaceClassBytecodeProvider` 复用实际 DEX 转换结果, 明确源文件范围和跳过项. 比较相同输入标识的前后报告, 单列回归, 不只看净增量.
- [x] 可执行差分仅运行受控样本和带测试桩的库方法, 通过回归测试和本地差分脚本比对 stdout, 返回值, 副作用和异常顺序. 未执行的方法不计行为通过.

### 2. P0 类型与变量
- [ ] 按报告中的错误类和位置回查源码, DEX 及 IR. 针对 `ir/LocalSsa.java`, `ir/PhiTypes.java`, `ir/CollectionTypes.java` 验证 PHI 复制, 双槽, 参数覆写, 布尔与窄整数, null/数组, 多接口及嵌套泛型的正反例.
- [ ] 先处理证据明确的语义错误. 对不可唯一推断的通配符, 重载和别名禁止无依据收窄. 无调试信息与有调试信息均须验证.

### 3. P0 异常与控制流
- [ ] 核验 `structuring/TryTranslator.java`, `FinallyRecognizer.java` 和 `ast/rewrite/TryResourceRewriter.java` 在共享清理, 嵌套返回, 抛出, 循环退出, 同步释放, 资源关闭路径中的顺序. 保留业务 catch 和显式 close.
- [ ] 检查 `structuring/LoopAnalyzer.java`, `LoopTranslator.java` 和 `SwitchTranslator.java` 处理多出口及嵌套循环的表现. 对不可约区域单列诊断, 不虚构成功.

### 4. P1 DEX 与 CFG
- [ ] 核对原始 DEX 指令偏移, move-result/exception, 宽寄存器, 处理器和合成方法的归属. `soka-ui/.../ui/graph/CfgSourceMap.java` 保持精确来源优先, 对结构和无对应语句的合成位置分开计数. 验证 Java / Smali 反向选择.
- [x] 以原 300 块和 38 块样本为回归门槛, 和 diting 分开报告. 对 D8/R8 及 Kotlin 仅报告有对应样本的覆盖.

### 5. P1 可读性
- [ ] 在 `ir/LocalSsa.java` 及 `ast/rewrite/` 中验证局部语义命名, 保留 LVT 和用户别名, 避免关键字或字段遮蔽. 对 for, foreach, lambda, switch, 短路条件, 字符串拼接和冗余 cast 做输出及副作用对照.

### 6. 交付门槛
- [x] 独立库用仅含暂存修改的隔离快照运行 `mvn -B -ntp clean test`. 比较质量报告, 列明新增和剩余错误, 修复回归后提交.
- [x] 同步提交涉及的引擎源码, 逐文件比较本次变更的 Git blob, 更新 `soka-api/.../DecompilerTypeEnum.java` 的构建标识. 执行 IDEA build 和 `./mvnw.cmd -B -ntp clean package`, 复测 APK 和 CFG, 检查 `git diff --cached --check` 后提交.
- [x] 每个分项以可复现实证标记状态. 不把单一 APK 的通过率外推到全部字节码, 不把缺依赖, 结构推断或未验收分项标记为通过.

## 本轮变更与边界

- 独立 bdec 以 `8201991` 为对照. `89da158` 修复布尔字段/参数/PHI 与窄整型冲突, 父类非虚分派, 构造及捕获顺序, 嵌套类型引用, D8 合成桥与枚举 switch 映射, 循环回边复位, 共享异常路径及同步释放. `bcf5086` 修复短路共享目标本身还包含条件时公共后续被提前消费. `62f762e` 修复跳板与循环共用局部变量返回的空数组路径.
- Soka 以 `74d6a6d` 为对照, 同步 29 个引擎生产文件, 内置版本 `1.0.0+62f762e`. 不替换插件接口. CFG 拒绝描述符/长度不符及偏移重复的精确表, 结构推断和合成位置分别显示. 短路布尔值仅在唯一 return, 精确条件行一致, 无异常区间, 同一调试行, 可达前向分支和同一寄存器 0/1 汇合时补定位, 不冒充精确来源.
- 引擎测试 `DexLayoutTest` 新增 10 项. 其中共享嵌套赋值的受控回归在修复前结果为 0 而非 10, 现覆盖 12 组边界输入; 数组回归覆盖负数、零、单元素和多元素. 对照 diting 的 `LogSpacedValues.createWithLimit` 和 release `ColorMap.generatePalette` 不再错误补 `return null`. `CfgSourceMapTest` 新增 5 项, 包括错误寄存器、跨行、回边和调用的反例.

### 可重复审计 (PowerShell, 在 Soka 根目录)

1. 使用 JDK 25. 本次 diting 工作树基于 `165033d` 且有本地改动, 55 份 Java 源文件仅供对照, 不假定与两个 APK 完全同版. debug APK SHA-256 为 `f5cc7ef6824f0d018e09a54e15a2c38d4d23e6a700017f8649a4389e2c4ffdb4`, release 为 `c86ddb973efd1452b58b2220f4743aa6f1fa7bd4849982a50a190860667c6dc8`. 不将样本、依赖清单和生成物提交到仓库.
2. 按变体准备 `$cp` 文本文件, UTF-8 每行一个已存在的 class 目录或 JAR 绝对路径. 顺序为该变体原始 javac 输出、Android 35 的 android.jar、R.jar 及依赖. `$apk` 指向本地 APK, `$baseline` 指向隔离编译的旧 bdec classes 目录. 固定同一份转换结果和依赖再切换引擎, 不在前后各自转换 APK. 首轮旧提取脚本漏掉了带连字符的类, 此处不使用该轮分母.

```powershell
.\mvnw.cmd -B -ntp clean package
$work = Join-Path $PWD ('target/audit-' + [guid]::NewGuid())
New-Item -ItemType Directory -Path $work | Out-Null
$prefix = 'bingbaihanji/spectrum/'
javac -cp bin/soka.jar -d $work tools/AndroidQuality.java ../bdec/bdec/tools/QualityAudit.java
java -Xmx900m -cp "$work;bin/soka.jar" AndroidQuality $apk $prefix "$work/input"
if ($LASTEXITCODE) { throw 'Incomplete APK input' }
$classes = "$work/input/classes" # 审计 JVM 时改为原始 javac 输出目录或 JAR
java -Xmx620m -cp "$work;$baseline;bin/soka.jar" QualityAudit $classes $prefix "$work/before" $cp
if ($LASTEXITCODE) { throw 'Baseline failed' }
java -Xmx620m -cp "$work;bin/soka.jar" QualityAudit $classes $prefix "$work/after" $cp
if ($LASTEXITCODE) { throw 'Candidate failed' }
python tools/compare_quality.py "$work/before" "$work/after" --check-p0
```

`compare_quality.py` 核对报告中的顶层类名和 SHA-256, 不覆盖被排除的内部类及依赖; 0 表示没有从 ok 退化的类, 1 表示有回归, 2 表示输入不可比. 反向比较 debug 报告检出 27 个回归, 混用 debug/release 报告则拒绝比较. 单类复编使用 `-proc:none -implicit:none`, 不代表整包联合编译或语义等价. 另查 `src/**/*.log` 的 `source-cleanup[compile-safety-net]`, 尤其是 `missing-return` 与 `undeclared-variable`.

### 2026-12-27 验收结果

| diting 输入 | 包内 class | 跳过 | 独立审计 | 旧版通过 | 新版通过 | ok 转失败 |
|---|---:|---:|---:|---:|---:|---:|
| debug APK | 134 | 74 | 60 | 26 | 53 | 0 |
| release APK | 135 | 75 | 60 | 29 | 53 | 0 |
| debug javac | 114 | 62 | 52 | 42 | 52 | 0 |
| release javac | 114 | 62 | 52 | 42 | 52 | 0 |

- APK 分别在工作区 6968 / 6965 个类中提取 `bingbaihanji/spectrum/`, 包内提取失败均为 0. 含 `$` 的名字不单独审计, 内部类可随外层输出. 两份 APK 各有 4 个引擎栈溢出、19 个语法失败以及 11 / 8 个编译失败, 新版均仅余 7 个语法失败: 无方法和字段的 D8 `-IA` 空占位类, 名称不是合法 Java 标识符. 不从分母中扣除, 不以改名充作复编通过.
- 独立库索引隔离快照 `mvn clean test`: 372 通过. Soka IDEA build 成功, Maven `clean package` 417 + 47 + 1 + 19 = 484 通过. 引擎 29 个修改文件与 `62f762e` blob 一致. 两库原先已有差异的 `InnerClassDecompiler`, `MethodPipeline`, `StatementEmitter` 未纳入提交.
- 本地受控差分: 有/无调试信息的异常及泛型/PHI 样本 12825 × 2 + 2109 × 2, Android 桩环境 1066, 分支与循环样本 44580, 合计 75514 组一致. 本地探针和实际 APK 不随提交分发, 仓库内可直接运行 `DexLayoutTest`、`CfgSourceMapTest` 和上述审计工具. 不执行 diting 应用.
- 使用最终 `bin/soka.jar` 的 JavaFX 本地交互回归通过 16 + 18 + 10 = 44 个场景, 覆盖 CFG 点击、Java 反查、Smali 指令定位与视图切换.
- 原 CFG 样本: 103 个方法共 300 块 = 283 精确 + 17 合成; 无调试信息样本: 18 个方法共 38 块 = 36 精确 + 2 合成, 无遗漏. 指令/行关联从 675 到 672, 三个条件偏移不再重复关联 `while` 和 `if`, 已定位偏移集合未减少.
- diting debug 只抽取 `AxisLock`, `PreferenceValueReader`, `Decimator`, `SpectrumTrace`, `PeakQueue`, `Fft`. 61 个方法 304 块 = 278 精确 + 9 结构 + 14 合成 + 3 未定位. 58 个方法所有块都有 Java 定位. 短路规则使缺失数从 10 降至 3, 未提升精确计数. 对所有已定位块检查 Java 反查包含原块, Smali 指令逐项反查原块.

### 首轮待办与验收条件 (下方记录复验结果)

1. **P0 异常和循环后续**: release `AudioUtility.getPreferredSampleRate` 的 null/异常路径仍可能绕过采样率回退循环并返回 0, `SpectrumActivity.describeAudioFailure` 的遍历耗尽路径仍有 `return null`. 建立独立的异常、空输入、匹配和未匹配差分用例, 校验调用轨迹和返回值, 不直接删掉补全语句.
2. **P0 SSA 与 PHI**: release `AudioUtility.getSupportedAudioSources`、`getSupportedEncodings` 仍有未声明变量补全, 后者还有默认返回. debug `WaterfallModel.accepts` 及两变体 `SpectrumTrace.accepts` 仍触发默认返回, 需对照边界行为, 不能仅凭诊断认定行为必错. 补全宽槽、跨异常边的活跃变量及多接口泛型的正反例矩阵.
3. **P1 定位与可读性**: `Decimator.pushSamples` 的 move-exception 跳板和 `Fft.getBinBandwidths`、`getBinFrequencies` 各一个 move 块, 目前保留 Smali 回退, 不猜测 Java 行. 后续补原始指令来源、R8/Kotlin 样本, 以及别名/命名、foreach、lambda 和复杂表达式的可读性验证. 本次未验收任意 APK、整包复编或全量方法语义.

### 2026-12-27 P0 复验 (bdec `62f762e` → `8c68483`, Soka 对照 `13f29cb`)

- [x] `7bb269f`: SSA 优化后替换指令而不丢失局部 PHI. 区分守卫默认值、成功赋值和真正的公共后续. 只在局部赋值和边界条件成立时重放互斥分支上的复制. 循环头写入必须在最后一次检查前执行, 内部守卫与头部共用出口时不能提前消费返回.
- [x] APK 静态核对: `AudioUtility.getPreferredSampleRate` 的 null/异常路径进入候选循环, 命中后退出而不被 44100 覆盖; `SpectrumActivity.describeAudioFailure` 耗尽和越界都走公共消息返回. `getSupportedAudioSources` 保留版本守卫与两个回边值, `getSupportedEncodings` 保留循环头赋值和条件合流. `SpectrumTrace.accepts` 和 `WaterfallModel.accepts` 不再补返回. 另核对 `LogSpacedValues.createFractionalPositions` 两个出口均返回已写数组, `Viewport.computePinchedRange` 和 `SpectrumView.onDraw` 不再把公共副作用限定在一条分支中.
- [x] `8c68483`: 单独核对 javac 的直接短路目标、三元表达式栈 PHI 写入、同步释放后的布尔返回. `PeakQueue.add` 未满时仍插入; `LogSpacedValues.createWithLimit` 的公共构造返回不再局限于一种刻度; `SpectrumTrace.accepts` 在同步区内短路求值.
- [x] 独立库暂存快照 `mvn clean test` 381 项通过. 新增 `DexLayoutTest` 6 项及 `ConditionalAssignmentRoundTripTest` 3 项, 包括异常/空值探测顺序、零次循环、同槽复用、跨异常边 long 快照、多接口集合和通配符重载. Soka 同步 7 个引擎文件, `MethodPipeline` 仅同步本次指令替换, 保留已有差异. IDEA 构建成功, Maven `clean package` 484 项通过. 未修改插件接口.

| 同一批字节码 | 单类复编 (前后相同) | 新增复编失败 | 补返回和补声明 (前 → 后) |
|---|---:|---:|---:|
| debug APK | 53/60 | 0 | 2 → 0 |
| release APK | 53/60 | 0 | 7 → 0 |
| debug javac | 52/52 | 0 | 3 → 0 |
| release javac | 52/52 | 0 | 3 → 0 |

- `--check-p0` 另按类、方法名、类别比较两份 `src/**/*.log` 中的 `missing-return` 和 `undeclared-variable`. 新增时退出 1, 缺日志退出 2, 不加参数仍仅核对复编. 同名重载因缺少描述符只能合计. `python -B -m unittest discover -s tools` 3 项通过, 反向比较分别检出 2、7、3、3 条. 这不是所有诊断清零: 每组仍有 28 条 `constructor-super-order` 需另外核对, APK 各有 7 个 `-IA` 名称语法失败.
- 四组最终 JAR 生成的 Java 文件与独立库隔离快照逐字节一致. 受控行为差分 75514 组一致, JavaFX 44 个场景通过. CFG 原 300/38 块样本无新增遗漏, 672 个指令/行关联通过反查. diting 抽样 304 块仍为 278 精确 + 9 结构 + 14 合成 + 3 未定位. 不运行 diting, 不把单类复编或兜底诊断计数当成实际 APK 的行为等价证明.
- 后续: 优先核对构造器父类调用、捕获字段与参数求值顺序, 扩充复杂嵌套泛型、异常区间和不可约控制流反例. P1 三个无可靠 Java 来源的块仍保留 Smali 回退.

### 2026-12-27 构造器与异常图 P0 复验 (bdec `8c68483` → `910fb2c`, Soka 对照 `4ac2e7d`)

- [x] 对四组旧输出逐项跟踪委托调用前的 AST. 每组 27 处来自 `this$` / `val$` 捕获写入, 1 处为 `SpectrumView` 两个数组被错误提升到组首. 不是 112 个不同的构造器缺陷. 去除无条件重排, 保留 Java 25 前置语句. 多引用数组按 NEW_ARRAY 原位置声明, 有来源证据的连续初始化按从右到左折回实参. 对照 diting `SpectrumView.java:154` 的两组数组顺序, `SpectrumActivity.java:406` 的 `super(context)`.
- [x] 成员类按二进制名和外围形参匹配, 保留 `Outer.this` 和 `other.new Inner(...)`, 去掉同类委托中的合成外围实参. 匿名类按构造器赋值槽分离捕获和父类参数, DEX 缺失合成标记时检查 final 字段和委托前的同型赋值. 恢复迭代器实例初始化块: `LogSpacedValues.java:171,212,214` 的 `start`, `start + offsets[0]` 以前即使丢失也能编译.
- [x] 新建集合多前驱合流仅在具体返回签名支持时接受嵌套类型. 同类普通方法中, 当 Object 实参可能被推断成另一重载参数时保留转换, 排除桥接方法. 不承诺任意泛型继承, 跨类重载, 混淆后捕获或所有复杂构造器均可恢复.
- [x] 原 CFG 上按入口和可达异常处理器分别做常规边 T1/T2 检查. 忽略死区, 不因单条异常边跳过检测. 多入口不可归约图仍是标签伪代码, 不重建异常边. Soka 适配器将其归为 `PARTIAL`, 避免当作完整源码缓存或提供精确 Java 定位. ASM 双入口带异常边反例先失败再通过. 普通 SSA 回退不标为缺失.
- [x] 独立库暂存快照 381 项通过, 扩充四个已有测试文件. Soka 同步 15 个引擎文件, IDEA 构建和 `clean package` 484 项通过, Python 3 项通过. `--check-p0` 增加构造器重排诊断, 此计数只能发现规则重新触发, 不能代替行为验证.

| 同批输入 | 单类复编 | 新增失败 | 三类 P0 诊断 (前 → 后) |
|---|---:|---:|---:|
| debug / release APK 转换 class (各) | 53/60 | 0 | 28 → 0 |
| debug / release javac (各) | 52/52 | 0 | 28 → 0 |

- 224 份独立库与最终 JAR 的 Java 输出逐字节一致. APK 各余 7 个 D8 `-IA` 占位符, 不改名或扣除. 未运行 diting, 不代表 APK 整包等价. 嵌套 finally、资源关闭与 suppressed、泛型/PHI、Android 桩、分支与循环的本地受控差分 75514 组一致. 另以有/无调试信息验证桥接、嵌套异常、显式外围实例及带副作用的实参.
- 原 CFG 样本 300 / 38 块无遗漏, 指令/行关联从 672 增至 674, 逐项反查. `DocumentsContractApi19.exists` 的数组初始化已折入 query, 旧探针查找 tmp0 的两处断言按新源码复核: 该行反查覆盖 3 个块而不是 2 个. 最终 JAR JavaFX 16 + 18 + 10 = 44 项通过. diting 抽样 304 块仍为 278 精确 + 9 结构 + 14 合成 + 3 未定位, 继续保留 Smali 回退.

### 架构审查与下一阶段优先级

1. **保留流水线, 优先建立验证边界.** `BdecEngine` 每次反编译创建 `MethodPipeline`, 字节码解析 → CFG/IR → 语义与 SSA → 结构化 → AST 改写 → 发射的分工可用, 不建议重写. 先给改写加入方法描述符、定义支配使用、异常范围、可抛异常的表达式顺序、指令来源不丢失检查. 不满足前置条件就保留展开语句. `SourceCleanup` 2355 行, 逐步把补默认值与语义改写分离, 诊断按方法和规则输出结构化数据.
2. **收窄共享可变状态.** `BlockReducer` 1889 行, `IfTranslator` 1778 行, `ReducerOps` 38 个方法, 含 pendingPostInc 等跨翻译器状态. 以方法为单位拆分表达式、作用域和控制流上下文. `IrBuilder` 2206 行, 考虑拆出描述符绑定和调用约束; `ir.ForLoopRecognizer` 直接依赖 AST, 宜移到结构化层. `GenericMethodResolver` 对 `ExprCleanup` 的 import 仅为文档链接, 不应计为运行时调用环. 静态签名缓存含未命中项, 后续加容量与命中率监测, 先压测再选策略.
3. **统一源码与位置快照.** `BdecDecompiler.decompileType` 与 `sourceMap` 都走 `run`, 位置请求可重复反编译. 建议同一类、依赖代次、引擎版本与选项共享有界的源码/诊断/位置结果, 禁止复用不完整结果. 不缓存工作区对象或插件类加载器. 先量化重复执行次数及驻留内存, 再做改动.
4. **插件优先扩展操作和结果, 不增加内置引擎.** 已有 `soka.decompiler`, `soka.apk.manifest` (含资源 XML), `soka.ui.settings`. `McpServerManager.toolSpecifications` 目前集中拼装工具. 建议增加可选只读分析 SPI, 返回带符号、描述符和位置的不可变结果, 由 UI 与 MCP 各自适配, 按插件生命周期取消任务和注销. 首选 R8 堆栈还原 (现有 `RenameMappingCodec` 会剥离行号), APK 资源反查、跨版本 ABI/方法差异、反编译质量面板. 这些均为建议, 本轮不更改 SPI.
