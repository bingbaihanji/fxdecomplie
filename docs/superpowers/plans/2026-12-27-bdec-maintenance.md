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

- [ ] M6.5e 后续: 超出单层清理的递归嵌套 finally, 多出口及异常循环, 受检异常与跨 DEX 类型层次, TWR 资源逆序关闭和 suppressed exception. 当前结构输出仅接受前向白名单, 上限 256 条指令和 64 槽, 不支持时保留原整类转换及 Smali. 不更换插件 SPI 或接管整类反编译.

## M6.6 接管门槛
- [ ] A: 类声明、内部类和签名重建及片段到整类来源合成. B: 工作区隔离、多 DEX、内存压力及能力诊断. 主: 双通道对照 diting debug/release、受控行为、CFG 正反查与内存, 逐类评估而非直接替换整条链. 不支持或不一致时禁止发布部分结果为精确源码. 每次扩大指令集均重新执行上述审查与提交步骤.
