# bdec 可维护性与原生 DEX Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans. 同模块异步, 跨模块串行.

**Goal:** 去掉 IR 对输出层的反向依赖, 拆开过重的职责, 用证据约束改写, 让源码与位置来自同一次计算, 建立无需 JVM 转码的 DEX 方法前端.

**Architecture:** 保留 BdecEngine 的 JVM 流水线和 Soka 插件 API. 独立 bdec 负责模型、验证、结构化和 DEX 寄存器语义, Soka 负责输入与生命周期. 无证据就保留原语句, 能力不足就回退, 不把结构推断标成精确位置.

**Tech Stack:** JDK 25, Maven, Soka 多模块, 现有 Android 解码器.

---

起点: bdec master 910fb2c, Soka master 51729a0. B = ../bdec/bdec/src/main/java/com/bingbaihanji/bdec, S = soka-core/src/main/java/com/bingbaihanji/soka. 不触碰独立库已有三个脏 Java 文件、配置和未跟踪文件. 不引入第二个内置引擎.

每一批 A/B 独立写集, 子代理不提交; 主代理负责公共接线、逐项核对需求及代码质量、修复、验收与提交. 失败就停在当前批, 不混入下一批. 独立仓库用 `git diff --cached --check`、`git checkout-index --all --prefix=<空目录>/`、`mvn -B -ntp -f <空目录>/pom.xml clean test` 隔离验证. 纯拆分对照 diting 四组 224 个输出, 语义修改核查差异与 `python tools/compare_quality.py <基准> <结果> --check-p0`. 不得隐去 APK 的 7 个占位类. 先提交独立 master, 按提交差异同步 B 到 soka-core, 更新 DecompilerTypeEnum 版本, IDEA 构建和 `./mvnw.cmd -B -ntp clean package`, 再提交 Soka master.

## M1 职责与依赖方向
- [x] A: B/ast/rewrite/SourceCleanup.java 拆出正常完成分析和资源残留识别, 不调换规则顺序.
- [x] B: B/ir/IrBuilder.java 拆出 JVM 栈变换与方法签名绑定, 不改变槽宽或调用约束.
- [x] 主: B/ir/ForLoopRecognizer.java 移入 ast/rewrite, BinaryOperator 和 UnaryOperator 移到公共模型, 清除 ir 对 ast、structuring 的 import, 复核所有引用. 验收输出无漂移.

## M2 验证层与类型约束
- [x] A: B/verify 对 AST 的求值、副作用、潜在异常提供独立保守判据, 接入空分支删除等真实改写.
- [x] B: 从 B/ir/PhiTypes.java、CollectionTypes.java 提取共用类型约束, 明确未知、冲突和确定证据, 不强行收窄重载.
- [x] 主: 审查 B/ast/rewrite/ArrayInlineRewriter.java 的唯一使用、定义顺序、异常边界及来源; 保留不满足条件的展开式. 核对异常/数组/泛型回归.

## M3 控制流状态隔离
- [x] A: B/structuring/BlockReducer.java 将临时表达式或作用域状态收拢到方法实例, 限制可变集合逃逸.
- [x] B: 审查 B/structuring/IfTranslator.java、LoopTranslator.java、TryTranslator.java 的进入/退出配对, 异常时也应恢复.
- [x] 主: 缩小 ReducerOps 的共享面, 检查嵌套分支、后置自增、异常与并发隔离. JVM 输出必须保持稳定.

验收记录 (独立提交 1937fec, 8fda985, 12d050e): 每批均使用隔离快照 381 项通过, diting debug/release 转换 class 各 53/60, javac 各 52/52, 三类 P0 诊断无新增. M1 共 224 份逐字节一致. M2 保留不能证明可删除的空条件, javac 的 AxisScale 多一次布尔参数读取, PeakQueue 暴露旧版第二个 break 丢失. M3 核对原始源码和实际跳板, 修复 PeakQueue 的共享退出及 WaterfallModel 的公共尾更新, 新增有/无调试信息的受控差分. IDEA 构建及 Soka clean package 484 项、Python 3 项通过. 初次验收存在 Windows 提交内存不足, 释放子代理后串行复跑通过. 公共运算符包改变, 直接使用独立引擎内部 AST 的代码须更新 import 并重编, Soka 插件接口不变. 独立验证目前覆盖两类实际改写, 未声称证明所有规则.

## M4 同一结果的源码和定位
- [x] A: S/decompiler/BdecDecompiler.java 周边实现有界不可变快照, 同键并发合并, 失败/partial/取消不驻留.
- [x] B: 核查 S/service/decompile/DecompilerRunner.java、工作区代次和关闭路径, 不持有工作区或插件对象.
- [x] 主: 接入源码与 sourceMap, 验证键隔离、失效、容量、取消和位置一致性. 不改变其他引擎 SPI.

M4 验收: Android 工作区单独令牌, 原始 DEX 输入换代, 同键共享, 256 条及估算 64 MiB 双上限. 严格对比及未绑定上下文不复用, 刷新清除当前代, L2/L3 仅命中文本时首次定位仍需一次计算. 8 并发请求加载一次, 源码和位置跨上下文引用同一个文本实例. 失效、部分结果、失败、超重及关闭检查通过. IDEA 与 Maven 484 项、Python 3 项通过, CFG 300/38 块零遗漏, 674 对反查, diting 304 块有 3 块仍回退 Smali.

## M5 原生 DEX 首批可验证路径
- [x] A: B/dex 建立解码指令、寄存器与 code-unit 地址的输入及校验; B: 核查 S/service/android 已有 DEX 读取、CFG 和位置边界.
- [x] 主: 不经 class 文件或 JVM 栈模拟, 先打通受限方法的寄存器到公共 IR、Java 和原始位置. 校验类型、寄存器覆盖及指令范围, 未支持指令或异常表整方法拒绝. 独立提交后 Soka 接入并验证, 不默认替换未验证的整类输出.

M5 验收: 独立 b882629, 383 项通过, 六个手写样本方法经 D8、寄存器 IR、Java、javac 后对照整数溢出、除零和实例参数. 仅支持标准小端 035、037–040 里受限 int 直线方法, 不作全文件校验或整类替换. Soka 与 CFG 共用一次 DEX 读取, 地址序列完全匹配才提供独立方法片段页签. IDEA、485 项 Maven、3 项 Python 通过, 实测 JavaFX 块选择、片段反查及 Smali 跳转. 两端各 224 份 JVM 输出逐字节一致, 原有 7 个占位类未消除.

## M5.1 验收发现的整类回退问题 (进入 M6 前处理)
- [x] Tiny.fail 在原生路径按预期拒绝异常表, 但旧转换链生成外层 var0 和 catch 内同名声明. A 排查根因, B 独立补回归, 主复核场景、修复并复编整类.

M5.1 验收 (2026-12-28): 7d1ed6a 提取 TryDeclarations, 在处理器翻译前用正常出口 PHI、真实读取、同槽同名同类型证据提升声明, 不对 catch 同名局部做文本替换. 新测试在 b882629 上复编失败, 修复后独立 384 项通过, 224 份输出不变. IDEA、485 项 Maven、3 项 Python 通过. 从 GUI 取出整类复编, fail(-500..500) 1001 项通过, 片段双向与 Smali 通过. 300/38、674 对及 diting 304 块结果不变.

## M6.1 原生整数条件与汇合 (独立验收)
- [x] A: 解码 if-test、if-testz 条件与目标. B: 准备 D8 有分支的受控复编、行为及非法跳转测试. 主: 只接收可证明的前向分支、独立返回或明确汇合点, 逐路径寄存器版本和合并, 核实指令地址、片段正反查及未支持方法拒绝.

M6.1 实测 (2026-12-28): 独立 9b1edb4, 386 项通过. 两路赋值只在定义均存在时合并, 合成 PHI 不映射到原始指令, 拒绝分支跳入指令内部、未定义读、回边和第二个条件. IDEA、Maven 485 项、Python 3 项通过. Tiny.test 实测 CFG → 片段 → 另一基本块 → Smali, Tiny.fail 整类继续可编译. 初次打包后并发跑 APK 与四组输出对照时两个 JVM 因 Windows 提交内存不足退出, 串行重跑, 224 份结果与独立仓库逐字节相同. JavaFX 原有 44 个场景与两个新方法的片段反查、Smali 定位通过. 受控复编行为差分 75,514 组通过 (深层异常和资源 25,650、SSA 4,218、文档 API 1,066、分支循环 44,580). diting 的 bingbaihanji/spectrum/ 包 debug 134 类 693 方法, release 135 类 700 方法, 两份各 32 个纯整数签名, 原生预览各 1 个 Fft.computeBinCount. 不将转换链成功数算作原生覆盖率.

