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
- [ ] A: 解码 if-test、if-testz 条件与目标. B: 准备 D8 有分支的受控复编、行为及非法跳转测试. 主: 只接收可证明的前向分支、独立返回或明确汇合点, 逐路径寄存器版本和合并, 核实指令地址、片段正反查及未支持方法拒绝.

## M6.2 及后续长期扩展门槛
- [ ] A: 分支、switch payload、异常处理器与 monitor 的原生 CFG; B: 宽寄存器、调用及 move-result、异常入口与多前驱 SSA. 不可达块不可伪造精确映射.
- [ ] 主: 按能力矩阵扩大方法与整类接管, 双通道对照 diting debug/release、受控行为、CFG 正反查与内存; 不满足门槛保留原转换和 Smali. 每次扩大指令集均重新执行上述审查与提交步骤.
