package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.UnExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.LoopStatement;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.ThrowStatement;
import com.bingbaihanji.bdec.bytecode.model.MethodModel;
import com.bingbaihanji.bdec.bytecode.parser.SignatureParser;
import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.DominatorTree;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.cfg.PostDominatorTree;
import com.bingbaihanji.bdec.ir.InstructionRef;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.LinearIr;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.semantic.SemanticTag;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.type.TypeKind;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 基本块归约器.
 *
 * <p>将结构化的控制流图(CFG)转换为 AST 语句,将 {@link IrInstruction} 对象
 * 翻译为正确的 AST 表达式/语句节点.
 *
 * <p>核心设计:只有产生副作用的指令(STORE,RETURN,THROW,INVOKE 等)才会
 * 成为语句.中间值指令(LOAD,CONST,BINARY,CAST 等)通过追踪
 * {@link InstructionRef} 链来解析为表达式树.
 *
 * <p><b>职责拆分</b>(避免上帝类,参考 Vineflower 每模式一处理器的做法):
 * <ul>
 *   <li>{@link StatementUtils} — 无状态的语句/表达式形状判断与纯变换
 *       (后置自增折叠,return 包装,语句文本化等);</li>
 *   <li>{@link AstCleanup} — 无状态的 AST 后处理(同步前导剥离,
 *       catch 泄漏清理,finally 去重,case 终结判断,条件简化);</li>
 *   <li>{@link SwitchTranslator} — switch 模式翻译(case 区域结构化,
 *       switch 表达式结果识别,typeSwitch 守卫),经 {@link ReducerOps} 回调;</li>
 *   <li>{@link LoopTranslator} — 循环模式翻译(循环体结构化 continue/break,
 *       do-while/while 包装与条件引用声明提升),经 {@link ReducerOps} 回调;</li>
 *   <li>{@link ExprTranslator} — 单条指令 → AST 表达式/语句翻译
 *       (translateStmt/translateExpr,含 INVOKE/CONDITION/NEW/PHI 等),
 *       经 {@link ReducerOps} 回调;</li>
 *   <li>{@link ExprCleanup} — 表达式布尔性/结构等价/菱形推断/局部变量注解
 *       的纯静态助手;</li>
 *   <li>本类实现 {@link ReducerOps},仅保留依赖归约状态的编排逻辑:
 *       块分组翻译,if/try 结构化,状态维护与回调.</li>
 * </ul>
 */
public final class BlockReducer implements ReducerOps {


    /** 当前方法是否为实例方法 */
    private final boolean isInstanceMethod;

    /** 已声明变量名的作用域栈.进入/离开分支体时压入/弹出,
     *  确保每个分支拥有独立的临时变量声明. */
    private final Deque<Set<String>> declaredVarNameStack = new ArrayDeque<>();

    /** handler/finally 独立翻译时,临时忽略的外层变量名(仅由 try 体翻译产生,
     *  在 handler 作用域内可重新声明同名局部变量). */
    private Set<String> suppressedOuterNames = Set.of();

    /** 记录被忽略的外层作用域集合(按对象身份);handler 内新压入的作用域不受忽略影响. */
    private Set<Set<String>> suppressedOuterScopes =
            Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    /** 嵌套 handler 独立作用域的保存栈(内层结束恢复外层屏蔽状态). */
    private final Deque<Set<String>> suppressedNamesStack = new ArrayDeque<>();
    private final Deque<Set<Set<String>>> suppressedScopesStack = new ArrayDeque<>();

    /** INDY 指令翻译器,将 invokedynamic 模式转换为 LambdaExpr */
    private final IndyTranslator indyTranslator;

    /** 指令 → AST 表达式/语句翻译器(translateStmt/translateExpr 已拆分至此) */
    private final ExprTranslator exprTranslator;

    /** NEW+INIT 合并的临时状态(CondenseConstruction 模式) */
    private Map<Integer, List<IrInstruction>> currentNewToInit = Map.of();

    /** 已合并到 NEW 中,需要跳过的 INIT 指令 ID 集合 */
    private Set<Integer> currentInitToSkip = Set.of();
    private Map<Integer, IrInstruction> deferredStores = Map.of();

    /** STORE→Variable→LOAD 链的临时内联状态 */
    private Map<Variable, Value> currentVarStoreSource = Map.of();

    /** 当前 reduce 的方法级多引用 NEW_ARRAY 指令 ID → 临时变量名 */
    private Map<Integer, String> methodMultiRefArrayVars = Map.of();

    /** 当前正在翻译的组使用的多引用数组临时变量映射 */
    private Map<Integer, String> currentMultiRefArrayVar = Map.of();

    /** 当前 reduce() 调用的 switch 注解映射(供分支体翻译使用) */
    private Map<BasicBlock, SwitchInfo> currentSwitchAnns = Map.of();

    /** 当前 reduce() 调用的 loop 注解映射(供分支体翻译使用) */
    private Map<BasicBlock, LoopInfo> currentLoopAnns = Map.of();

    /** 当前 reduce() 调用的 try-catch 注解映射(供分支体翻译使用) */
    private List<TryCatchInfo> currentTryCatchAnns = List.of();

    /** 当前方法的纯异常处理器块集合(供循环/分支体翻译跳过处理器组) */
    private Set<BasicBlock> currentHandlerBlocks = Set.of();

    /** 已被内联,需要跳过的 STORE 指令 ID 集合 */
    private Set<Integer> currentStoresToSkip = Set.of();

    /** PHI 指令 ID → 已折叠的三元表达式(条件赋值折叠后,后续 STORE 翻译时
     *  按此映射替换 PHI 解析,避免丢 false 分支值). */
    private Map<Integer, Expression> phiReplacements = Map.of();

    /** 待跳过的指令 ID 集合(switch 表达式 follow 的 STORE/RETURN←PHI,
     *  由 SwitchTranslator 注册——case 体已把 PHI 值解析进各 case). */
    private Set<Integer> currentSkipInsns = Set.of();

    /** 待向前折叠的后置自增语句(自增在引用语句之前的情况) */
    private Statement pendingPostInc = null;

    /** 分支上下文中的基本块 ID 集合,用于 PHI 解析.
     *  在翻译分支体时记录哪些块属于当前分支,以便 PHI 节点选择正确的操作数. */
    private Set<Integer> currentBranchBlocks = null;

    // ── ReducerOps 回调实现(供 ExprTranslator 等翻译器访问归约状态) ──

    /** 当前方法是否返回 boolean 类型(缓存值) */
    private boolean currentMethodReturnsBoolean = false;

    /** 当前正在处理的 LinearIr(在 reduce() 开始时设置,用于字段/局部变量名冲突检测) */
    private LinearIr currentIr = null;

    /** 跨组全局变量使用计数,防止 per-group 内联仅因组内 load 计数为 1
     *  而内联变量,但该变量在其他组中仍有引用. */
    private Map<Variable, Integer> globalVarUseCount = Map.of();

    public BlockReducer() {this(true);}

    public BlockReducer(boolean isInstanceMethod) {
        this.isInstanceMethod = isInstanceMethod;
        this.indyTranslator = new IndyTranslator(
                this::getIndyAnnotation, this::valueToExpr);
        this.exprTranslator = new ExprTranslator(this);
    }

    /** 记录归约语句与所属组. */
    private static void addStatement(List<Statement> statements,
                                     List<Integer> stmtGroupIdx,
                                     Statement s, int gi) {
        statements.add(s);
        stmtGroupIdx.add(gi);
    }