## M6.2 整数 switch 与共享出口
- [x] A: packed/sparse 表按 code-unit 对齐、键和跳转范围验证. B: 独立构造含共享标签、默认分支、损坏表的受控用例. 主: 只在所有路径出口可证时结构化, 验证 switch、break、共享返回的实际指令位置, 表及填充不得伪装成可执行指令.

M6.2 实测 (2026-12-28): 独立 ac93ae9, 393 项通过. D8 的两种表与手写共享出口复编对照共 23,403 次, 覆盖默认分支共享显式键、合并标签、跳出赋值和 break, 不映射填充、数据区或合成赋值. 只接收末尾单表、各臂独立返回或跳到末条公共返回, 不推测跨臂贯穿. IDEA、Maven 486 项、Python 3 项通过. JavaFX 两个 switch 实测基本块 → 片段 → break 反查 → Smali, 另复跑 calc/test. GUI 整类复编后两个 switch 15,602 次、fail 1,001 次对照通过. 两端 224 份 JVM 输出一致且对 M6.1 无变化, 7 个占位类不变, 300/38 块无遗漏、674 对反查通过.

## M6.3 通用原生 CFG 与 SSA
- [x] A: 多重分支、goto、回边、不可达代码和基本块边界. B: 定义链、块活跃性、干涉与多前驱 PHI 固定点. 主: 核对方法 CFG 与 Smali 逐指令一致, 不可归约或模型超限则整体回退.

M6.3 实测 (2026-12-28): 独立 1e9db21, 411 项通过. 复杂整数路径上限 256 槽、256 块、2048 指令、32 层区域. T1/T2 检查可归约性, 活跃入口与同槽 PHI 合并, 从 AST 重建每条原始边复核真假方向和循环出口. 仅支持能用连续区域表达的循环和分支, 多出口无法证明则拒绝, 不删除真实 goto 的来源. D8 和手写后测循环等原生片段复编 1,901 次对照. IDEA、Maven 487 项、Python 3 项通过. JavaFX 初次脚本未滚到虚拟化列表的 continue 行, 滚动后实测 loop/triangle 的 continue、diamond 的 break 反查和 Smali 均通过. 整类复编新场景 35,014 次对照通过. 224 份 JVM 输出相同, 7 个已有占位类不变. 300/38 块无遗漏、674 对反查. diting 两包纯整数签名均仍为 1/32, 31 个缺失方法中各有 14 个只含 iget 和 return, 优先验证字段读取.

## M6.4a 本类整数和数组字段读取
- [x] A: 从已校验的声明中提取非静态字段类型与名称, 排除歧义. B: 字段与数组复编、异常行为测试. 主: 实例接收者、槽覆盖和类型约束, 按原顺序保留读操作, 验证 diting 两包的实际增量及静态源码.

M6.4a 实测 (2026-12-28): 独立 f225657, 417 项通过. 接受直线路径中已证实属于当前 this 的 int 和 int[] 实例读、array-length 和整型 aget. 对接收者被覆盖、同名冲突、字段声明与操作码不符、静态读或写操作等整体拒绝. 通过 D8 样本复编检查 volatile 读取次数与位置、空数组、空引用、越界和除零先后. IDEA、Maven 488 项、Python 3 项通过. GUI 实测 Members.mapped 正反查与 Smali, GUI 输出整类复编通过. 两端同批和前一批 224 份 JVM 输出一致, 7 个已有占位类不变.

只读实测 diting 的 bingbaihanji/spectrum/ 包: debug 134 类 693 方法、release 135 类 700 方法, 每包纯整数签名 32 个, 原生可预览从 1 到 17, 增量为 14 个字段读取和 PeakQueue.indexAt、WaterfallModel.mappedEndColumn. 逐一对照源文件字段和数组下标表达式. 按源码字段类型补齐最小类声明后, 两包共 34 份片段通过 javac, 不代表真实类复编或执行. 剩余每包 15 个中 12 个含调用, 其余为 PeakQueue.capacity (float[] 长度)、WaterfallModel.mappingBinCount (数组判空)、nextTarget (分支和写字段).

## M6.4b 类型、成员和调用
- [x] b1 (独立 4ff4a1b): A 按当前 code_item 读取 method_id、原型及本类分派标志; B 解码 35c/3rc. 主: 接入 IR、AST、真实 offset 配对, 复编验证丢弃结果和实参顺序. 独立 432 项通过, 两包均 27/32.
- [x] b2 (独立 f31ac1a): A 前驱类型汇合及引用判空; B 宽参数和返回约束. 主: 宽常量、重叠 move-wide、图中调用与 move-result 视为不可拆分的求值单元. 独立 443 项通过, 两包均 29/32.
- [x] b3 (独立 6d2ebce): A 只写已验证的非 final 本类 this 字段, 支持本类静态数组读; B 审查声明冲突和未知指令边界. 主: 统一描述符约束, 用 SSA 组验证回边类型, 对照 IR/AST 的调用、字段、数组及整数除余事件顺序和来源. 真实 nop 单独映射为空块. 独立 455 项通过, 包含 DEX 专项 73 项.

M6.4b 验收 (2026-12-28): 仅统计 diting 的 bingbaihanji/spectrum/ 下 `(I*)I` 方法, debug 134 类/693 方法、release 135 类/700 方法. 两包原生预览从各 17/32 到 31/32. 不是整个 APK 的反编译成功率. 新增 14 个和剩余 1 个逐项对照:

| 方法 | 源码及 DEX 检查 |
| --- | --- |
| Preferences.getAudioSource、getFftSizeLog、getPeakMarkerCount、getSampleRate、getTransformInterval、getDecimationCount | 按各自 APK 内资源表核对 12 个 key/default 参数, 非当前构建目录 R.txt (debug 的 transformInterval 有偏移). getDecimationCount 先调用 getFftSizeLog, 再读配置、min、max. |
| SpectrumTrace.peakQueueCapacity、SpectrumView.getMarkerBin、PeakQueue.capacity | 引用接收者分别调用 capacity 和 markerBin; priorities 是 float[], 只取长度. |
| SettingsFragments.Audio.getNativeSampleRate、getEffectiveSampleRate | getValue、parseInt、音频参数 16/2, 仅零值路径调用私有回退方法. |
| WaterfallModel.mappingBinCount、nextTarget | 数组快照判空后才读长度; 行号为零切换位图并重置行号, 非零只减行号. 区分两包寄存器复用和 debug nop. |
| AudioUtility.probeEncodingSupported | 静态 SAMPLE_RATES 数组, 每轮一次探测, 成功提前返回, 无成功时按曾否被拒绝返回 -1/0. |
| AudioUtility.probeSampleRate | 两包均有 7 条保护区间/处理器关联, 含 catch-all、两种异常、AudioRecord 构造、释放与重抛. 留给 M6.5, 保留整类转换和 Smali, 不发布部分原生预览. |

只读源文件, 把每包 31 个片段换入 11 份原源码副本并用对应 Android 依赖 javac -proc:none 均通过. 不执行真实 APK. 受控 Calls/Transfers 样本复编执行覆盖抛错前后写入、早退、循环调用次数和多轮状态. 原生 debug 52 块/169 个指令位置, release 50 块/164 个指令位置, 每包含 18 对共享源码行和 3 次 iput, 所有已发布位置反查到唯一原块. GUI 实测 Calls.orDefault 的 CFG、共享调用行反查及 Smali. 既有整类回归 300/38 块无遗漏 (精确 283/36, 结构 17/2), 674 对反查. IDEA、Soka Maven 490 项、Python 3 项通过. 与上版及独立库 224 份 JVM 源码一致, P0 无新增, 已有 7 个占位类不变.

限制: 入口仍是纯整数签名. 调用仅支持 static、virtual、interface 和已证明的本类私有 direct, 外部声明依赖 DEX 编码, 不做跨 DEX 链接证明. 直线内支持 J/D/F 调用约束, 不把未证明的整数常量直接解释为浮点或 null. 分支和循环不接收宽槽或浮点结果, 不推测引用公共父类. 不替换整类引擎或改动插件 SPI.

## M6.5 异常与同步 (2026-12-28)

按模块各派两个并行任务, 主线负责接线, 复核和串行测试. 独立库先提交, Soka 最后同步.

- [x] M6.5a `54638dc`: 读取 try_item 和共享 encoded_catch_handler, 校验真实指令边界, 保护范围, 有序处理器, 可选 move-exception, move-result 入口和 monitor-exit 的推进地址. 受保护方法不得进入普通 CFG.
- [x] M6.5b `c70b357`: 异常边传播执行前版本, 正常边传播执行后版本, 位集迭代求到达定义和多前驱 PHI. 只合并唯一同类型 new-instance / invoke-direct 或 range, 允许跨不触碰分配槽的整数复制和 nop. 未初始化引用不能发布, 布尔实参须证明所有来源均为 0/1.
- [x] M6.5c `371660d`: 逐可抛指令验证外层分派, 合流到同一正文且不影响读取的前缀才能消除. 单个 catch-all 的正常清理与异常清理必须同调用同参数且原异常重抛, 或两处 monitor-exit 释放同一把锁. 保留独立整型 PHI 槽和共享返回. 受控 Protected 两种 D8 布局复编执行, 逐版本各 21 组输入比较返回/异常和调用轨迹, 另验除零与正常解锁路径. 独立库 517 项测试通过.
- [x] M6.5d: 核对 14 份引擎源码和 3 份测试资源的 Git 对象一致, 更新 bdec 缓存标识. 宿主按指令序号核对有序异常表及 code-unit. 片段行 `≈` 为结构推断, `=≈` 为混合来源, 多块反查保留全部命中并分别计数. 受控 GUI 验证构造行 1 精确 + 2 结构, finally 和共享 catch 结构定位, 调用行精确反查与 Smali 跳转.

对照 diting 的 AudioUtility.probeSampleRate(IIII)I: debug 60 条指令 / 23 块, release 42 条 / 17 块. 两包各 7 条保护记录. 分配前失败不释放, 构造成功后 getState 和日志位于内层 try 中, finally 只调用一次 releaseQuietly. 两种捕获入口的复制链都还原为四个原始参数, IllegalArgumentException 返回 0, SecurityException 返回 -1. 仅静态对照 APK 和源码, 不运行外部应用.

| diting 业务包 | 总方法 | 原生 `(I*)I` 预览 | CFG 块 | 精确指令位置 | 结构指令位置 |
| --- | ---: | ---: | ---: | ---: | ---: |
| debug | 693 | 32/32 | 75 | 193 | 36 |
| release | 700 | 32/32 | 67 | 184 | 22 |

每包 32 个片段替换到 11 份原源码副本, 使用对应依赖 `javac -proc:none` 通过. 不是整包原生反编译成功率. IDEA 构建, 宿主 Maven 492 项和 Python 3 项通过. 既有整类定位回归 300/38 块无遗漏, 674 对反查. 四组 JVM 对照共 224 份源码与上一版和同步后 JAR 均无差异, P0 无新增, 两包既有的 7 个 D8 占位类不变.

### M6.5e-g 与 M6.6 本轮验收 (2026-12-28)

按模块异步拆分识别器、寄存器、调试名及独立对照测试, 主线审查并接入. 每段均使用独立 bdec 的暂存区快照串行跑完整 Maven 测试, 不带入用户未提交的 JVM 改动.

| 阶段 | bdec master | 通过 | 已验证边界 |
| --- | --- | ---: | --- |
| M6.5e | `adb82f5` | 527 | 同一清理栈的前向多返回、内外清理异常替换、同锁重入、直线资源构造和逆序关闭. 未证明 AutoCloseable 时保留显式异常抑制协议. |
| M6.5f | `0aa404b` | 537 | 直线 void、基本类型、对象和数组原型, 精确类型调用、宽槽覆盖、实例字段、直接调用 Object() 的构造器和受限静态初始化块. |
| M6.5g | `be9a29e` | 548 | 受限无副作用条件、三元及布尔取反, 仅内联相邻且同槽返回的字段和直接返回常量, 以结构位置保留折叠指令. 参数名仅用于新类型路径, 调试信息损坏或命名冲突整组回退. |
| M6.6 | `a804e4a` | 565 | 单个请求跨 DEX 唯一定义检查、类候选、按完整签名平移的整类行表, 以及同类型 int/float 数组逐元素二元调用循环. |
| M6.6 复编修复 | `1bda937` | 566 | Capture 复现匿名类合成字段引用错误. 合成字段仍参与同名冲突检测, 但不能当作源码可见字段. |

受控资源位于独立库 `src/test/resources/dex` 和宿主 `soka-ui/src/test/resources/dex`. 每个样本单独 `javac --release 17 -g`, 传入该次生成的全部 class 到 Android build-tools 36.0.0 D8, 分别使用 `--debug` 或 `--release`. Resources 额外指定 `--min-api 26` 以保留 `Throwable.addSuppressed`. 保留同名 Java 文件以重建 DEX. Cleanup 每版 42 组调用返回/异常及轨迹对照, Resources 每版 3 个实参 × 32 组失败组合比较主异常和有序 suppressed 消息. Choices 两版分别覆盖共享出口和独立返回. Combine 包含数组别名、浮点负零、NaN、空引用和部分写入后的越界.

## M6.6 接管门槛

`DexFrontend.assessClass` 只返回候选或拒绝原因, 不替换当前生产整类链. 仅接受直接继承 Object 的普通顶层类子集. 注解、接口、无法保真的字段、声明冲突或任何方法不支持均不发布部分源码. 上限为 64 份 DEX、每类各 128 个字段和方法、65536 个代码单元及约 1 Mi 字符. 方法级预览和整类候选分别验证, 不能用前者数量推算整类覆盖率.

- 4 线程各 20 轮交替请求 8 组工作区输入, 验证多 DEX 顺序、重复定义、中断、输入释放和深层不可变快照. 不声称已测量长期驻留内存.
- 独立库 96 MiB 堆静态扫描 diting 的 debug 8 个 DEX 和 release 1 个 DEX. 两版只有 `plot/ArrayMath` 满足整类候选条件, 均可独立复编. 与原始 Java 及 `javap -c` 对照, 以 second.length 为上界, 逐次读取 first、second 后调用 Math.max(float,float) 再写回. 多出的临时变量不改变数组读写顺序. 未运行 APK.
- debug/release 分别有 125/126 个类不满足类级限制, 各 7 个 `-IA` 非 Java 类名, 各 1 个 `util/OpenSourceLicensesDialog.show(Context)` 因方法不支持而拒绝整类. 不允许按类名绕过门槛.

### Soka 最终 JAR 复验

只统计 diting 的 `bingbaihanji/spectrum/` 包及子包. 位置按方法预览中的指令计数, 结构推断不计入精确位置. 整类候选另外在 96 MiB 堆复核, 与独立库结果相同.

| APK | 原生预览 / 全部方法 | 其中 `(I*)I` | 预览基本块 | 精确位置 | 结构推断 | 整类候选 / 类 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| debug | 156 / 693 | 32 / 32 | 202 | 454 | 126 | 1 / 134 |
| release | 156 / 700 | 32 / 32 | 194 | 445 | 112 | 1 / 135 |

- 两版各按二进制类名和完整方法原型替换 35 份源码副本中的 155 个方法, 使用对应依赖 `javac -proc:none` 通过. 剩余 `R.<init>()V` 无手写源码可匹配. 整数子集另做每版 11 份副本的 32 个方法替换复编, 均通过. 复编不代表全部方法行为等价.
- 首次复编发现 `LogSpacedValues$LogSpacing$1.hasNext()` 引用了手写源码中不存在的 `this.val$inner`. 修复后拒绝该片段, 保留 CFG 和 Smali. 两版各 5 个受控整类样本 44 个方法交叉核对指令、片段和整类位置. 共享 finally 的多个基本块不虚报精确定位.
- IDEA 构建、宿主 Maven `clean package` 495 项及 Python 3 项通过. JavaFX 的构造、finally、catch、精确调用与 Smali 跳转均通过. 既有整类定位两组 300 和 38 个基本块无遗漏 (分别含 17 和 2 个合成位置), 反查 674 对. 四组 JVM 对照 224 份源码无差异, P0 无新增, 既有 `-IA` 语法问题仍在.
- bdec 仍是唯一内置引擎, 插件 SPI 不变. 现有 CFG 使用方法预览, 尚未让原生 DEX 默认接管整类反编译.

### 继续放行前的工作