    /** 添加归约语句,并展开 BlockGroup 容器产生的顶层 BlockStatement.
     *  BlockReducer 用 BlockStatement 作为语句列表容器,不是源码中的块作用域;
     *  直接嵌套会使组内声明的局部变量对外层不可见(后续组引用时编译失败). */
    private static void addFlatStatement(List<Statement> statements,
                                         List<Integer> stmtGroupIdx,
                                         Statement s, int gi) {
        if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                addStatement(statements, stmtGroupIdx, c, gi);
            }
        } else if (s != null) {
            addStatement(statements, stmtGroupIdx, s, gi);
        }
    }

    /** 为尚无偏移的复合语句回填组首块起始偏移(行号映射用). */
    private static void applyGroupOffset(Statement s, BlockGroup group) {
        if (s != null && s.sourceOffset() < 0
                && group != null && group.first() != null) {
            s.setSourceOffset(group.first().startOffset());
        }
    }

    /** 循环是否可正常退出(条件非字面量 true——否则补发 return 会不可达). */
    private static boolean loopCanExitNormally(LoopStatement ls) {
        Expression cond = ls.condition();
        if (ls.loopKind() == LoopStatement.LoopKind.DO_WHILE
                || ls.loopKind() == LoopStatement.LoopKind.FOR_EACH) {
            return false; // do-while/for-each 不适用此补发
        }
        if (cond == null) {
            return false; // for(;;) 无限循环
        }
        if (cond instanceof com.bingbaihanji.bdec.ast.expr.LitExpr lit
                && Boolean.TRUE.equals(lit.value())) {
            return false; // while(true)
        }
        return true;
    }

    /** 在循环体内(递归)查找首个带值的 ReturnStatement,作为正常退出的返回值. */
    private static ReturnStatement findLoopReturnValue(Statement s) {
        if (s instanceof ReturnStatement rs && rs.value() != null) {
            return rs;
        }
        if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                ReturnStatement found = findLoopReturnValue(c);
                if (found != null) {
                    return found;
                }
            }
        } else if (s instanceof IfStatement i) {
            ReturnStatement t = findLoopReturnValue(i.thenBranch());
            if (t != null) {
                return t;
            }
            return i.elseBranch() != null ? findLoopReturnValue(i.elseBranch()) : null;
        }
        return null;
    }

    /** 操作数是否为变量(直接 Variable 或 LOAD 指令结果). */
    private static boolean operandIsVar(Value op, Variable var) {
        if (op instanceof Variable ov) {
            return ov.slot() == var.slot() && ov.name().equals(var.name());
        }
        if (op instanceof InstructionRef ref) {
            IrInstruction def = ref.instruction();
            return def.opcode() == IrOpcode.LOAD && !def.operands().isEmpty()
                    && def.operands().getFirst() instanceof Variable lv
                    && lv.slot() == var.slot() && lv.name().equals(var.name());
        }
        return false;
    }

    @Override
    public java.util.Map<Integer, List<IrInstruction>> currentNewToInit() {
        return currentNewToInit;
    }

    @Override
    public java.util.Map<Integer, String> currentMultiRefArrayVar() {
        return currentMultiRefArrayVar;
    }

    @Override
    public LinearIr currentIr() {
        return currentIr;
    }

    @Override
    public java.util.Map<Integer, Expression> phiReplacements() {
        return phiReplacements;
    }

    @Override
    public IndyTranslator indyTranslator() {
        return indyTranslator;
    }

    @Override
    public boolean currentMethodReturnsBoolean() {
        return currentMethodReturnsBoolean;
    }

    @Override
    public boolean isInstanceMethod() {
        return isInstanceMethod;
    }

    /**
     * 当前方法的泛型返回类型:优先取 Signature 属性解析的返回类型
     * (带泛型实参),否则回退描述符返回类型.
     */
    @Override
    public JavaType genericMethodReturnType() {
        if (currentIr == null || currentIr.method() == null) {
            return null;
        }
        MethodModel m = currentIr.method();
        if (m.signature() != null && !m.signature().isEmpty()) {
            try {
                JavaType[] sig = SignatureParser.parseMethodSignature(m.signature());
                if (sig != null && sig.length > 0) {
                    return sig[sig.length - 1];
                }
            } catch (Exception ignored) {
                // 保持默认
            }
        }
        return m.returnType();
    }

    /**
     * 将控制流图归约为 AST 语句块.
     *
     * @param graph       控制流图
     * @param ir          线性 IR
     * @param loopAnns    循环注解映射
     * @param ifAnns      if 注解映射
     * @param switchAnns  switch 注解映射
     * @param tryCatchAnns try-catch 注解映射
     * @return 归约后的 BlockStatement
     */
    public BlockStatement reduce(ControlFlowGraph graph, LinearIr ir,
                                 Map<BasicBlock, LoopInfo> loopAnns,
                                 Map<BasicBlock, IfInfo> ifAnns,
                                 Map<BasicBlock, SwitchInfo> switchAnns,
                                 List<TryCatchInfo> tryCatchAnns) {
        // 按支配树先序遍历排序基本块(而非起始偏移量排序),
        // 确保构造函数体按控制流顺序出现.
        List<BasicBlock> sorted = dominatorTreeOrder(graph);
        if (sorted.isEmpty()) {
            return new BlockStatement(List.of());
        }

        // 缓存方法返回类型信息
        currentMethodReturnsBoolean = ir.method().returnType() != null
                && ir.method().returnType().kind() == TypeKind.BOOLEAN;
        this.currentIr = ir;
        currentSkipInsns = Set.of();
        // 保存槽的 IR 仍供异常路径匹配使用, 但不再形成循环头或 catch 中的独立赋值.
        for (var insn : ir.instructions()) {
            if (insn.hasTag(SemanticTag.SAVED_COPY)) {
                registerSkippedInstruction(insn.id());
            }
        }
        exprTranslator.indexConditionUpdates();
        this.currentSwitchAnns = switchAnns;
        this.currentLoopAnns = loopAnns;
        this.currentTryCatchAnns = tryCatchAnns;
        this.declaredVarNameStack.clear();
        this.declaredVarNameStack.push(new HashSet<>()); // 顶层作用域
        this.suppressedOuterNames = Set.of();
        this.suppressedOuterScopes =
                Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        this.suppressedNamesStack.clear();
        this.suppressedScopesStack.clear();
        this.methodMultiRefArrayVars = computeMultiRefArrayVars(ir);

        // 预先计算后支配树,用于在 BranchAnalyzer 注解缺失时
        // 作为 if-header 检测的回退方案,以提供正确的合并点.
        PostDominatorTree postDom = PostDominatorTree.compute(graph);

        List<BlockGroup> groups = BlockGrouper.groupAdjacentBlocks(sorted, graph, loopAnns);
        Set<BlockGroup> consumed = new HashSet<>();
        // 收集处理器块,以便跳过它们对应的组(这些组将被
        // wrapTryCatchBlocks 吸收到 try-finally 中).
        Set<BasicBlock> handlerBlocks = new HashSet<>();
        for (TryCatchInfo tci : tryCatchAnns) {
            BasicBlock hb = tci.handlerBlock();
            handlerBlocks.add(hb);
            // 沿 fallthrough 链追踪以收集所有处理器片段
            Set<BasicBlock> visited = new HashSet<>();
            Deque<BasicBlock> queue = new ArrayDeque<>();
            queue.add(hb);
            while (!queue.isEmpty()) {
                BasicBlock curr = queue.poll();
                if (!visited.add(curr)) {
                    continue;
                }
                handlerBlocks.add(curr);
                for (var edge : graph.outgoingOf(curr)) {
                    if (edge.kind() != EdgeKind.EXCEPTION
                            && edge.target() != graph.exitBlock()) {
                        // 仅收集完全由处理器路径支配的后继块.
                        // 若后继还有其他非处理器前驱(如 try 的正常路径),
                        // 它是共享的 follow 块,不是处理器片段.
                        BasicBlock succ = edge.target();
                        boolean allPredsAreHandlers = true;
                        for (var predEdge : graph.incomingOf(succ)) {
                            BasicBlock pred = predEdge.source();
                            if (!handlerBlocks.contains(pred)
                                    && !visited.contains(pred)) {
                                allPredsAreHandlers = false;
                                break;
                            }
                        }
                        if (allPredsAreHandlers) {
                            queue.add(succ);
                        }
                    }
                }
            }
        }
        // 拆分混入了处理器块和非处理器块的组.
        // 当 catch 处理器通过 FALL_THROUGH 连接到后续代码时,
        // isAdjacent 会将它们合并到同一组,导致处理器体语句在
        // try-catch 之外重复出现.拆分后处理器组会被跳过(大小=1且是处理器),
        // 而非处理器组正常处理.
        groups = BlockGrouper.splitMixedHandlerGroups(groups, handlerBlocks);
        currentHandlerBlocks = handlerBlocks;

        List<Statement> statements = new ArrayList<>();
        // 每条语句对应的组索引,供 wrapTryStatements 将 try 组区间映射到语句区间
        List<Integer> stmtGroupIdx = new ArrayList<>();

        // ── 全局变量内联预遍历 ─────────────────────────
        // 扫描所有组以找出恰好被使用一次的变量的 STORE→Variable→LOAD 链.
        // 该操作跨组边界工作(对 try-finally 模式至关重要:STORE 位于 try 体组,
        // 而 LOAD+RETURN 位于正常退出组).
        InlineAnalyzer.InlineAnalysis inline = InlineAnalyzer.analyze(groups, ir);
        currentVarStoreSource = inline.varStoreSource();
        currentStoresToSkip = inline.storesToSkip();
        globalVarUseCount = inline.varUseCount();
        phiReplacements = new HashMap<>();

        // 全局预遍历:跨组合并 NEW + INVOKE <init> 对(CondenseConstruction).
        // 某些情况下 NEW 指令位于一个 BlockGroup 而对应的 <init> 调用
        // 位于另一个 BlockGroup 中(例如 record 构造, sealed 类构造等).
        ConstructionMerger.MergeResult merged = ConstructionMerger.merge(groups, ir);
        currentNewToInit = merged.newToInit();
        currentInitToSkip = merged.initToSkip();
        deferredStores = merged.deferred();
        deferredStores.values().forEach(store -> registerSkippedInstruction(store.id()));

        for (int gi = 0; gi < groups.size(); gi++) {
            BlockGroup group = groups.get(gi);
            if (consumed.contains(group)) {
                continue;
            }
            consumed.add(group);

            // 纯处理器组(所有块都属于异常处理器体)被 TryTranslator 吸收到
            // catch/finally 中——必须在 if/loop/switch 注解检测之前跳过,
            // 否则带条件的 catch 体会被当作主流程 if 先翻译并消费分支块,
            // 导致 try 之后重复出现 catch 体片段.
            if (!group.blocks().isEmpty() && handlerBlocks.containsAll(group.blocks())) {
                continue;
            }

            // 查找匹配的注解——检查组内所有块而非仅 group.first(),
            // 因为 CFG 折叠可能已将注解头与前面的块合并.
            IfInfo ifInfo = findIfAnnotation(group, ifAnns);
            LoopInfo loopInfo = findLoopAnnotation(group, loopAnns);
            SwitchInfo switchInfo = findSwitchAnnotation(group, switchAnns);
            if (loopInfo != null && group.blocks().size() == 1
                    && LoopTranslator.resetTarget(this, loopInfo, graph) != null) {
                // 初始化入口另有回边时, 入口只发射声明, 真正的循环由紧邻的条件头发射.
                loopInfo = null;
            }

            // 回退方案:若无 IfInfo 注解,则尝试直接从 CFG 结构检测 if-header
            //(具有 2 个后继的条件块).使用后支配树计算正确的合并点.
            if (ifInfo == null) {
                ifInfo = IfTranslator.detectIfHeader(group, graph, ir, postDom);
            }

            // 当同时存在多种注解时,优先处理 switch.
            // 模式匹配 switch(typeSwitch) 会在 switch 头块中产生 CONDITION
            //(用于 when 守卫)和回边(用于 restart 循环).
            // 普通循环体内含 switch 时不能丢掉循环注解——循环优先,
            // 由循环体结构化递归翻译其中的 switch.
            if (switchInfo != null && loopInfo != null
                    && group.blocks().contains(loopInfo.header())
                    && !isTypeSwitchInfo(switchInfo, ir)) {
                switchInfo = null;
            }
            if (switchInfo != null) {
                if (ifInfo != null) {
                    ifInfo = null;
                }
                if (loopInfo != null) {
                    loopInfo = null;
                }
            } else if (loopInfo != null) {
                // 循环头块通常也是条件块(while 风格测试在顶部),
                // 未折叠循环(体内含 continue/break)会同时携带 IfInfo——
                // 循环注解优先,否则循环会被当作 if 吞噬体内代码.
                ifInfo = null;
            }

            Statement s;

            // if-else:构建包含 then 和 else 体的完整 IfStatement
            //(翻译逻辑见 IfTranslator.translateIf).
            if (ifInfo != null) {
                s = IfTranslator.translateIf(this, ifInfo, group, ir, groups, consumed, graph, postDom);
                if (s != null) {
                    applyGroupOffset(s, group);
                    addFlatStatement(statements, stmtGroupIdx, s, gi);
                }
                continue;
            }
            // 循环:将组包装为 LoopStatement(仅在存在有效循环体时)
            else if (loopInfo != null) {
                boolean typeSwitch = loopBodyContainsSwitch(loopInfo, switchAnns, ir);
                List<Statement> prefix = !typeSwitch && group.blocks().size() == 1 && group.first() == loopInfo.header()
                        ? LocalExit.beforeLoop(this, loopInfo, groups, consumed) : List.of();
                pushDeclaredScope();
                try {
                // typeSwitch 重启循环:循环体内包含 switch 块时,
                // 不包装为 Java 循环——这是模式匹配 switch 的重试机制.
                if (typeSwitch) {
                    s = translateGroup(group, ir);
                } else if (group.blocks().size() == 1 && loopInfo.body().size() == 1
                        && loopInfo.latches().contains(loopInfo.header())
                        && !loopInfo.header().instructions().isEmpty()
                        && LoopAnalyzer.isPureGotoBlock(loopInfo.header())) {
                    // 纯 goto 自环没有可发射的体语句, 但回边本身就是不可删除的无限循环.
                    var loop = new LoopStatement(LoopStatement.LoopKind.WHILE,
                            new LitExpr(true, JavaType.BOOLEAN), new BlockStatement(List.of()));
                    s = StatementUtils.trace(loop, ir, loopInfo.header().endOffset());
                } else if (group.blocks().size() == 1
                        && group.first() == loopInfo.header()) {
                    // 未折叠的循环(体内含 continue/break 内部分支):
                    // 折叠会扁平化体内分支,因此由结构化翻译递归处理循环体.
                    boolean infiniteWhileHeader = LoopTranslator.headerContainsBodyStatements(this, group, ir);
                    Statement body = LoopTranslator.translateLoopBodyStructured(this, loopInfo, groups, ir,
                            consumed, graph, postDom);
                    if (body != null && !StatementUtils.isEmptyBlock(body)) {
                        Expression loopCond = infiniteWhileHeader
                                ? new LitExpr(true, JavaType.BOOLEAN)
                                : extractCondition(group, ir);
                        s = LoopTranslator.wrapLoopStatement(this, loopInfo, body, loopCond,
                                !infiniteWhileHeader);
                        // 循环正常退出(条件不成立)通向的返回块若已被体内分支消费
                        // (复用同一出口),循环后缺 return(如 indexOf 的
                        // while(i>=0){...} 后缺 return ~end)——补发.
                        // while(true) 的循环条件恒真,头的退出分支实为循环体内
                        // 的 if-return(已消费进循环体),不得再补发到循环之后.
                        if (!infiniteWhileHeader) {
                            Statement followRet = LoopTranslator.loopFollowReturn(
                                    this, loopInfo, ir, groups, consumed, graph);
                            if (followRet != null) {
                                s = new BlockStatement(List.of(s, followRet));
                            }
                        }
                    } else {
                        // 空循环体:不可归约分裂后头块含体(do-while 形态,如
                        // D: r++; if(x>0) → C' 回边,D 既含体又含条件).用头的
                        // 非条件语句作循环体,按 do-while 包装——否则循环被
                        // 退化为普通顺序语句,静默丢失循环语义.
                        List<Statement> headerBody = translateHeaderNonCondition(group, ir);
                        if (!headerBody.isEmpty()) {
                            Expression cond = AstCleanup.simplifyCondition(
                                    extractCondition(group, ir));
                            s = new LoopStatement(LoopStatement.LoopKind.DO_WHILE,
                                    cond != null ? cond : new VarExpr("true"),
                                    StatementUtils.blockOf(headerBody));
                            StatementUtils.branch(s, ir, loopInfo.header());
                        } else if (hasConditionUpdate(loopInfo.header(), ir)) {
                            s = emptyTestLoop(loopInfo, ir);
                        } else {
                            s = translateGroup(group, ir);
                        }
                    }
                } else {
                    // 仅处理器的"循环"(来自自引用异常边):
                    // 翻译时不包装,以便 stripDuplicatedFinally 可以后续将其吸收到 finally 块中.
                    boolean isHandlerLoop = handlerBlocks.containsAll(group.blocks());
                    s = translateGroup(group, ir);
                    if (!isHandlerLoop && (s == null || StatementUtils.isEmptyBlock(s))
                            && hasConditionUpdate(loopInfo.header(), ir)) {
                        s = emptyTestLoop(loopInfo, ir);
                    } else if (s != null && !StatementUtils.isEmptyBlock(s) && !isHandlerLoop) {
                        s = LoopTranslator.wrapLoopStatement(this, loopInfo, s, extractCondition(group, ir));
                        // 循环正常退出 return 补发(同 translateLoopBodyStructured 路径)
                        Statement followRet = LoopTranslator.loopFollowReturn(
                                this, loopInfo, ir, groups, consumed, graph);
                        if (followRet != null) {
                            s = new BlockStatement(List.of(s, followRet));
                        }
                    }
                }
                } finally {
                    popDeclaredScope();
                }
                s = LocalExit.prepend(prefix, s);
            }
            // switch
            else if (switchInfo != null) {
                s = SwitchTranslator.buildSwitch(this, switchInfo, group, ir, groups, consumed, graph);
                applyGroupOffset(s, group);
            }
            // 普通顺序块
            else {
                s = translateGroup(group, ir);
            }

            if (s != null) {
                applyGroupOffset(s, group);
                addFlatStatement(statements, stmtGroupIdx, s, gi);
            }
        }
        // 后处理:将孤立的 ExpressionStatement 转换为 ReturnStatement.
        // 当非 void 表达式成为孤立(未被消费)时,将其包装为 return.
        // 跳过 void 表达式(例如孤立的 lock.unlock() 调用).
        if (!statements.isEmpty() && ir.method().returnType() != null
                && ir.method().returnType().kind() != TypeKind.VOID) {
            // 方法已有显式 return 时,裸表达式语句是被丢弃的调用
            //(如 sb.append(...) 链式结果被 pop),不是应转 return 的孤立值——
            // 否则 try 体/尾部的 StringBuilder 调用会被误转成 return,
            // 返回类型错且 try-catch 内容丢失(GenericCast/EnumSwitch).
            boolean hasExplicitReturn = statements.stream()
                    .anyMatch(s -> s instanceof com.bingbaihanji.bdec.ast.stmt.ReturnStatement);
            if (!hasExplicitReturn) {
                for (int i = statements.size() - 1; i >= 0; i--) {
                    Statement s = statements.get(i);
                    if (s instanceof ExpressionStatement es
                            && es.expression() != null
                            && !StatementUtils.isIgnorableExpr(es.expression())
                            && !StatementUtils.isVoidExpr(es.expression())
                            && !StatementUtils.isAssignExpr(es.expression())) {
                        statements.set(i, Statement.inheritSourceOffset(es,
                                new ReturnStatement(es.expression())));
                        break;
                    }
                    if (s instanceof BlockStatement bs && !bs.statements().isEmpty()) {
                        Statement last = bs.statements().get(bs.statements().size() - 1);
                        if (last instanceof ExpressionStatement es
                                && es.expression() != null
                                && !StatementUtils.isIgnorableExpr(es.expression())
                                && !StatementUtils.isVoidExpr(es.expression())
                                && !StatementUtils.isAssignExpr(es.expression())) {
                            List<Statement> newStmts = new ArrayList<>(bs.statements());
                            newStmts.set(newStmts.size() - 1,
                                    Statement.inheritSourceOffset(es,
                                            new ReturnStatement(es.expression())));
                            statements.set(i, new BlockStatement(newStmts));
                            // 不 break——前面可能还有需要包装的孤立表达式
                        }
                    }
                    // 跳过已处理的 ReturnStatement 或空块,继续向前扫描
                    if (s instanceof ReturnStatement || s instanceof BlockStatement) {
                        continue;
                    }
                    break;
                }
            }
        }

        // 后处理:非 void 方法以可正常退出的循环结尾但缺 return 时补发.
        // 循环正常退出与体内退出同值(如 indexOf 的 while(i>=0){...return ~end}
        // 循环后缺 return ~end)——复用循环体内首个 return 值.
        // while(true)/do-while(true) 不可正常退出,补发会造成不可达代码.
        if (ir.method().returnType() != null
                && ir.method().returnType().kind() != TypeKind.VOID
                && !statements.isEmpty()) {
            Statement tail = statements.get(statements.size() - 1);
            while (tail instanceof BlockStatement bs && !bs.statements().isEmpty()) {
                tail = bs.statements().get(bs.statements().size() - 1);
            }
            if (tail instanceof LoopStatement ls && loopCanExitNormally(ls)) {
                ReturnStatement ret = findLoopReturnValue(ls.body());
                if (ret != null && ret.value() != null) {
                    List<Statement> withRet = new ArrayList<>(statements);
                    withRet.add(ret.derived(new ReturnStatement(ret.value())));
                    statements = withRet;
                }
            }
        }

        // 后处理:根据注解将语句组包装为 try-catch 结构.
        // 过滤掉可能从重写器或结构化边角情况泄露的 null 语句,
        // null 条目会导致下游 NPE.
        statements = statements.stream()
                .filter(Objects::nonNull)
                .toList();

        // 有 try 区域时不可展开单 BlockStatement:stmtGroupIdx 只映射了外层块,
        // 展开后内部语句与组索引错位,多语句 try 体只包第一句(MultiCatch 缺陷).
        // 无 try 区域时避免双重包装.
        BlockStatement root;
        if (tryCatchAnns.isEmpty() && statements.size() == 1
                && statements.getFirst() instanceof BlockStatement bs) {
            root = bs;
        } else {
            root = new BlockStatement(statements);
        }
        root = TryTranslator.wrapTryCatchBlocks(this, root, stmtGroupIdx, groups, tryCatchAnns, ir);
        // 后处理:移除泄漏到 try-catch 外部的重复 catch 体语句
        root = AstCleanup.stripLeakedCatchStmts(root);
        // 后处理:展开顶层 BlockStatement 容器(BlockReducer 用 BlockStatement
        // 作为语句列表容器而非源码块作用域),避免组内局部变量因多余花括号
        // 对外层不可见(引用未声明变量/重复声明).
        root = flattenNestedBlocks(root) instanceof BlockStatement fb ? fb : root;
        return root;
    }

    /** 递归展开 BlockStatement 中直接嵌套的 BlockStatement 容器. */
    private static Statement flattenNestedBlocks(Statement s) {
        if (s == null) {
            return null;
        }
        if (s instanceof BlockStatement bs) {
            List<Statement> out = new ArrayList<>();
            for (Statement c : bs.statements()) {
                Statement fc = flattenNestedBlocks(c);
                if (fc instanceof BlockStatement fbs) {
                    out.addAll(fbs.statements());
                } else if (fc != null) {
                    out.add(fc);
                }
            }
            return new BlockStatement(out);
        }
        if (s instanceof IfStatement i) {
            Statement then = flattenNestedBlocks(i.thenBranch());
            Statement els = i.elseBranch() != null ? flattenNestedBlocks(i.elseBranch()) : null;
            return Statement.inheritSourceOffset(i, new IfStatement(i.condition(), then, els));
        }
        if (s instanceof LoopStatement l) {
            Statement body = flattenNestedBlocks(l.body());
            if (l.loopKind() == LoopStatement.LoopKind.FOR_EACH) {
                return Statement.inheritSourceOffset(l, new LoopStatement(l.loopKind(),
                        l.forEachVar(), l.condition(), body, l.forEachVarType()));
            }
            if (l.initExpr() != null || l.incrExpr() != null) {
                return Statement.inheritSourceOffset(l, new LoopStatement(l.loopKind(),
                        l.initExpr(), l.condition(), l.incrExpr(), body));
            }
            return Statement.inheritSourceOffset(l, new LoopStatement(l.loopKind(), l.condition(), body));
        }
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.TryStatement t) {
            List<com.bingbaihanji.bdec.ast.stmt.TryStatement.CatchClause> catches = new ArrayList<>();
            for (var cc : t.catchClauses()) {
                catches.add(cc.withBody(flattenNestedBlocks(cc.body())));
            }
            return Statement.inheritSourceOffset(t, t.rebuild(
                    flattenNestedBlocks(t.tryBody()), catches,
                    t.finallyBody() != null ? flattenNestedBlocks(t.finallyBody()) : null,
                    t.resources()));
        }
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement sync) {
            return Statement.inheritSourceOffset(sync, new com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement(
                    sync.monitorObject(), flattenNestedBlocks(sync.body())));
        }
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.SwitchStatement sw) {
            List<com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup> cases = new ArrayList<>();
            for (var cg : sw.cases()) {
                List<Statement> body = new ArrayList<>();
                for (Statement cs : cg.body()) {
                    Statement fc = flattenNestedBlocks(cs);
                    if (fc != null) {
                        // 保留 case 体内的 BlockStatement 作用域包装
                        //(SwitchTranslator.scopeCaseBody 为同名局部变量加的块),
                        // 不再展开到 case 顶层,避免不同 case 的同名声明互相冲突.
                        body.add(fc);
                    }
                }
                cases.add(new com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup(
                        cg.labels(), body, cg.isDefault()));
            }
            return Statement.inheritSourceOffset(sw, new com.bingbaihanji.bdec.ast.stmt.SwitchStatement(
                    sw.discriminant(), cases, sw.isExpression()));
        }
        return s;
    }

    /**
     * 检查循环体内是否包含类型模式 switch(typeSwitch 重启循环).
     * 普通循环体内含 switch(如 while 中 switch 语句)不应误判为重启循环.
     */
    private boolean loopBodyContainsSwitch(LoopInfo loop, Map<BasicBlock, SwitchInfo> switchAnns,
                                           LinearIr ir) {
        for (BasicBlock b : loop.body()) {
            SwitchInfo si = switchAnns.get(b);
            if (si != null && isTypeSwitchInfo(si, ir)) {
                return true;
            }
        }
        return false;
    }

    /** switch 判别式是否来自 typeSwitch/enumSwitch 引导方法的 INDY 结果. */
    private boolean isTypeSwitchInfo(SwitchInfo sw, LinearIr ir) {
        if (sw == null || sw.header() == null) {
            return false;
        }
        for (IrInstruction insn : ir.instructionsOf(sw.header())) {
            if (insn.opcode() == IrOpcode.SWITCH && !insn.operands().isEmpty()) {
                Value op = insn.operands().getFirst();
                if (op instanceof InstructionRef ref) {
                    IrInstruction def = ref.instruction();
                    if (def.opcode() == IrOpcode.INVOKE
                            && def.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.INDY)
                            && ("typeSwitch".equals(def.nameHint())
                            || "enumSwitch".equals(def.nameHint()))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private IfInfo findIfAnnotation(BlockGroup group, Map<BasicBlock, IfInfo> ifAnns) {
        for (BasicBlock b : group.blocks()) {
            if (ifAnns.containsKey(b)) {
                return ifAnns.get(b);
            }
        }
        return null;
    }

    private LoopInfo findLoopAnnotation(BlockGroup group, Map<BasicBlock, LoopInfo> loopAnns) {
        for (BasicBlock b : group.blocks()) {
            if (loopAnns.containsKey(b)) {
                return loopAnns.get(b);
            }
        }
        return null;
    }

    private SwitchInfo findSwitchAnnotation(BlockGroup group, Map<BasicBlock, SwitchInfo> switchAnns) {
        for (BasicBlock b : group.blocks()) {
            if (switchAnns.containsKey(b)) {
                return switchAnns.get(b);
            }
        }
        return null;
    }

    /**
     * 渲染指令偏移量目标(0x43 instanceof / 0x44 new / 0x47 cast)
     * 的 JSR-308 类型注解,按类型路径分组为渲染行映射.
     * target_info 为 [offset],与字节码偏移对齐.
     */
    @Override
    public java.util.Map<java.util.List<com.bingbaihanji.bdec.bytecode.model.TypePathElement>,
            List<String>> renderOffsetTypeAnnotations(int targetType, int offset) {
        if (currentIr == null || currentIr.method() == null) {
            return java.util.Map.of();
        }
        var entries = currentIr.method().lookupOffsetTypeAnnotations(
                targetType, offset);
        if (entries.isEmpty()) {
            return java.util.Map.of();
        }
        return com.bingbaihanji.bdec.ast.AnnotationRenderer.groupByTypePath(entries);
    }

    /**
     * NEW_ARRAY 表达式起始偏移:指令与其操作数树的最小 sourceOffset.
     *
     * <p>javac 对数组创建的 NEW 注解偏移指向表达式起始而非 newarray 指令
     * (如 {@code new @A int[n]} 的 NEW 注解 offset=iload 的偏移,newarray 在其后).
     * 对象创建则指向 new 指令本身,不受影响.</p>
     */
    @Override
    public int arrayExprStartOffset(IrInstruction insn) {
        int min = insn.sourceOffset();
        for (Value op : insn.operands()) {
            if (op instanceof InstructionRef ref) {
                min = Math.min(min, arrayExprStartOffset(ref.instruction()));
            }
        }
        return min;
    }

    /** 检查变量名是否已在当前作用域(或任何父作用域)中声明,
     *  并标记为已声明.
     *
     *  <p>Java 作用域规则(JLS 6.4):局部变量不可遮蔽外层作用域的同名变量.
     *  因此必须检查整个作用域栈——仅检查栈顶会把外层已声明的变量
     *  在分支/循环体内重复声明为 "Type name = value;"(如 while 体内的
     *  {@code int i = 0;} 与外层声明冲突).兄弟分支的独立声明不受影响:
     *  分支作用域在翻译后弹出,彼此不可见.</p> */
    /**
     * 计算整个方法范围内"被消费"的指令 ID 集合.
     *
     * <p>相比逐组统计,这里跨基本块扫描全部 IR:被其他块中的指令
     * (如汇合点的 PHI)引用的分支结果不会被误判为孤立表达式而重复发射.
     * LOAD 指令的结果变量直接流经操作数栈(操作数持有 Variable 而非
     * InstructionRef),因此按变量汇总所有 LOAD,变量被任意非 LOAD 指令
     * 读取时将其全部 LOAD 标记为已消费.</p>
     *
     * @param ir 当前方法的线性 IR
     * @return 已消费指令 ID 集合
     */
    private static Set<Integer> computeMethodConsumed(LinearIr ir) {
        Set<Integer> consumed = new HashSet<>();
        Map<Variable, List<Integer>> loadIdsByVar = new HashMap<>();
        for (IrInstruction insn : ir.instructions()) {
            if (insn.opcode() == IrOpcode.LOAD && !insn.operands().isEmpty()
                    && insn.operands().getFirst() instanceof Variable v) {
                loadIdsByVar.computeIfAbsent(v, k -> new ArrayList<>()).add(insn.id());
            }
        }
        for (IrInstruction insn : ir.instructions()) {
            if (insn.opcode() == IrOpcode.LOAD) {
                continue;
            }
            List<Value> ops = insn.operands();
            for (int i = 0; i < ops.size(); i++) {
                Value op = ops.get(i);
                if (op instanceof InstructionRef ref) {
                    consumed.add(ref.instruction().id());
                } else if (op instanceof Variable v) {
                    // 写目标不是读取:STORE 第 0 个操作数是目标变量,
                    // INC 第 1 个操作数是新版本写变量.
                    if (insn.opcode() == IrOpcode.STORE && i == 0) {
                        continue;
                    }
                    if (insn.opcode() == IrOpcode.INC && i == 1) {
                        continue;
                    }
                    List<Integer> loadIds = loadIdsByVar.get(v);
                    if (loadIds != null) {
                        consumed.addAll(loadIds);
                    }
                }
            }
        }
        return consumed;
    }

    /** 方法级统计被多次引用的 NEW_ARRAY(跨组/跨分支),按指令出现顺序分配 tmpN. */
    private static Map<Integer, String> computeMultiRefArrayVars(LinearIr ir) {
        Map<Integer, Integer> counts = new LinkedHashMap<>();
        for (IrInstruction insn : ir.instructions()) {
            for (Value op : insn.operands()) {
                if (op instanceof InstructionRef ref
                        && ref.instruction().opcode() == IrOpcode.NEW_ARRAY) {
                    counts.merge(ref.instruction().id(), 1, Integer::sum);
                }
            }
        }
        Map<Integer, String> names = new LinkedHashMap<>();
        for (IrInstruction insn : ir.instructions()) {
            if (insn.opcode() == IrOpcode.NEW_ARRAY
                    && counts.getOrDefault(insn.id(), 0) > 1) {
                names.put(insn.id(), "tmp" + names.size());
            }
        }
        return names;
    }

    /** 只预分配名称. 数组分配可能抛出异常, 必须在原指令位置执行, 不能提升到组首. */
    private void emitArrayDeclaration(IrInstruction insn, LinearIr ir, List<Statement> statements) {
        String name = currentMultiRefArrayVar.get(insn.id());
        if (name != null) {
            var declaration = new com.bingbaihanji.bdec.ast.stmt.VariableDeclaration(
                    insn.resultType(), name, exprTranslator.translateExpr(insn));
            declaration.setSourceOffset(insn.sourceOffset());
            statements.add(StatementUtils.trace(declaration, ir, insn.sourceOffset()));
        }
    }

    /** 检查变量名是否已在当前作用域(或任何父作用域)中声明,
     *  并标记为已声明.
     *
     *  <p>Java 作用域规则(JLS 6.4):局部变量不可遮蔽外层作用域的同名变量.
     *  因此必须检查整个作用域栈——仅检查栈顶会把外层已声明的变量
     *  在分支/循环体内重复声明为 "Type name = value;"(如 while 体内的
     *  {@code int i = 0;} 与外层声明冲突).兄弟分支的独立声明不受影响:
     *  分支作用域在翻译后弹出,彼此不可见.</p> */
    @Override
    public boolean tryDeclareVar(String name) {
        for (Set<String> scope : declaredVarNameStack) {
            if (scope != null && scope.contains(name)) {
                // handler 独立翻译期间,忽略 try 体翻译遗留在外层作用域的同名声明,
                // 允许 handler(如 finally 中与 try 副本同名的局部变量)重新声明.
                if (suppressedOuterNames.contains(name)
                        && suppressedOuterScopes.contains(scope)) {
                    continue;
                }
                return false;
            }
        }
        Set<String> currentScope = declaredVarNameStack.peek();
        if (currentScope == null) {
            return false;
        }
        return currentScope.add(name);
    }

    /** 进入 handler/finally 独立声明作用域:压入新作用域并临时忽略外层指定名字. */
    void beginIsolatedHandlerScope(Set<String> namesToSuppress) {
        suppressedNamesStack.push(suppressedOuterNames);
        suppressedScopesStack.push(suppressedOuterScopes);
        suppressedOuterNames = namesToSuppress != null
                ? new HashSet<>(namesToSuppress) : Set.of();
        suppressedOuterScopes =
                Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Set<String> scope : declaredVarNameStack) {
            if (scope != null) {
                suppressedOuterScopes.add(scope);
            }
        }
        declaredVarNameStack.push(new HashSet<>());
    }

    /** 退出 handler/finally 独立声明作用域. */
    void endIsolatedHandlerScope() {
        if (!declaredVarNameStack.isEmpty()) {
            declaredVarNameStack.pop();
        }
        suppressedOuterNames = suppressedNamesStack.isEmpty()
                ? Set.of() : suppressedNamesStack.pop();
        suppressedOuterScopes = suppressedScopesStack.isEmpty()
                ? Collections.newSetFromMap(new java.util.IdentityHashMap<>())
                : suppressedScopesStack.pop();
    }

    /** 按支配树先序遍历排序基本块.
     *  子节点按字节码起始偏移排序(而非 HashMap 的任意顺序),
     *  确保语句按字节码顺序输出——例如 try 体之后紧跟其
     *  正常退出块(finally 副本),而非被其他子树穿插. */
    private List<BasicBlock> dominatorTreeOrder(ControlFlowGraph graph) {
        DominatorTree dom = graph.dominatorTree();
        List<BasicBlock> result = new ArrayList<>();
        Set<BasicBlock> visited = new HashSet<>();
        Deque<BasicBlock> stack = new ArrayDeque<>();
        stack.push(graph.entryBlock());
        while (!stack.isEmpty()) {
            BasicBlock b = stack.pop();
            if (!visited.add(b)) {
                continue;
            }
            if (b != graph.entryBlock() && b != graph.exitBlock()
                    && !b.instructions().isEmpty()) {
                result.add(b);
            }
            // 按字节码偏移排序子节点,逆序压栈使偏移最小的最先处理
            List<BasicBlock> children = new ArrayList<>(dom.children(b));
            children.sort(java.util.Comparator.comparingInt(BasicBlock::startOffset));
            for (int i = children.size() - 1; i >= 0; i--) {
                stack.push(children.get(i));
            }
        }
        return result;
    }

    /**
     * 翻译 if-header 组中非条件的,有副作用的语句.
     * 这些指令在条件检查之前执行,应在输出中出现在 IfStatement 之前.
     */
    @Override
    public List<Statement> translateHeaderNonCondition(BlockGroup group, LinearIr ir) {
        List<IrInstruction> allInsns = group.allIrInstructions(ir);
        if (allInsns.isEmpty()) {
            return List.of();
        }

        // 已消费集合按整个方法范围计算(跨块引用同样视为已消费)
        Set<Integer> consumed = computeMethodConsumed(ir);

        // 同时构建本组的 varStoreSource 用于内联
        Map<Variable, Value> varStoreSource = new HashMap<>(currentVarStoreSource);
        Set<Integer> storesToSkip = new HashSet<>(currentStoresToSkip);
        for (IrInstruction insn : allInsns) {
            if (insn.opcode() == IrOpcode.STORE && insn.operands().size() >= 2
                    && insn.operands().get(0) instanceof Variable v
                    && !varStoreSource.containsKey(v)) {
                // 带 JSR-308 类型注解的变量不可内联——内联会连同注解
                // 一起丢弃(如 @A String x = "hi" 被折叠成 println("hi"))
                if (v.typeAnnotations() != null && !v.typeAnnotations().isEmpty()) {
                    continue;
                }
                Value source = insn.operands().get(1);
                // 跳过合成异常占位符的 STORE(不参与内联)
                if (source instanceof Variable sv && sv.slot() < 0) {
                    continue;
                }
                int loadCount = 0;
                for (IrInstruction other : allInsns) {
                    if (other.opcode() == IrOpcode.LOAD && !other.operands().isEmpty()
                            && other.operands().getFirst() instanceof Variable lv
                            && lv.slot() == v.slot() && lv.version() == v.version()) {
                        loadCount++;
                    }
                }
                if (loadCount == 1 && StatementUtils.isSimpleValue(source)
                        && globalVarUseCount.getOrDefault(v, 0) == 1
                        && !InlineAnalyzer.isIncRead(allInsns, v)) {
                    for (IrInstruction other : allInsns) {
                        if (other.opcode() == IrOpcode.LOAD && !other.operands().isEmpty()
                                && other.operands().getFirst() instanceof Variable lv
                                && lv.slot() == v.slot() && lv.version() == v.version()) {
                            if (consumed.contains(other.id())) {
                                varStoreSource.put(v, source);
                                storesToSkip.add(insn.id());
                            }
                            break;
                        }
                    }
                }
            }
        }

        // 替换为本地映射
        Map<Variable, Value> prevVarStore = currentVarStoreSource;
        Set<Integer> prevStoreSkip = currentStoresToSkip;
        Map<Integer, String> prevMultiRefArray = currentMultiRefArrayVar;
        currentVarStoreSource = Collections.unmodifiableMap(varStoreSource);
        currentStoresToSkip = Set.copyOf(storesToSkip);
        try {
            List<Statement> stmts = new ArrayList<>();
            currentMultiRefArrayVar = methodMultiRefArrayVars;
            for (IrInstruction insn : allInsns) {
                if (insn.opcode() == IrOpcode.NEW_ARRAY) {
                    emitArrayDeclaration(insn, ir, stmts);
                }
                if (deferredStores.containsKey(insn.id())) {
                    emitDeferred(insn, ir, stmts);
                    continue;
                }
                if (isSkippedInstruction(insn.id())) {
                    continue;
                }
                // 跳过 CONDITION——它由 extractCondition() 单独提取
                if (insn.opcode() == IrOpcode.CONDITION) {
                    continue;
                }
                if (currentInitToSkip.contains(insn.id())) {
                    continue;
                }
                if (currentStoresToSkip.contains(insn.id())) {
                    continue;
                }
                if (StatementUtils.isStatementRoot(insn)) {
                    Statement s = StatementUtils.trace(exprTranslator.translateStmt(insn), ir, insn.sourceOffset());
                    if (s != null) {
                        stmts.add(s);
                    }
                } else if (!consumed.contains(insn.id()) && insn.resultValue() != null) {
                    Expression e = exprTranslator.translateExpr(insn);
                    if (e != null && !StatementUtils.isIgnorableExpr(e)) {
                        stmts.add(StatementUtils.trace(new ExpressionStatement(e), ir, insn.sourceOffset()));
                    }
                }
            }
            return stmts;
        } finally {
            currentVarStoreSource = prevVarStore;
            currentStoresToSkip = prevStoreSkip;
            currentMultiRefArrayVar = prevMultiRefArray;
        }
    }

    // 空循环体不能吞掉条件的副作用.
    private boolean hasConditionUpdate(BasicBlock header, LinearIr ir) {
        return ir.instructionsOf(header).stream()
                .anyMatch(i -> i.opcode() == IrOpcode.INC && isSkippedInstruction(i.id()));
    }

    // 自环跳转为继续条件, 跳向循环外的测试为退出条件.
    private Statement emptyTestLoop(LoopInfo loop, LinearIr ir) {
        var condition = extractConditionFromHeader(loop.header(), ir);
        if (!loop.latches().contains(loop.header())) {
            condition = AstCleanup.negateCond(condition);
        }
        return StatementUtils.branch(new LoopStatement(LoopStatement.LoopKind.WHILE,
                AstCleanup.simplifyCondition(condition), new BlockStatement(List.of())), ir, loop.header());
    }

    /** 从组的 CONDITION IR 指令中提取条件表达式 */
    @Override
    public Expression extractCondition(BlockGroup group, LinearIr ir) {
        List<IrInstruction> all = group.allIrInstructions(ir);
        for (IrInstruction insn : all) {
            if (insn.opcode() == IrOpcode.CONDITION) {
                return exprTranslator.translateExpr(insn);
            }
        }
        return null;
    }

    /** 从 IfInfo 头部块直接提取条件(处理 CFG 块与 IR 块编号不匹配). */
    @Override
    public Expression extractConditionFromHeader(BasicBlock header, LinearIr ir) {
        for (IrInstruction insn : ir.instructionsOf(header)) {
            if (insn.opcode() == IrOpcode.CONDITION) {
                return exprTranslator.translateExpr(insn);
            }
        }
        return null;
    }

    /** 扫描所有组和全部 IR 指令以查找最靠前的 CONDITION.
     *  组内查找和全局 IR 扫描一起执行,确保找到最早的条件指令. */
    @Override
    public Expression extractConditionFromAllGroups(List<BlockGroup> groups, LinearIr ir) {
        IrInstruction best = null;
        // 从所有组中扫描
        for (BlockGroup g : groups) {
            for (IrInstruction insn : g.allIrInstructions(ir)) {
                if (insn.opcode() == IrOpcode.CONDITION) {
                    if (best == null || insn.sourceOffset() < best.sourceOffset()) {
                        best = insn;
                    }
                }
            }
        }
        // 直接从全部 IR 指令扫描(捕获未被包含在任何组中的 CONDITION)
        for (IrInstruction insn : ir.instructions()) {
            if (insn.opcode() == IrOpcode.CONDITION) {
                if (best == null || insn.sourceOffset() < best.sourceOffset()) {
                    best = insn;
                }
            }
        }
        return best != null ? exprTranslator.translateExpr(best) : null;
    }

    // 在构造调用处输出声明, 同时保留暂存指令和初始化调用的真实来源.
    private void emitDeferred(IrInstruction init, LinearIr ir, List<Statement> statements) {
        var store = deferredStores.get(init.id());
        var statement = exprTranslator.translateStmt(store);
        if (statement != null) {
            statement.setSourceOffset(init.sourceOffset());
            var origins = new ArrayList<>(StatementUtils.origins(ir, init.sourceOffset()));
            origins.addAll(StatementUtils.origins(ir, store.sourceOffset()));
            statement.setOrigins(origins);
            statements.add(statement);
        }
    }

    /**
     * 将块组翻译为语句树.
     *
     * <p>仅输出有副作用的指令(语句).中间值指令(LOAD,BINARY 等)被跳过——
     * 它们通过递归的 {@link #valueToExpr} 解析参与表达式树的构建.
     */
    @Override
    public Statement translateGroup(BlockGroup group, LinearIr ir) {
        List<IrInstruction> allInsns = group.allIrInstructions(ir);
        if (allInsns.isEmpty()) {
            return null;
        }

        // 已消费集合按整个方法范围计算:跨块(如汇合点 PHI)引用的
        // 分支结果不会被误当作孤立表达式发射;同一变量多次 LOAD 也不会
        // 因单值映射覆盖而遗漏.
        Set<Integer> consumed = computeMethodConsumed(ir);

        // 用逐组发现的结果扩充全局 var→value 内联映射.
        // 从全局映射开始(在 reduce() 中构建),并添加逐组条目.
        Map<Variable, Value> varStoreSource = new HashMap<>(currentVarStoreSource);
        Set<Integer> storableToSkip = new HashSet<>(currentStoresToSkip);
        for (IrInstruction insn : allInsns) {
            if (insn.opcode() == IrOpcode.STORE && insn.operands().size() >= 2
                    && insn.operands().get(0) instanceof Variable v
                    && !varStoreSource.containsKey(v)) {
                // 带 JSR-308 类型注解的变量不可内联——内联会连同注解
                // 一起丢弃(如 @A String x = "hi" 被折叠成 println("hi"))
                if (v.typeAnnotations() != null && !v.typeAnnotations().isEmpty()) {
                    continue;
                }
                Value source = insn.operands().get(1);
                // 跳过合成异常占位符的 STORE(不参与内联)
                if (source instanceof Variable sv && sv.slot() < 0) {
                    continue;
                }
                // 统计此组的 STORE 结果变量被加载的次数
                int loadCount = 0;
                for (IrInstruction other : allInsns) {
                    if (other.opcode() == IrOpcode.LOAD && !other.operands().isEmpty()
                            && other.operands().getFirst() instanceof Variable lv
                            && lv.slot() == v.slot() && lv.version() == v.version()) {
                        loadCount++;
                    }
                }
                if (loadCount == 1 && StatementUtils.isSimpleValue(source)
                        && globalVarUseCount.getOrDefault(v, 0) == 1
                        && !InlineAnalyzer.isIncRead(allInsns, v)) {
                    // 检查唯一的 LOAD 是否被消费
                    for (IrInstruction other : allInsns) {
                        if (other.opcode() == IrOpcode.LOAD && !other.operands().isEmpty()
                                && other.operands().getFirst() instanceof Variable lv
                                && lv.slot() == v.slot() && lv.version() == v.version()) {
                            if (consumed.contains(other.id())) {
                                if (!InlineAnalyzer.storeDominatesLoad(insn, v, other.id(), ir)) {
                                    break; // 合并点:不内联
                                }
                                varStoreSource.put(v, source);
                                storableToSkip.add(insn.id());
                            }
                            break;
                        }
                    }
                }
            }
        }
        currentVarStoreSource = Collections.unmodifiableMap(varStoreSource);
        currentStoresToSkip = Set.copyOf(storableToSkip);

        // 预遍历:合并 NEW + INVOKE <init> 对(CondenseConstruction 模式)
        // 在全局预遍历结果的基础上添加本组内发现的合并对
        for (IrInstruction insn : allInsns) {
            if (insn.opcode() == IrOpcode.INVOKE && insn.hasTag(
                    com.bingbaihanji.bdec.semantic.SemanticTag.CONSTRUCTOR_DELEGATION)
                    && !insn.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.THIS_CONSTRUCTOR)
                    && !insn.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.SUPER_CONSTRUCTOR)) {
                if (!insn.operands().isEmpty() && insn.operands().getFirst() instanceof InstructionRef ref) {
                    IrInstruction def = ref.instruction();
                    if (def.opcode() == IrOpcode.NEW && consumed.contains(def.id())
                            && !currentInitToSkip.contains(insn.id())) {
                        currentNewToInit.computeIfAbsent(def.id(), k -> new ArrayList<>()).add(insn);
                        currentInitToSkip.add(insn.id());
                    }
                }
            }
        }

        // 跨组使用同一组数组临时变量名.
        Map<Integer, String> prevMultiRefArray = currentMultiRefArrayVar;
        List<Statement> stmts = new ArrayList<>();
        currentMultiRefArrayVar = methodMultiRefArrayVars;
        for (IrInstruction insn : allInsns) {
            if (insn.opcode() == IrOpcode.NEW_ARRAY) {
                emitArrayDeclaration(insn, ir, stmts);
            }
            if (deferredStores.containsKey(insn.id())) {
                emitDeferred(insn, ir, stmts);
                continue;
            }
            // 跳过条件——它们由 reduce() 中的 IfStatement/LoopStatement 包装器
            // 通过 extractCondition() 提取.如果条件块没有匹配的注解,
            // 则生成注释占位符以免控制流被静默丢失.
            if (insn.opcode() == IrOpcode.CONDITION) {
                // CONDITION 指令由 reduce() 中的 IfStatement/LoopStatement 包装器
                // 通过 extractCondition() 提取.在此处静默跳过——
                // 条件块总是在组级别进行结构化.
                continue;
            }

            // 跳过合成的 $assertionsDisabled 字段存储——这些是 JVM 断言伪影,
            // 在源码中并不存在.
            if (insn.opcode() == IrOpcode.FIELD_STORE
                    && "$assertionsDisabled".equals(insn.nameHint())) {
                continue;
            }

            // this$X 字段现在保留在输出中,其存储操作也需保留

            // 跳过对 java.lang.Object 的隐式 super() 调用.
            // 在字节码中每个构造函数都以 INVOKESPECIAL Object.<init>() 开始,
            // 但 Java 源码并不会显式写出.
            if (insn.opcode() == IrOpcode.INVOKE
                    && insn.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.SUPER_CONSTRUCTOR)) {
                // 检查声明类是否为 java/lang/Object(即隐式 super 调用)
                String declaringClass = null;
                for (var ann : insn.annotations()) {
                    if (ann.is(com.bingbaihanji.bdec.semantic.SemanticTag.DECLARING_CLASS)) {
                        declaringClass = ann.getString(
                                com.bingbaihanji.bdec.semantic.SemanticAnnotation.KEY_DECLARING_CLASS);
                    }
                }
                if ("java/lang/Object".equals(declaringClass)) {
                    continue; // 跳过隐式 super()——在 Java 源码中不出现
                }
            }

            // 跳过已合并到 NEW 中的 INIT 调用
            if (currentInitToSkip.contains(insn.id())) {
                continue;
            }

            // 跳过已被内联的 STORE 指令
            if (currentStoresToSkip.contains(insn.id())) {
                continue;
            }

            // 跳过 switch 表达式 follow 的 STORE/RETURN←PHI(值已由 case 体解析)
            if (isSkippedInstruction(insn.id())) {
                continue;
            }

            // 仅输出有副作用的指令作为语句
            if (StatementUtils.isStatementRoot(insn)) {
                Statement s = StatementUtils.trace(exprTranslator.translateStmt(insn), ir, insn.sourceOffset());
                if (s != null) {
                    // 记录该语句起始字节码偏移(后续行号映射使用).
                    s.setSourceOffset(insn.sourceOffset());
                }

                if (s != null) {
                    // IINC 之前没有留在栈上的旧值时, 后续 LOAD 读取的是新版本.
                    // 不能按同名引用将独立的 j--; sum += j; 折成 sum += j--;.
                    if (s instanceof ExpressionStatement es && StatementUtils.isPostIncDec(es.expression())
                            && (insn.opcode() != IrOpcode.INC || insn.hasTag(SemanticTag.STACK_BEFORE_INCREMENT))) {
                        UnExpr inc = (UnExpr) es.expression();
                        // 局部变量/字段/数组元素的自增均可参与折叠,目标按
                        // 表达式结构匹配(如 this.nextIndex++ 折进
                        // return array[nextIndex++],arr[i]++ 折进 return arr[i]);
                        // 目标为空时直接独立输出.
                        Expression incTarget = inc.operand();
                        if (incTarget == null) {
                            stmts.add(s);
                            continue;
                        }
                        // 先挂 pending,优先向前折叠进后续引用该目标的语句——
                        // 向后折叠(自增折进前一句)只在自增是该目标最后一次引用时
                        // 才安全.字节码 "lastIndex = nextIndex; return
                        // array[nextIndex++]" 的 iinc 紧邻 return 的数组下标,
                        // 向后折进 lastIndex 会错成 "lastIndex = nextIndex++"
                        // 且 return 读到自增后的值(数组错位一跳,首元素变 null).
                        if (pendingPostInc == null) {
                            pendingPostInc = s;
                            continue;
                        }
                        stmts.add(pendingPostInc);
                        pendingPostInc = s;
                        continue;
                    }
                    if (pendingPostInc != null) {
                        UnExpr inc = (UnExpr) ((ExpressionStatement) pendingPostInc).expression();
                        Expression pTarget = inc.operand();
                        if (pTarget == null) {
                            stmts.add(pendingPostInc);
                            pendingPostInc = null;
                            stmts.add(s);
                            continue;
                        }
                        // 优先向前折叠进当前语句(如 return array[nextIndex++] 的
                        // 数组下标引用自增前的值,iinc 紧邻其后)
                        Statement folded = StatementUtils.foldPostInc(s, pTarget, inc.operator());
                        if (folded != null) {
                            stmts.add(Statement.folded(folded, s, pendingPostInc));
                            pendingPostInc = null;
                            continue;
                        }
                        // 向前失败(当前语句不引用该目标)→ 向后折叠进前一条语句
                        //(如 println(v); v++ 的 v++ 是尾部,折进 println(v)).
                        if (!stmts.isEmpty()) {
                            Statement back = StatementUtils.foldPostInc(
                                    stmts.get(stmts.size() - 1),
                                    pTarget, inc.operator());
                            if (back != null) {
                                stmts.set(stmts.size() - 1, Statement.folded(back, stmts.getLast(), pendingPostInc));
                                pendingPostInc = null;
                                stmts.add(s);
                                continue;
                            }
                        }
                        stmts.add(pendingPostInc);
                        pendingPostInc = null;
                    }
                    stmts.add(s);
                }
            } else if (!consumed.contains(insn.id()) && insn.resultValue() != null) {
                // 独立表达式(结果未被任何指令消费)——仍输出
                Expression e = exprTranslator.translateExpr(insn);
                if (e != null && !StatementUtils.isIgnorableExpr(e)) {
                    stmts.add(StatementUtils.trace(new ExpressionStatement(e), ir, insn.sourceOffset()));
                }
            } else if (insn.opcode() == IrOpcode.NEW
                    && currentNewToInit.containsKey(insn.id())
                    && isBareConstruction(insn, allInsns, currentNewToInit.get(insn.id()))) {
                // 裸 new 表达式语句(构造器有副作用,结果被 pop):
                // new FileInputStream("x") —— 结果仅被合并的 <init> 消费,
                // 不能因"结果被消费"而丢弃整条语句.
                Expression e = exprTranslator.translateExpr(insn);
                if (e != null && !StatementUtils.isIgnorableExpr(e)) {
                    stmts.add(StatementUtils.trace(new ExpressionStatement(e), ir, insn.sourceOffset()));
                }
            }
        }

        // 冲刷待折叠的后置自增(必须在空检查之前——
        // 仅有自增语句的组其 stmts 为空但 pendingPostInc 非空).
        // 自增是块尾时向后折叠进前一条语句(println(v); v++ → println(v++)).
        if (pendingPostInc != null) {
            UnExpr inc = (UnExpr) ((ExpressionStatement) pendingPostInc).expression();
            Expression pTarget = inc.operand();
            if (pTarget != null && !stmts.isEmpty()) {
                Statement back = StatementUtils.foldPostInc(
                        stmts.get(stmts.size() - 1), pTarget, inc.operator());
                if (back != null) {
                    stmts.set(stmts.size() - 1, Statement.folded(back, stmts.getLast(), pendingPostInc));
                    pendingPostInc = null;
                }
            }
            if (pendingPostInc != null) {
                stmts.add(pendingPostInc);
                pendingPostInc = null;
            }
        }
        if (stmts.isEmpty()) {
            currentMultiRefArrayVar = prevMultiRefArray;
            return new BlockStatement(List.of());
        }

        // 后处理:修复同一块中的重复变量声明.
        // 当作用域定位失败时,同一变量可能获得多个 "Type name = ..." 声明.
        // 将重复声明转换为普通赋值.
        Set<String> seenDecls = new HashSet<>();
        for (int i = 0; i < stmts.size(); i++) {
            if (stmts.get(i) instanceof com.bingbaihanji.bdec.ast.stmt.VariableDeclaration vd) {
                if (!seenDecls.add(vd.name()) && vd.initializer() != null) {
                    // 重复声明 → 转为普通赋值
                    stmts.set(i, Statement.inheritSourceOffset(vd,
                            new ExpressionStatement(
                                    new AssignExpr(new VarExpr(vd.name()), vd.initializer()))));
                }
            }
        }

        // 后处理:剥离 RETURN/THROW/BREAK/CONTINUE 之后的不可达语句.
        // 当 CFG 结构化失败时,无条件控制转移指令后面会跟着死代码,导致编译错误.
        for (int i = 0; i < stmts.size(); i++) {
            Statement s = stmts.get(i);
            if (s instanceof ReturnStatement || s instanceof ThrowStatement
                    || s.kind() == com.bingbaihanji.bdec.ast.AstKind.BREAK
                    || s.kind() == com.bingbaihanji.bdec.ast.AstKind.CONTINUE) {
                if (i + 1 < stmts.size()) {
                    stmts = new ArrayList<>(stmts.subList(0, i + 1));
                    break;
                }
            }
        }

        // 后处理:抑制 this()/super() 构造函数委托调用之后的多余 "return;".
        // 在字节码中构造函数总是以 RETURN 结尾,但 Java 源码中不需要
        // 在 this()/super() 调用之后出现 "return;".
        if (!stmts.isEmpty()) {
            Statement last = stmts.get(stmts.size() - 1);
            if (last instanceof ReturnStatement r && r.value() == null) {
                boolean hasCtorDeleg = allInsns.stream().anyMatch(i ->
                        i.opcode() == IrOpcode.INVOKE
                                && (i.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.THIS_CONSTRUCTOR)
                                || i.hasTag(com.bingbaihanji.bdec.semantic.SemanticTag.SUPER_CONSTRUCTOR)));
                if (hasCtorDeleg) {
                    stmts.remove(stmts.size() - 1);
                }
            }
        }

        // 回填本组内生成的语句偏移:未能从具体指令取得偏移的合成语句,
        // 使用组内首个有效字节码偏移作为近似值,供源码行号映射使用.
        int groupOffset = -1;
        for (IrInstruction insn : allInsns) {
            if (insn.sourceOffset() >= 0) {
                groupOffset = insn.sourceOffset();
                break;
            }
        }
        if (groupOffset >= 0) {
            for (Statement s : stmts) {
                if (s.sourceOffset() < 0) {
                    s.setSourceOffset(groupOffset);
                }
            }
        }

        currentMultiRefArrayVar = prevMultiRefArray;
        if (stmts.size() == 1) {
            return stmts.getFirst();
        }
        return new BlockStatement(stmts);
    }

    /** 从 INDY 注解属性中获取字符串值 */
    String getIndyAnnotation(IrInstruction insn, String key) {
        for (com.bingbaihanji.bdec.semantic.SemanticAnnotation ann : insn.annotations()) {
            if (ann.is(com.bingbaihanji.bdec.semantic.SemanticTag.INDY)) {
                String val = ann.getString(key);
                if (val != null && !val.isEmpty()) {
                    return val;
                }
            }
        }
        return null;
    }

    /** 将 Value(Variable / ConstantValue / InstructionRef)转为 Expression.
     *  对于 InstructionRef,递归翻译引用的指令以构建正确的表达式树. */
    @Override
    public Expression valueToExpr(Value v) {
        // 多次引用的 NEW_ARRAY 使用临时变量(而非内联 new)
        if (v instanceof InstructionRef ref
                && currentMultiRefArrayVar.containsKey(ref.instruction().id())) {
            return new VarExpr(currentMultiRefArrayVar.get(ref.instruction().id()));
        }
        return ExpressionTranslator.valueToExpr(v, currentVarStoreSource, exprTranslator::translateExpr);
    }

    /** 变量 v 是否由布尔 phiReplacement 定义(短路合并 boolean r = a && b 的 r,
     *  字节码存为 int 0/1,但其定义 STORE←PHI 已被 IfTranslator 折叠为布尔表达式). */
    @Override
    public boolean isBooleanPhiReplacedVariable(Value v) {
        if (!(v instanceof Variable var) || currentIr == null) {
            return false;
        }
        for (IrInstruction insn : currentIr.instructions()) {
            if (insn.opcode() == IrOpcode.STORE && insn.operands().size() >= 2
                    && insn.operands().get(0) instanceof Variable sv
                    && sv.slot() == var.slot() && sv.version() == var.version()
                    && insn.operands().get(1) instanceof InstructionRef ref
                    && ref.instruction().opcode() == IrOpcode.PHI
                    && phiReplacements.containsKey(ref.instruction().id())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 变量是否在布尔上下文中使用:作为 boolean 返回方法的 return 值,或作为
     * 逻辑运算(BINARY AND/OR/XOR)操作数且另一操作数为布尔值.用于把字节码中
     * 按 int 0/1 存储的布尔局部变量(如 {@code changed |= add()})声明收窄为
     * boolean,否则 {@code int x = 0} 与 boolean 复合赋值无法编译.
     */
    @Override
    public boolean isVarInBooleanContext(Value v) {
        if (!(v instanceof Variable var) || currentIr == null) {
            return false;
        }
        for (IrInstruction insn : currentIr.instructions()) {
            switch (insn.opcode()) {
                case RETURN -> {
                    // 仅 boolean 返回方法的 return 值——非布尔方法(如 int hashCode)
                    // 的 return 变量不得收窄(否则 "boolean var = binarySearch(...)"
                    // 且 return boolean 无法赋给 int 返回).
                    if (currentMethodReturnsBoolean() && !insn.operands().isEmpty()
                            && operandIsVar(insn.operands().getFirst(), var)) {
                        return true;
                    }
                }
                case BINARY -> {
                    if (insn.operands().size() >= 2) {
                        Value a = insn.operands().get(0);
                        Value b = insn.operands().get(1);
                        boolean aIsVar = operandIsVar(a, var);
                        boolean bIsVar = operandIsVar(b, var);
                        // 变量参与逻辑运算且另一操作数为布尔值
                        if ((aIsVar && !bIsVar && StatementUtils.isBooleanValue(b))
                                || (bIsVar && !aIsVar && StatementUtils.isBooleanValue(a))) {
                            return true;
                        }
                    }
                }
                default -> {
                }
            }
        }
        return false;
    }

    /** 将 Variable 转为相应的 VarExpr.
     *  使用变量名(优先从 LocalVariableTable 获取,回退到 "var" + originalIndex).
     *  代表 slot-0 临时值的版本化变量与 {@code this} 进行区分. */
    @Override
    public VarExpr varToExpr(Variable var) {
        return ExpressionTranslator.varToExpr(var, isInstanceMethod);
    }

    /** 将 CONST IR 转为 LitExpr */
    @Override
    public Expression constToExpr(IrInstruction insn) {
        return ExpressionTranslator.constToExpr(insn);
    }

    /** 检查是否有局部变量与给定字段名相同,这将在剥离 "this." 前缀时造成歧义 */
    @Override
    public boolean localVarShadowsField(String fieldName) {
        if (currentIr == null || fieldName == null) {
            return false;
        }
        for (Variable v : currentIr.variables()) {
            String name = v.name();
            if (name != null && name.equals(fieldName) && !(v.slot() == 0 && v.version() == 0)) {
                return true;
            }
        }
        return false;
    }

    /** 按指定块上下文解析 follow 块中的 PHI 值.
     *
     *  <p>PHI 操作数按 {@code cfg.predecessorsOf(follow)} 的前驱顺序排列(IrBuilder
     *  的 {@code mergePredecessorStates} 依次取各前驱的栈值).因此直接按前驱
     *  顺序将分支块与 PHI 操作数对齐,而非仅靠 {@link InstructionRef#blockId()}
     *  匹配——参数等直接以 {@link Variable} 形式入栈的操作数不携带块 id,
     *  靠 blockId 匹配会漏掉它们(嵌套三元 {@code a ? (b ? c : d) : e} 的叶值
     *  即此情形,曾一律取首操作数 {@code c} 而丢 {@code d}/{@code e}).</p> */
    @Override
    public Expression resolvePhiAt(BasicBlock follow, LinearIr ir) {
        if (follow == null) {
            return null;
        }
        for (IrInstruction fi : ir.instructionsOf(follow)) {
            if (fi.opcode() != IrOpcode.PHI) {
                continue;
            }
            if (currentBranchBlocks != null) {
                List<BasicBlock> preds = ir.controlFlowGraph().predecessorsOf(follow);
                for (int i = 0; i < preds.size() && i < fi.operands().size(); i++) {
                    if (currentBranchBlocks.contains(preds.get(i).id())) {
                        return valueToExpr(fi.operands().get(i));
                    }
                }
            }
            return valueToExpr(new InstructionRef(fi, fi.resultType()));
        }
        return null;
    }

    /** 注册 PHI 折叠结果:后续 STORE 翻译时,该 PHI 解析为给定三元表达式. */
    @Override
    public void registerPhiReplacement(int phiId, Expression expr) {
        if (phiReplacements.isEmpty()) {
            phiReplacements = new HashMap<>();
        }
        phiReplacements.put(phiId, expr);
    }

    /** 注册待跳过的指令 ID(switch 表达式 follow 的 STORE/RETURN←PHI). */
    @Override
    public void registerSkippedInstruction(int insnId) {
        if (currentSkipInsns.isEmpty()) {
            currentSkipInsns = new HashSet<>();
        }
        currentSkipInsns.add(insnId);
    }

    /** 该指令 ID 是否已被注册为跳过. */
    @Override
    public boolean isSkippedInstruction(int insnId) {
        return currentSkipInsns.contains(insnId);
    }

    /**
     * 判断 NEW 指令是否为"裸 new 语句":其结果仅被合并的 {@code <init>} 调用
     * 消费,随后被 pop(无任何 STORE/字段赋值/数组元素等真正消费方).
     *
     * <p>构造器本身有副作用({@code new FileInputStream("x")}),即便结果被丢弃
     * 也必须作为表达式语句输出,而不能因"结果被消费"而整体消失.</p>
     */
    private boolean isBareConstruction(IrInstruction newInsn, List<IrInstruction> allInsns,
                                       List<IrInstruction> mergedInits) {
        Set<Integer> initIds = new HashSet<>();
        for (IrInstruction init : mergedInits) {
            initIds.add(init.id());
        }
        // 消费方须按整个方法范围检查:单块翻译时 NEW 与 <init>/THROW 可能
        // 分属不同块(如 throw new X(...) 的 NEW 在块 A、<init> 与 THROW 在块 B),
        // 仅看本组指令会把 THROW 的消费漏判成裸 new 语句.
        List<IrInstruction> scope = currentIr != null ? currentIr.instructions() : allInsns;
        for (IrInstruction insn : scope) {
            if (initIds.contains(insn.id())) {
                continue; // 合并的 <init> 不算真正消费方
            }
            for (Value op : insn.operands()) {
                if (op instanceof InstructionRef ref && ref.instruction().id() == newInsn.id()) {
                    return false; // 被非 <init> 的指令消费(如 STORE/字段访问/THROW)
                }
            }
        }
        return true;
    }

    /** 将处理器指令(去除最后的 THROW)翻译为 Statement 体.
     *  直接翻译收集到的处理器指令,而不依赖 BlockGroup/块分组,
     *  后者可能遗漏分割的处理器片段. */
    @Override
    public Statement translateHandlerWithoutThrow(TryCatchInfo info, LinearIr ir,
                                                  List<IrInstruction> handlerInsns) {
        // 跳过 finally 体的合成重抛 THROW(重抛入口捕获的异常变量)
        List<IrInstruction> bodyInsns = handlerInsns;
        Variable catchVar = TryRegionAnalyzer.findCatchVar(handlerInsns);
        if (!bodyInsns.isEmpty() && bodyInsns.getLast().opcode() == IrOpcode.THROW) {
            bodyInsns = bodyInsns.subList(0, bodyInsns.size() - 1);
        }
        if (catchVar != null) {
            List<IrInstruction> filtered = new ArrayList<>();
            for (IrInstruction insn : bodyInsns) {
                if (insn.opcode() == IrOpcode.THROW && !insn.operands().isEmpty()
                        && TryRegionAnalyzer.isThrowOfVar(insn.operands().getFirst(), catchVar)) {
                    continue;
                }
                filtered.add(insn);
            }
            bodyInsns = filtered;
        }
        if (bodyInsns.isEmpty()) {
            return new BlockStatement(List.of());
        }

        // 已消费集合按整个方法范围计算
        Set<Integer> consumed = computeMethodConsumed(ir);

        // 翻译每条作为语句根或未被消费的指令
        List<Statement> stmts = new ArrayList<>();
        for (IrInstruction insn : bodyInsns) {
            if (insn.opcode() == IrOpcode.CONDITION) {
                continue;
            }
            if (currentStoresToSkip.contains(insn.id())) {
                continue;
            }
            if (StatementUtils.isStatementRoot(insn)) {
                Statement s = StatementUtils.trace(exprTranslator.translateStmt(insn), ir, insn.sourceOffset());
                if (s != null) {
                    stmts.add(s);
                }
            } else if (!consumed.contains(insn.id()) && insn.resultValue() != null) {
                Expression e = exprTranslator.translateExpr(insn);
                if (e != null && !StatementUtils.isIgnorableExpr(e)) {
                    stmts.add(StatementUtils.trace(new ExpressionStatement(e), ir, insn.sourceOffset()));
                }
            }
        }
        if (stmts.isEmpty()) {
            return new BlockStatement(List.of());
        }
        if (stmts.size() == 1) {
            return stmts.getFirst();
        }
        return new BlockStatement(stmts);
    }


    /** 将单个基本块组翻译为语句列表 */
    @Override
    public List<Statement> translateBlockGroup(BlockGroup group, LinearIr ir) {
        Statement s = translateGroup(group, ir);
        if (s instanceof BlockStatement bs) {
            return bs.statements();
        }
        // 单条语句(ReturnStatement 等)——translateGroup
        // 在仅有一条语句时会解开 BlockStatement 包装.
        if (s != null) {
            return List.of(s);
        }
        return List.of();
    }

    @Override
    public List<TryCatchInfo> tryCatchAnnotations() {return currentTryCatchAnns;}

    @Override
    public Set<BasicBlock> handlerBlocks() {return currentHandlerBlocks;}

    @Override
    public void pushDeclaredScope() {
        declaredVarNameStack.push(new HashSet<>());
    }

    @Override
    public void popDeclaredScope() {
        declaredVarNameStack.pop();
    }

    @Override
    public java.util.Set<Integer> currentBranchBlocks() {return currentBranchBlocks;}

    @Override
    public void setCurrentBranchBlocks(java.util.Set<Integer> blockIds) {
        currentBranchBlocks = blockIds;
    }

    @Override
    public LoopInfo loopAnnotation(BasicBlock b) {
        LoopInfo direct = currentLoopAnns.get(b);
        if (direct != null) {
            return direct;
        }
        // 控制流折叠后循环注解键可能是虚拟替换块,而 handler/finally 区域
        // 翻译使用原始 CFG 块 id;按 LoopInfo.header 的块 id/偏移回查.
        for (LoopInfo lp : currentLoopAnns.values()) {
            if (lp.header() != null && lp.header().id() == b.id()
                    && lp.header().startOffset() == b.startOffset()) {
                return lp;
            }
        }
        return null;
    }

    @Override
    public SwitchInfo switchAnnotation(BasicBlock b) {return currentSwitchAnns.get(b);}


    @Override
    public Statement pendingPostInc() {return pendingPostInc;}

    @Override
    public void setPendingPostInc(Statement s) {pendingPostInc = s;}

}