- [ ] 以 `OpenSourceLicensesDialog.show(Context)` 为对照扩展调用和复杂构造器, 分析受检异常、嵌套 try、异常路径与循环 break/continue 交叉及更复杂的资源清理.
- [ ] 从多 DEX 唯一类定位扩展到跨 DEX 类型层次、成员、泛型和重载解析. 证明捕获变量来源后再恢复匿名类, 逐项处理内部类、接口、注解与静态字段.
- [ ] 长时间多工作区内存与取消测试, 双通道对照源码、行为及 CFG 正反查后逐类放行. 无法证明时继续回退.

## M6.7 与 M6.8: 跨 DEX 解析和异常控制流 (2026-12-28)

独立 bdec 的各组改动先合并审查, 只用暂存快照做完整 Maven 验收, 不带入本地其他 JVM 改动. 宿主验证暴露的问题先回独立库修复, 再同步原文件和样本.

| 阶段 | bdec master | 通过 | 变更 |
| --- | --- | ---: | --- |
| M6.7 | `c45be68` | 584 | 按请求解析唯一类定义, 校验父类、接口、数组赋值、成员可见性、隐藏、桥方法与重载. 相邻构造合并, 单捕获 Runnable 和方法级 Throws. |
| M6.8 | `285a59f` | 594 | 整数循环的 break/continue 和清理重抛, 一层类型捕获与多层 finally, 类型化调用的有序 catch、空值回退和共享出口. 支持宿主按索引读取依赖. |
| 整类复验 | `07f101f` | 594 | 仅放行可还原的系统 Throws 声明, 按方法索引归属. D8 的空类注解集合和无集合等效, 非空类注解、字段和参数注解仍拒绝. |
| 跨 DEX 复验 | `ba6ab28` | 595 | 补齐已核对的 Comparable、Cloneable 和 Serializable 接口边, 不捏造泛型成员. 修正保护区内条件返回的缩进. |

- `DexWorkspace` 不跨调用保留工作区或原始字节. 宿主只在索引完整、无重名且工作区有效时使用, 主 DEX 复用已读输入, 其余条目每次预览合计最多 64 MiB. 异常表、指令地址或共享行校验失败仍保留原始 CFG 与 Smali. 不更改插件 SPI 或生产整类引擎选择.
- 只补充本机 Android 35 平台库核对过的少量类型边, 包括 WebView 到 View 的父链及异常父链. 仅将 SharedPreferences.Editor、Resources.NotFoundException、PackageManager.NameNotFoundException、WindowManager.BadTokenException 这四个已核对的 SDK 成员类型从二进制名改为源码名. 不通用替换 `$`.
- `DexTypedTry` 在单个连续保护区内交汇各次调用之前的寄存器定义, 不把未完成的调用结果带入 catch. 多层清理和整数循环由独立识别器验证正常、提前退出、异常替换和重抛路径. 无法完整消费指令或证明清理顺序时拒绝.
- 受控样本沿用 `javac --release 17 -g` 与 D8 36.0.0 两种模式. Across 主类与依赖分别打成 Across 和 AcrossDeps, 复编验证重载结果为 11 和 22 而非 -1. Deferred 验证回调延迟执行. 两版合计 LoopExit 640 组、Recover 576 组行为对照, Guarded 24 组返回值、异常和副作用轨迹断言. 宿主另用真实 APK 加载器构造分离 DEX、重复定义和关闭场景, 交叉检查方法和整类位置.

### diting 源码对照

- `OpenSourceLicensesDialog.show(Context)` 两版均保留同一 WebView, 依次加载 assets、设置标题和 View、交给 GlassDialogs.show. 清理只在回调内执行 `stopLoading()`、`loadUrl("about:blank")`、`destroy()`. 标题保留整数 2131820771, 独立核对资源表为 `0x7f1100e3` (`pref_openSourceLicenses_title`). 复编后和原始编译产物的 `javap -p -c` 对比, 外层类 12 项、匿名类 9 项关键指令顺序一致, 不代表字节级等同. 没有执行 APK.
- debug 多 DEX 路径曾比单文件少 `SettingsFragments$Audio.getSupportedSampleRates()` 一项. 追踪到 ListPreference 的父链经 Preference 实现了 APK 不携带的 Comparable. 补充平台接口边, 不绕过有歧义或不完整的继承图.

### Soka 最终 JAR 复验 (bdec `ba6ab28`)

按工作区路径遍历 diting 的 `bingbaihanji/spectrum/` 包及子包. 位置按指令而非源码行统计, 精确列包括合法的 invoke / move-result 共享行, 不含结构推断. 与 M6.6 按二进制类名和完整签名比较, 旧预览无丢失.

| APK | 原生方法预览 | 新增 | `(I*)I` | 预览基本块 | 精确位置 | 结构推断 | 整类候选 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| debug, 8 DEX | 185 / 693 | 29 | 32 / 32 | 259 | 761 | 147 | 4 / 134 |
| release, 1 DEX | 184 / 700 | 28 | 32 / 32 | 243 | 719 | 118 | 4 / 135 |

- 两版均对 35 份手写源码副本替换 183 个方法并复编通过. 未匹配 `R.<init>()V`, debug 另有 `SettingsFragments$Audio.getSupportedSampleRatesForNative()[I` 不在当前手写源码中. 两版整数子集各 11 份副本单独替换 32 个方法也均通过. 源码匹配和复编不等于行为等价.
- 96 MiB 堆静态扫描整类候选, 两版均为 ArrayMath、OpenSourceLicensesDialog、PackageInfoUtil 和 PreferenceValueReader, 都通过独立复编. 生产整类仍走原链路, 原生前端只在 CFG 方法预览和整类候选评估中使用.
- bdec 独立库 595 项 (含原生 DEX 213 项), Soka 12 模块 Maven `clean package` 497 项和 Python 3 项通过. JavaFX 受控样本的构造、finally、catch、精确调用和 Smali 跳转通过. 既有整类定位 300 和 38 个基本块无遗漏, 反查 674 对. 四组 JVM 对照共 224 份源码无差异, P0 无新增, 各版 7 个 `-IA` 非法 Java 名问题仍在.
- 用最终 JAR 的 JavaFX 窗口分别打开两版 APK, 在 `show(Context)` 上触发右键 CFG. 点击 B0 定位到 Java 的 `new WebView(...)`, 从原生片段的 WebView、Runnable、show 和 setView 反查均命中 B0. 切换 Smali 选中整块 0..14, 光标在块首, 不是在片段中最后点选的调用处.

### 后续放行条件

- [ ] 用可复用的平台声明索引替代少量固定边, 验证外部成员、受检异常、泛型签名替换、桥方法以及多捕获匿名类.
- [ ] 扩展非连续保护区、非直线处理器和更复杂的嵌套资源清理, 对比正常、异常和 suppressed 顺序.
- [ ] 补充长期多工作区内存和取消压力测试, 在更多整类样本满足编译、行为和双向定位门槛后再考虑默认接管.

## M6.9 与 M6.10: 平台声明索引和共享 SSA (2026-12-28)

独立 bdec `master` 的每一阶段均从暂存快照验收, 不带入无关的 JVM 源码改动. 全部通过后同步到 Soka, 不修改插件 SPI, 不替换生产整类反编译路径.

| 阶段 | bdec master | 通过 | 范围 |
| --- | --- | ---: | --- |
| M6.9 | `bf7cdcf`, `2449ad5` | 605 | Android SDK 和显式 JAR / AAR 的只读声明索引. 按原型核对外部成员、访问权限、调用种类、受检异常和成员类名. |
| M6.10 类型化路径 | `af8f09a` | 624 | 宽值定义和异常写前状态, 经 move 和 PHI 反向传播使用点约束. 共享 35c/3rc 调用解码, 支持数值转换、浮点运算及 long 加减乘. |
| M6.10 整数 CFG | `19da7d4` | 627 | 复用同一到达定义分析, 仅在活跃读取处合并变量组. 覆盖稀疏地址、多后继、无定义路径和不可达前驱. 迁移前后两版预览源码一致. |

- 分辨率以 DEX 的方法和 code-unit 地址为准. 对同槽不同写入分别求解, 不用最后一次赋值代表全部前驱. 宽值尾槽、部分覆盖、未定义读取和冲突常量拒绝发布. 保护区仍检查 Java 作用域. 修复 `return-void` 前读取被误消除、`const/4` 开头误入数组循环及匿名 Runnable 接口类型回归.
- Soka 的 CFG 后台任务按 `compileSdk`、缺失时 `targetSdk` 选择稳定平台, 两者未知才按最新稳定平台. 可指定 `-Dbdec.android.sdk` 和 `-Dbdec.dex.libraries`, 见 README. 只缓存最近一份路径、大小和修改时间一致的快照. 外部声明不覆盖 DEX; 缺失 SDK 仍允许此前的有限平台边, 不将缺失声明视为已验证. 指定归档损坏不绕过校验.

### diting 双版本验收

用最终 `bin/soka.jar` 扫描 `bingbaihanji/spectrum/` 包. SDK 根为 `D:/Android-develop/Android-sdk`. 仅加载 JADX 清单插件后两版均读到 API 35; 不加载插件时清单版本为空, 两次扫描的预览源码和指令行表相同. 独立库用 API 35 也得到了同样的预览源码. 按类名和完整签名比较 M6.8, 无旧预览丢失.

| APK | M6.8 | M6.9 | M6.10 | 新增 | 基本块 | 精确位置 | 结构推断 | 整类候选 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| debug, 8 DEX | 185 | 187 | 207 / 693 | 22 | 281 | 973 | 156 | 4 / 134 |
| release, 1 DEX | 184 | 186 | 204 / 700 | 20 | 263 | 874 | 129 | 4 / 135 |

- 两版分别在 39 份手写源码副本中替换 205 和 203 个方法, 均复编通过. 未匹配 `R.<init>()V`, debug 另有 `SettingsFragments$Audio.getSupportedSampleRatesForNative()[I`. 两版 `(I*)I` 均 32 / 32, 单独替换并复编通过. 4 个整类候选均复编通过. `OpenSourceLicensesDialog` 及其回调的 12 / 9 项关键指令顺序与原编译产物一致.
- JVM 隔离加载原版与替换版, 对照 `AxisMap.toUnit/toPixels`、`GestureArea.xNorm/yNormFromBottom`、`Tone.configure` 和 `LogarithmicSweep.configure`. 两版共 65,510 个观察点 (含构造异常、返回值和字段), 差异 0. 按 `Float.floatToIntBits` 比较浮点值, 区分有符号零, 不区分 NaN 载荷. 未在设备上运行 APK, 不代表其余方法行为等价.
- bdec 627 项中原生 DEX 245 项. Soka 12 模块 `clean package` 499 项及 Python 3 项通过. JavaFX 两版 `show(Context)` 的 Java / Smali 导航各 6 项通过, 受控构造、finally、catch、调用及 Smali 定位通过. 既有 300 和 38 个块均无遗漏, 反查 674 对. JVM 4 组 224 份源码对照无变化, P0 无新增, 两版各 7 个 `-IA` 非法 Java 名问题仍在.

### 剩余边界

- [ ] 共用到达定义不等于全指令统一发射. 整数 IR 仍按变量组校验精确类型, 类型化片段按原型约束使用点. 继续补充引用 PHI 的可赋值公共类型、泛型签名替换、桥方法和多捕获闭包.
- [ ] 非连续保护区、复杂嵌套资源清理和更多数组循环仍需独立行为样本, 暂不默认接管整类生成.
- [ ] 验证多工作区反复切换 SDK、取消和内存压力, 并解决 D8 合成类 `-IA` 命名.

## 2026-12-28 M6.11 / M6.12 原生 DEX 约束和分支验收

独立 bdec master 先提交 `1ad3853` 和 `7be6a6e`, Soka 按文件校验 16 个引擎源文件和 6 个测试资源的 Git 对象. bdec 版本标识更新为 `1.0.0+7be6a6e`. 不改变插件接口, 不切换默认整类输出路径.

### M6.11 引用 PHI 与方法泛型

- 每个使用点沿 move 链汇集到达定义, 对不同引用来源检查公共类, 接口, 数组分量和可见性. 有多个不可比较的候选时只接受已证明的声明上界. 调用实参保留声明类型以固定重载.
- 读取系统 Signature 的字符串片段, 核对类型变量绑定, 参数化类型元数和方法原型擦除. 仅在副本, 条件和空值返回等可证明路径传播方法级泛型. 拒绝把相同擦除的不同类型变量或容器实参视为同一类型.
- 独立库 644 项通过. 两版 diting 均无新增或丢失; 泛型实际由 `GenericPhi` 的两版 D8 样本复编并比较反射声明和对象身份, 不是由 diting 的方法数量推断.

### M6.12 前向判定树与数组查找

- 无保护区的前向分支使用路径独立的寄存器快照和直线片段. 不提升短路右侧调用或字段访问. 仅可复制纯尾部, 共享 PC 降为结构位置; 深度, 指令展开和文本长度均有限制.
- cmpl/g-float 和 cmpl/g-double 保留 NaN 方向及有符号零语义. 两种数组查找分别核对循环边, 活跃槽和退出值. 浮点查找先判断外部长度再读取, 以 `!(element < threshold)` 退出; 对象查找保留 null 短路, equals 接收者和首次匹配提前返回.
- `BranchLoops` 与 `GenericPhi` 的 debug/release 均用宿主独立解码的 Smali 和 CFG 交叉检查. 独立库干净索引快照全量 664 项通过, 其中 dex 包 282 项. Soka 12 模块 clean package 500 项及 Python 3 项通过.

### 最终包与 diting 源码对照

| APK | M6.10 | M6.12 | 新增 | 基本块 | 精确位置 | 结构位置 | 整类候选 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| debug, 8 DEX | 207 | 226 / 693 | 19 | 367 | 1183 | 197 | 4 / 134 |
| release, 1 DEX | 204 | 224 / 700 | 20 | 348 | 1116 | 154 | 4 / 135 |

- 扫描范围仅为 `bingbaihanji/spectrum/`. 原有预览源码及行表变化 0. 宿主无清单插件与加载清单插件 (API 35) 两次结果一致, 与独立库 API 35 的预览源码一致. 两版均在 39 份源码副本中替换, 分别复编 224 和 223 个方法. 未匹配项为 `R.<init>()V` 及仅 debug 的 `SettingsFragments$Audio.getSupportedSampleRatesForNative()[I`. 整类候选和两版各 32 个纯整数方法均复编通过. `OpenSourceLicensesDialog` 与回调各 12 / 9 项关键指令顺序不变.
- 隔离 JVM 对照原版和替换版: `AxisLock.isAny`, `PinchGesture` 两个焦点位移方法, `Viewport.clamp`, `ColorMap.toByte`, `SpectrumTrace.firstBinAtOrAbove` 合计 40,856 个观察点. 既有六方法 65,510 个观察点. 单独抽取原始和预览 `SettingsFragments$Audio.indexOfValue`, 比较 80 次返回值, 异常类型和 equals 调用轨迹. 差异均为 0. 未在设备上执行 APK.
- JavaFX 双版本实测 `firstBinAtOrAbove` 的循环条件, 读取, 比较和自增反查, B2 选中 Smali 指令 2..4. `show(Context)` 每版 6 项及受控异常导航 5 项通过. 既有 300 / 38 块无遗漏, 反查 674 对. JVM 四组 224 份源码无变化, P0 无新增.

### 后续边界

- [ ] 扩展泛型调用实参替换, 类级变量, 通配符和多重上界; 不能凭擦除直接放行.
- [ ] 将已验证的循环形状推广到归纳变量分析和更一般的数组构造 / 写回, 例如 `AxisScale.buildLabels`. 非连续保护区与共享副作用尾部仍需独立求解.
- [ ] 两版各 7 个 `-IA` 合成类命名问题仍在. 原生方法预览通过不表示整类可接管.

## 2026-12-28 M6.13 / M6.14 原生循环、泛型调用和 D8 源码名称

### 独立 bdec 与同步范围

- [x] `f2b7d96` M6.13: 在正常边图上识别自然循环, 从回边、退出点、步长和到达定义验证单归纳变量. 支持符合条件的 `while` / `break`、带 `continue` 的 `for` 和 `do-while`. 统一解码 16 种数组操作, 依据 SSA 定义区分同槽复用和数组分量, 保留读取、调用、写入与更新的顺序. 不把结构回跳计作精确映射.
- [x] `20f7805` / `ef40f1a` M6.14: 方法签名检查擦除、通配符和受控多重上界, 拒绝冲突的接口默认方法. 按 owner、名称、原型解析 `List.get/iterator`、`Iterator.next`、`Map.get`、`Optional.get` 和 `Collections.singletonList`. 在定义、移动、返回 PHI 间核对实参, 将源码类型与运行时类型分开, 不因类型推断提前或消除 `check-cast`. `GenericCalls` 双 D8 的 6 个业务方法复编及反射对照包含原始类型污染场景.
- [x] `3e3c2eb` / `a8ba5d5` / `a7d59b5`: `Foo-IA` 输出为 `Foo__D8_IA`, 原有合法占名类追加下划线避让. 统一声明、构造器、静态成员、类字面量、注解、方法引用、导入和文件名, 不改字符串、减法、原始描述符和源码位置键. 终审用复编后反射读写复现同名字段截获静态写入, 改为保留转义类型的包限定符; 循环计数器避让参数和静态调用包名. 仅符合 D8 标记和空类形态的合成类由无效输入改为不支持整类接管.
- [x] 独立仓已暂存内容导出至干净快照, 711 项通过 (dex 包 323 项). Soka 同步 24 份生产源码和 6 份测试资源, 逐项比较 Git blob. 缓存版本 `1.0.0+a7d59b5`. `ArrayFlow` 与 `GenericCalls` 的 debug/release DEX 逐指令对照宿主 Smali、CFG 和反向定位. Soka 12 模块 clean package 507 项 Java 测试及 3 项 Python 测试通过.
- [x] Soka 仅在实际使用 bdec 时按源码别名匹配项目重命名, 不回写原始映射. 缓存命中和引擎回退都使用实际引擎. 导出和另存为按最终声明命名, 目录覆盖策略允许覆盖磁盘旧文件, 同批次源码重名则保留第一份并报告错误. 插件 SPI 与默认整类路径不变.

### diting debug / release 验收

仅统计 `bingbaihanji/spectrum/` 的原生方法预览, 分母为扫描到的全部方法, 不是全 APK 整类成功率.

| APK | M6.12 | M6.14 | 基本块 | 精确位置 | 结构位置 | 整类候选 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| debug, 8 DEX | 226 | 235 / 693 | 395 | 1308 | 203 | 4 / 134 |
| release, 1 DEX | 224 | 233 / 700 | 376 | 1239 | 160 | 4 / 135 |

- 两版各增加 9 个预览. 在 39 份源码副本中分别替换 233 / 235 和 232 / 233 个方法并复编成功. 未匹配 `R.<init>()V` 及仅 debug 的 `SettingsFragments$Audio.getSupportedSampleRatesForNative()[I`. `OpenSourceLicensesDialog.show` 和回调的 12 / 9 项关键指令顺序一致.
- `plot/AxisScale.java:243` 的 `buildLabels` 按数组长度分配结果, DEX PC 7 读取、9 调用格式化、12 取结果、13 写回、15 更新、17 结构回跳. 隔离 JVM 比较原版和替换版的标签、异常类型、格式化参数顺序及共享缓冲区状态. 每版 1,008 组, 覆盖空值、空数组、特殊浮点值、随机位型、两种地区、三种格式及指定次数抛错. 未在设备上运行 APK.
- 最终 JAR 的两版 `buildLabels` 2,016 组全部一致, 既有 65,510 和 40,856 个观察点差异均为 0. 各版纯整数子集 32 / 32 复编. 对照上轮预览及行表, 丢失和变化均为 0. 有无清单插件两次运行一致, 与独立库 API 35 预览源码一致.
- JavaFX 实测两版片段第 9 至 12 行均精确反查到 B2, B2 选中 Smali 5 至 10 号指令. 异常路径 5 项通过, 原有两组 300 / 38 个块无漏定位, 核对 674 对反查. 四组筛选后的 JVM 顶层样本 224 / 224 复编, 仅两版各 7 份 `-IA` 从语法错误变为成功. 实际 APK 通过工作区分别导出 7 个标记类到目录、ZIP, 校验文件名、声明、两种格式内容一致并用 javac 验证.

### 剩余边界

- [ ] 多归纳变量、嵌套循环、多回边与非连续保护区仍保守拒绝. 下一步先覆盖循环内的条件分支与共享更新点, 再考虑带保护区的循环.
- [ ] 类级类型变量、跨 DEX 自定义方法的泛型替换和更一般的捕获转换仍需声明证据. 不以方法预览覆盖率替代整类验证.
- [ ] 资源约束另行跟进: 240 MiB 的 JShell 子 JVM 导出 release 时在 dex2jar 转换阶段内存不足, 1,350 MiB 串行复测通过. 限制为 3 核的 JavaFX 测试曾在插件启动等待, 设置虚拟线程调度并行度为 8 后通过. 两项均属测试环境调整, 未修改插件框架或声称消除资源问题.

## 2026-12-28 M6.15 / M6.16 循环携带值与跨 DEX 泛型推断

### 独立仓模块与审查

- [x] M6.15 `b2b1d48`: `DexTypedSsa` 在正常边上求活跃集合, 将复制源、条件操作数和仅出口使用的值纳入约束. `DexCountedLoop` 保留已验证的简单路径, `DexLoopRegions` 按实际控制流边交付基本类型 PHI, 交叉复制先取快照. 支持连续单出口自然循环、嵌套、条件回边、共享步长和循环内菱形. 拒绝缺少更新证据的回边、未初始化槽和宽度冲突. `LoopCarry` 两版 D8 的整数及浮点累加、双计数器、条件写入、二维数组和汇合后写回均复编并对照行为. 独立库干净快照 721 项通过后进入 M6.16.
- [x] M6.16 `5ba9158`: 工作区只在声明所属 DEX 中按本地 method_id 读取签名. 按原型、分派、可见性和唯一声明核准调用, 将类变量及方法变量分别绑定到接收者和参数. 通过 SSA 追踪复制链及所有 PHI 来源, 在原 check-cast 位置收窄. 终审补充 this 输入、类型变量遮蔽静态包名、嵌套实参跨包不可见、擦除相同而类型不同的多前驱反例.
- [x] `GenericClient` 与 `GenericBox` 分成独立 DEX. 两版各 6 个客户端方法按正序、逆序及索引读取, 使用 `-Xlint:rawtypes,unchecked -Werror` 复编, 比较反射泛型声明、返回对象和异常. 依赖缺失、同名重复、索引错误时拒绝. 类级声明能用于方法预览不代表允许对泛型类整类接管.
- [x] 独立库最终干净快照 735 项通过. Soka 同步 12 份生产源码和 9 份样本资源, 逐文件比对 Git blob. bdec 缓存版本 `1.0.0+5ba9158`. 宿主以双 DEX APK 工作区及单文件路径核对 Smali、精确与结构映射和 CFG 反查. 12 模块 clean package 509 项 Java 测试、3 项 Python 测试通过. 未变更插件 SPI 或整类默认路径.

### diting 与最终 JAR

仅统计 `bingbaihanji/spectrum/` 下的原生方法预览. 精确位置为全部指令映射减去结构位置, 与整类候选分开统计.

| APK | M6.14 | M6.16 | 基本块 | 精确位置 | 结构位置 | 整类候选 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| debug, 8 DEX | 235 | 248 / 693 | 458 | 1618 | 217 | 4 / 134 |
| release, 1 DEX | 233 | 247 / 700 | 445 | 1549 | 176 | 4 / 135 |

- 新增 13 / 14 个预览均来自 M6.15. M6.16 的跨 DEX 泛型增量由独立 D8 样本验证, 未给这两个 APK 额外增加方法. 两版旧预览源码和行表变化均为 0. 有无清单插件结果一致, 最终 JAR 与独立库 API 35 方法源码相同.
- 两版分别在 40 / 41 份源码副本中替换 246 个方法, 均可复编. `R.<init>()V` 和仅 debug 的 `SettingsFragments$Audio.getSupportedSampleRatesForNative()[I` 未匹配, 不计为成功复编. 纯整数子集各 32 / 32 通过. `OpenSourceLicensesDialog.show` 和回调的 12 / 9 项关键指令顺序一致.
- 隔离 JVM 对照 `createLogPositions`、`buildFrequencyLabels`、四种信号的 `generate` 和 `Decimator` 的两个复制方法, 各版 2240 个观察点均一致, 包括异常、输出数组、相位与直流估计. 其余新增方法从原源码和预览中提取并在等价外壳内对照, 以简化的 MotionEvent、SeekBar 和 Bitmap 替身验证调用顺序与状态, debug 9216 项、release 11264 项一致. 以上不是设备实测.
- `AxisScale.buildLabels` 两版共 2016 组对照及既有 65510、40856 个观察点无差异. JavaFX 实测两版 `buildLabels` 片段第 9 至 12 行反查 B2, 跳转 Smali 5 至 10. `buildFrequencyLabels` 的第 14、17 行命中 B3, 第 21 行命中 B4, 第 25 至 27 行命中 B5, 点击 B3 选中 Smali 6 至 12, 从 aget 到 goto.
- 异常结构与精确位置交叉检查通过 5 项, 既有两组 300 / 38 个块均无漏定位, 核对 674 对反查. 四组筛选后的顶层 JVM 样本 224 / 224 复编, 与 M6.14 最终包的源码逐文件一致.

### 下一阶段边界

- [ ] 优先处理受保护循环的异常边活跃值、清理顺序与多个出口. 当前不合并非连续保护区, 不为未证实的引用 PHI 补默认值.
- [ ] 跨 DEX 泛型暂限可验证的普通类直接声明、Object 上界及直接读取的通配符投影. 继承链类型实参、复杂上界和捕获转换需独立证据, 同名重载暂不猜测.
- [ ] 低内存导出与低并行度插件启动问题仍需独立排查. 本轮 JavaFX 验收继续使用虚拟线程调度并行度 8, 并非资源问题修复.

## 2026-12-28 M6.17 / M6.18 受保护循环、引用汇合和泛型继承

### 独立仓模块与宿主验收

- [x] M6.17 `2246f9a`: 正常后继先扣除当前写入, 异常后继另行合入处理器活跃槽. 在每个可抛点之前转存异常路径需要的值, 避免失败的数组读取覆盖旧值. 在正常图上识别一个受保护的连续自然循环, 对照原始保护表核准每个可抛点, 支持独立捕获返回、共用返回和内联提前返回. `GuardedLoop` 双版复编对照 288 组, 补充同轮第二个抛出点、宽槽破坏和保护区错位反例.
- [x] 每轮双层 finally 限于可验证的整数循环. 正常回边、break 和异常三份内层清理都必须进入同一外层分派, 另核准重抛身份和清理参数. `NestedLoopExit` 两版 192 组对照调用轨迹、返回与异常覆盖顺序. 独立库 751 项通过, 再进入 M6.18.
- [x] M6.18 `18b391d`: 沿 SSA 复制链收集引用和数组的到达定义, 逐边检查 PHI 的可赋值性, 无来源、需要向下强转或仅有泛型擦除时拒绝. `ReferenceLoop` 两版整类复编, 比较 40 组对象身份、空数组、null 及异常结果.
- [x] 独立 DEX 中的 `GenericChild`、`GenericMiddle`、`GenericBase` 和 `InheritedClient` 验证两层形参交换、实际接收者和符号父类一致性. 按声明所属 DEX 的 method_id 读取签名, 允许已核准的不同元数重载、直接只读捕获和单一 Number 上界, 保留原 check-cast 的执行位置. 两版各 6 个客户端方法通过严格复编和行为对照. 同元数歧义、依赖缺失或捕获写入拒绝, 不输出残缺整类.
- [x] 独立库隔离快照 771 项通过. Soka 同步 10 份生产源码、21 份样本资源, 逐个核对 Git blob. 内置 bdec 缓存版本 `1.0.0+18b391d`, 不改变默认整类交付和插件 SPI. 12 模块 clean package 通过 511 项 Java、3 项 Python 测试. 单 DEX 循环和四 DEX APK 泛型调用按独立解码的 Smali、保护表、CFG 逐指令反查. debug 的 nop 可同清理副本共用结构行, 因此按 Smali 调用而非按共用行的指令数核准每层三份副本.

### diting 业务包与最终 JAR

| APK | M6.16 方法预览 | M6.18 方法预览 | 基本块 | 精确位置 | 结构位置 | 整类候选 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| debug, 8 DEX | 248 | 250 / 693 | 470 | 1656 | 219 | 4 / 134 |
| release, 1 DEX | 247 | 248 / 700 | 451 | 1578 | 177 | 4 / 135 |

- 新增的是两版 `SettingsFragments$Audio.applyAudioSourceEntries()` 和 debug `WaterfallRenderer.recycleBitmaps()` 的循环前提前返回. M6.18 的引用与泛型增量在独立 D8 样本上验证, 未进一步增加这两个 APK 的方法数. 这些统计只针对 `bingbaihanji/spectrum/` 下的原生方法预览, 不是完整 APK 复编率.
- 初次用当前源码复编 debug 时字段名不匹配. `dexdump` 确认两版 DEX 分别读 `probedEncodings` 和 `probedAudioSources`. debug 验证副本仅将 `SettingsFragments.java` 换为 diting `165033d` 版本, release 沿用当前工作区源码. 未改动 diting 原文件、APK 或预览源码.
- 每版各 41 份源码副本, 分别替换并复编 249、247 个方法, 仅 `R.<init>()V` 无源码匹配. 两版纯整数子集各 32 / 32, `OpenSourceLicensesDialog.show` 和回调的 12 / 9 项关键指令顺序一致. 有无清单插件的结果相同, 与独立库 API 35 扫描的预览源码相同, 旧方法无丢失、源码和行表无变化.
- `AxisScale.buildLabels` 共 2016 组, 既有 65510、40856 观察点无差异, 另两版各 2240 个隔离 JVM 观察点一致. MotionEvent、SeekBar、Bitmap 等简化替身各版 11264 项通过. 按 aapt2 核对的两张资源表 ID, 用 Resources 和 ListPreference 替身对照 `applyAudioSourceEntries` 的调用顺序、数组内容、空输入、越界和调用失败, 每版 72 组通过. 非 Android 设备实测.
- JavaFX 片段跳转 24 项、异常路径 5 项通过. 两组既有 300 / 38 块无漏定位, 核对 674 对反查. 四组筛选后的 JVM 顶层样本 224 / 224 复编, 与 M6.16 最终 JAR 的源码逐文件相同.

### 后续优先级

- [x] M6.19 静态字段解析及类初始化顺序. debug / release 未预览方法中分别有 66 / 67 个含 sget 或 sput, 不是承诺可新增的方法数. 先验证 `AxisScale.clearAxisTicks`、`AxisScale.format` 和 `WaterfallModel.paletteScale`, 覆盖字段隐藏、可见性、volatile 和读写副作用.
- [x] M6.20 补非泛型 check-cast、迭代器及引用循环的源码类型传播, 以 `AxisScale.collect` 为对照. 同元数重载、接口与多重上界、嵌套捕获不能只按擦除推断.
- [ ] 异常处理仍限可证明的保护布局. 处理器读取每轮首次抛出之前才定义、但入口没有定义的槽时仍拒绝, 不填默认值. 任意层数或非连续复杂清理另行扩展. 低内存导出与低并行度启动问题仍独立跟进, 本轮 JavaFX 验收使用并行度 8.

## 2026-12-28 M6.19 / M6.20 静态访问、数组构造、引用检查与迭代器

### 独立引擎与宿主校验

- [x] M6.19 `101e599`: 14 条 `sget*` / `sput*` 按 21c 解码, 对照声明类型、槽宽、可见性、继承隐藏和符号所有者. 保留每次静态读取和调用顺序, 不跨越 volatile、可能的类初始化或异常边合并. 外部可能被 javac 内联的 final 基本类型与 String 不作为普通读取发布. 本类空白 final 仅在直线 `<clinit>` 唯一写入, 非默认编码初值阻止重写. 整类仍拒绝含 `static_values` 的类, 只为能证明唯一赋值的静态 final 引用或数组生成空白声明.
- [x] `fill-array-data` 仅合并直线代码里紧邻的新数组. 使用分配点的 SSA 唯一到达定义核对长度, 允许多个数组复用一个常量. 校验数据块引用、对齐、元素宽度、长度、边界和尾部覆盖. `StaticArrays` 双版逐项对照八种基本类型数组, `StaticFlow` 双版覆盖宽槽、读写、调用顺序及引用身份. 第一阶段隔离快照 796 项通过, 两版方法预览 261 / 262, 原有候选无丢失.
- [x] M6.20 `639a36d`: `check-cast`、`instance-of` 先读取旧版本, 异常边不提交强转结果. 区分普通引用转换与泛型来源证据, 按擦除原型固定普通重载的参数类型. 仅已核实的 `Iterable.iterator`、`Iterator.hasNext`、`Iterator.next` 链传播元素类型, 保留原始检查点. 显式循环允许跳过单个 goto 的 continue / break, 没有 PHI 更新的回边须证明同一迭代器在分叉前已经取值. `AxisScale.collect` 不依赖业务名称或固定 PC.
- [x] 两条整数路径共享 22s / 22b 的立即数解码, 包括反向减法、符号扩展、移位、除余异常. `filled-new-array` / range 核对输出空间、寄存器和相邻对象结果. 整数返回签名也能走数组构造路径. 发布前本类静态访问与外部访问都校验限定名遮蔽. 独立仓隔离快照 819 项通过.
- [x] Soka 仅同步 19 份引擎生产源码及 12 份 D8 样本资源. 缓存标识更新为 `1.0.0+639a36d`, 插件 SPI、唯一内置引擎与默认整类转换策略不变. 宿主独立解码确认尾部对齐字不是可执行 nop, 不生成虚假位置. 仅允许同一块内相邻的数组构造和 `move-result-object` 共用精确行, 禁止转移或保护边界单独进入结果. 四组双版样本每版 32 个方法, 逐一核对 Smali、CFG 和行表 (debug 145 / release 140 条指令). 12 模块 clean package 通过 514 项 Java 和 3 项 Python 测试.

### diting 业务包

| APK | M6.18 方法预览 | M6.20 方法预览 | 增量 | 基本块 | 精确位置 | 结构位置 | 整类候选 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| debug, 8 DEX | 250 | 272 / 693 | +22 | 543 | 1948 | 268 | 4 / 134 |
| release, 1 DEX | 248 | 273 / 700 | +25 | 523 | 1936 | 226 | 4 / 135 |

- 范围仍为 `bingbaihanji/spectrum/` 原生预览, 不代表 APK 整体或整类复编率. 两版均新增 `AxisScale.clearAxisTicks`、`format`、`collect`、`WaterfallModel.paletteScale`、`AudioUtility.<clinit>`、`AudioFft.getWaveGeneratorByName` 和 `getWindowByName`. 原始 `HashMap` 读取先保留 Object 再于原位置转换, 不虚构字段的泛型签名.
- 最终 JAR 有无清单插件扫描一致, 与独立引擎的 API 35 扫描源码一致. 旧候选无丢失, 逐项比较源码和行表均无变化. 两版各 42 份 diting 源码副本, 除 `R.<init>()V` 无对应源码外, 替换 271 / 272 个候选后复编通过. `<clinit>` 在副本中先移除被赋值字段的声明初值, 再插入未改写的静态块, 避免双重初始化. debug 仍沿用上一阶段的 `SettingsFragments.java` 版本校准. 未写入 diting 仓库或 APK.
- 两版各 5503 个新增 JVM 观察点与原始编译产物一致, 其中 `AxisScale.collect` 各 5120 组, 覆盖线性、分数和对数间距、空区间、扩容和 NaN. 其余对照 FFT 频率与带宽、音源与窗口查找的引用身份、静态数组和调色板缩放. 已有 `buildLabels` 各 1008 组、隔离 JVM 各 2240 项、两组 65510 / 40856 项对照通过. Android 简化替身各版 11264 + 72 项通过, 不替代设备测试.
- JavaFX 验收 40 项及异常路径 5 项通过. `collect` 两版的 `hasNext`、`next`、强转、拆箱、扩容乘法和 `Arrays.copyOf` 均能精确反查, `continue` 仅标为结构推断, 点击循环头回到 Smali 第 5 至 7 号指令. 既有两组 300 / 38 个块无遗漏, 674 对反查通过. JVM 四组 224 个纳入样本与 M6.18 输出逐字节一致, 无新增 P0. JavaFX 验收沿用虚拟线程并行度 8.

### 后续边界

- [x] M6.21 提前返回、双异常处理器及其与后续自然循环的汇合. M6.20 时 `AudioUtility.getPreferredSampleRate` 两版均回退: debug 的 NumberFormatException 和 NullPointerException 有不同入口, release 共用入口.
- [x] M6.22 静态编码初值的整类交付、泛型字段签名和复杂调用约束. M6.20 未预览方法中含静态访问的有 53 / 51 个, 含 `check-cast` 的有 26 / 27 个, 两组可重叠, 不能据此判断拒绝原因或承诺覆盖率.

## 2026-12-28 M6.21 / M6.22 / M6.23 异常汇合、字段初值和副作用

- [x] M6.21 `705e8e9`: `DexTryPrefix` 识别单个保护区内的快速返回和忽略异常后汇合的独立或共享入口. 验证捕获槽不覆盖后续活跃值, 保留原保护范围, 区分自然耗尽的默认值与 break 取值. `getPreferredSampleRate` 的候选循环在 try 之外, 循环内异常向上传播. 隔离快照 823 项通过.
- [x] M6.22 `68a75e0`: 按静态字段顺序解码八种基本类型、MUTF-8 字符串、null 和受限 Class 初值, 区分省略默认值与 `<clinit>` 唯一赋值的空白 final. 约束具体泛型字段读写、Map / List / Iterator 调用、单父接口类型投影和同元数重载, 保留原始强转位置. 隔离快照 848 项通过.
- [x] M6.23 `c07738a`: `DexEffects` 统一异常边、字段访问、类初始化、调用和同步判定. `monitor-exit` 用推进后的地址分派异常. SSA 仅删除经活跃分析确认无用的纯定义, 保留结构位置和异常前旧值. 支持普通及 2addr 的 int / long 除余. 独立核对 switch 前缀及各组共享标签上的除余顺序、次数和来源, 拒绝意外贯穿. 隔离快照 870 项通过.
- [x] Soka 同步 25 份生产源码及 9 份样本资源, 缓存标识 `1.0.0+c07738a`. 以宿主独立解码复核 `TryBeforeLoop`、`EncodedStatics`、`FieldCalls` 双版 Smali、CFG 和行表, 缺失保护表时拒绝预览. 12 模块 clean package 通过 516 项 Java 测试, 另有 3 项 Python 测试通过. 未改变插件 SPI、唯一内置引擎或默认整类发布策略.

### diting 业务包验收

| APK | M6.20 方法预览 | M6.23 方法预览 | 基本块 | 精确位置 | 结构位置 | 整类候选 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| debug, 8 DEX | 272 | 276 / 693 | 567 | 2088 | 280 | 5 / 134 |
| release, 1 DEX | 273 | 277 / 700 | 546 | 2049 | 235 | 5 / 135 |

- 仅统计 `bingbaihanji/spectrum/` 工作区原生预览. 两版均新增 `AudioUtility.getPreferredSampleRate` 和整类 `Decibel`. debug 另增 `LogSpacedValues`、`WaterfallModel`、`Decibel` 的静态块, release 另增 `AxisLock.toString`、`TickSpace.toString` 和 `AudioUtility.logProbe`. 旧候选无丢失. `AudioFft` 三处 volatile 读取独立成行, release 的 `DecimationStage.filter` 删除未使用的零值赋值.
- API 35 独立引擎与最终 JAR 的预览源码一致, 有无插件时源码和行表一致. 每版各取 42 份源码副本, 除没有对应源码的 `R.<init>()V` 外, 分别替换 275 / 276 个候选后复编通过. debug 仍以 `165033d` 的 `SettingsFragments.java` 对齐 APK. 未改动 diting, 不代表整包复编.
- 各版 `getPreferredSampleRate` 在 API 21 / 35 替身下对照 240 组轨迹, 含缓存、权限、两个捕获分支和循环异常. `Decibel` 对照 3 个静态值及 65536 个浮点输入. 各版另通过 `buildLabels` 1008 组、JVM 2240 和 5503 项、Android 替身 11264 和 72 项. 既有 65510 / 40856 项行为对照无差异. 替身不能代替实机测试.
- JavaFX 40 项和异常路径 5 项通过, 两组 300 / 38 个块均可定位, 674 对反查通过. JVM 四组 224 个纳入样本相对 M6.20 无变化, 无新增 P0.

### 后续边界

- 多保护段、有独立副作用的捕获臂和复杂回边不套用上述快速路径. 多父接口、无法排除的重载、不能证明的静态初值和未知副作用继续保守处理.
- 两版 `ColorMap.cubehelixColor`、`generatePalette` 仍阻止整类预览. 下一阶段优先逐条核对这两个方法的运算、转换和数组循环, 再处理 `WaterfallModel` 与 `AudioUtility` 的剩余方法.
