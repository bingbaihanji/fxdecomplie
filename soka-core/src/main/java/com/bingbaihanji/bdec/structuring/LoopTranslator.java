package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.ast.expr.BinExpr;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.UnExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.LoopStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.cfg.PostDominatorTree;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.LinearIr;
import com.bingbaihanji.bdec.model.BinaryOperator;
import com.bingbaihanji.bdec.model.UnaryOperator;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 循环语句翻译器——从 {@link BlockReducer} 中按 Vineflower
 * "每模式一处理器"风格提取的循环专用翻译逻辑.
 *
 * <p>包含:未折叠循环体的结构化翻译({@link #translateLoopBodyStructured}
 * 按体内出边分类构建 continue/break),do-while/while 包装
 * ({@link #wrapLoopStatement} 含条件引用声明提升)等.
 * 依赖归约状态的能力(组翻译,条件提取)
 * 通过 {@link ReducerOps} 回调 {@link BlockReducer}.</p>
 */
public final class LoopTranslator {

    private LoopTranslator() {}

    /** 检查循环头块是否以条件跳转结尾(用于区分 do-while 与 while).
     *  <p>头块以条件跳转结尾说明测试在顶部(while 风格);
     *  否则条件是体末尾的回边(do-while 风格).</p> */
    static boolean headerEndsWithConditionalJump(BasicBlock header) {
        return header.endsWithConditionalJump();
    }


    /** 翻译循环体内的一个区域(兼容单 latch 调用). */
    static List<Statement> translateLoopRegion(ReducerOps ops, BasicBlock start, BasicBlock latch,
                                               Set<BasicBlock> body,
                                               Set<BasicBlock> exitTargets,
                                               List<BlockGroup> allGroups, LinearIr ir,
                                               Set<BlockGroup> consumed,
                                               ControlFlowGraph graph) {
        Set<BasicBlock> latches = latch != null ? Set.of(latch) : Set.of();
        return translateLoopRegion(ops, start, latches, null, body, exitTargets, allGroups, ir,
                consumed, graph, null);
    }

    /** 翻译循环体内的一个区域(兼容单 latch+stop 调用). */
    static List<Statement> translateLoopRegion(ReducerOps ops, BasicBlock start, BasicBlock latch,
                                               Set<BasicBlock> body,
                                               Set<BasicBlock> exitTargets,
                                               List<BlockGroup> allGroups, LinearIr ir,
                                               Set<BlockGroup> consumed,
                                               ControlFlowGraph graph,
                                               BasicBlock stop) {
        Set<BasicBlock> latches = latch != null ? Set.of(latch) : Set.of();
        return translateLoopRegion(ops, start, latches, null, body, exitTargets, allGroups, ir,
                consumed, graph, stop);
    }

    /** 翻译循环体内的一个区域(从 start 出发,止于 latch 集合/循环头/stop 与循环出口) */
    static List<Statement> translateLoopRegion(ReducerOps ops, BasicBlock start,
                                               Set<BasicBlock> latches, BasicBlock header,
                                               Set<BasicBlock> body,
                                               Set<BasicBlock> exitTargets,
                                               List<BlockGroup> allGroups, LinearIr ir,
                                               Set<BlockGroup> consumed,
                                               ControlFlowGraph graph,
                                               BasicBlock stop) {
        Set<BasicBlock> backTargets = backTargets(latches, header);
        Set<BasicBlock> region = new LinkedHashSet<>();
        Deque<BasicBlock> queue = new ArrayDeque<>();
        queue.add(start);
        while (!queue.isEmpty()) {
            BasicBlock cur = queue.poll();
            if (!region.add(cur)) {
                continue;
            }
            for (var e : graph.outgoingOf(cur)) {
                if (e.kind() == EdgeKind.EXCEPTION) {
                    continue;
                }
                BasicBlock t = e.target();
                if (isBackTarget(t, backTargets) || t == stop || !body.contains(t)) {
                    continue; // 止于 stop/回边目标 或循环出口
                }
                queue.add(t);
            }
        }
        List<Statement> stmts = new ArrayList<>();
        List<Integer> stmtGroupIdx = new ArrayList<>();
        ops.pushDeclaredScope();
        try {
            for (int gi = 0; gi < allGroups.size(); gi++) {
                BlockGroup g = allGroups.get(gi);
                if (consumed.contains(g)) {
                    continue;
                }
                // 纯异常处理器组由 TryTranslator 吸收到 catch/finally,
                // 循环体翻译须跳过,否则 catch 体被当作循环普通语句重复发射.
                if (!g.blocks().isEmpty() && ops.handlerBlocks().containsAll(g.blocks())) {
                    consumed.add(g);
                    continue;
                }
                boolean inRegion = false;
                for (BasicBlock b : g.blocks()) {
                    if (region.contains(b)) {
                        inRegion = true;
                        break;
                    }
                }
                if (!inRegion) {
                    continue;
                }
                consumed.add(g);
                Statement stmt = translateLoopBodyGroup(ops, g, latches, header, body, exitTargets,
                        allGroups, ir, consumed, graph, stop);
                if (stmt != null) {
                    stmts.add(stmt);
                    stmtGroupIdx.add(gi);
                }
            }
        } finally {
            ops.popDeclaredScope();
        }
        return wrapLoopTryStatements(ops, stmts, stmtGroupIdx, allGroups, region, ir);
    }

    /** 将循环体内的 try 区域(含 try-with-resources)包装为 TryStatement. */
    private static List<Statement> wrapLoopTryStatements(ReducerOps ops, List<Statement> stmts,
                                                         List<Integer> stmtGroupIdx,
                                                         List<BlockGroup> allGroups,
                                                         Set<BasicBlock> body,
                                                         LinearIr ir) {
        if (stmts.isEmpty() || stmtGroupIdx.size() != stmts.size()) {
            return stmts;
        }
        List<TryCatchInfo> branchTcis = TryTranslator.collectBranchTryAnns(
                body, ops.tryCatchAnnotations(), ir);
        if (branchTcis.isEmpty()) {
            return stmts;
        }
        return TryTranslator.wrapTryStatements(ops, stmts, stmtGroupIdx, allGroups, branchTcis, ir);
    }

    /**
     * 循环头块在条件之前是否含实际语句——对应 while(true) 首个 if 之前的
     * 循环体语句(头块即循环入口,末尾 CONDITION 是循环体内的退出判断).
     */
    static boolean headerContainsBodyStatements(ReducerOps ops, BlockGroup headerGroup, LinearIr ir) {
        for (IrInstruction insn : headerGroup.allIrInstructions(ir)) {
            if (insn.opcode() == IrOpcode.CONDITION) {
                return false;
            }
            if (StatementUtils.isStatementRoot(insn) && !ops.isSkippedInstruction(insn.id())) {
                return true;
            }
        }
        return false;
    }

    /** 不带额外 stop 边界的多回边目标版本. */
    static List<Statement> translateLoopRegion(ReducerOps ops, BasicBlock start,
                                               Set<BasicBlock> latches, BasicBlock header,
                                               Set<BasicBlock> body,
                                               Set<BasicBlock> exitTargets,
                                               List<BlockGroup> allGroups, LinearIr ir,
                                               Set<BlockGroup> consumed,
                                               ControlFlowGraph graph) {
        return translateLoopRegion(ops, start, latches, header, body, exitTargets,
                allGroups, ir, consumed, graph, null);
    }

    /** 循环回边目标集合(全部 latch + 循环头):到达即表示 continue/回到循环头. */
    private static Set<BasicBlock> backTargets(Set<BasicBlock> latches, BasicBlock header) {
        Set<BasicBlock> all = new HashSet<>();
        if (latches != null) {
            all.addAll(latches);
        }
        if (header != null) {
            all.add(header);
        }
        return all;
    }

    private static boolean isBackTarget(BasicBlock t, Set<BasicBlock> backTargets) {
        return t != null && (backTargets.contains(t) || backTargets.stream().anyMatch(b -> b.id() == t.id()));
    }


    /**
     * 结构化翻译未折叠的循环体(体内含 continue/break 等内部分支).
     *
     * <p>体内块的出边分类:
     * <ul>
     *   <li>仅通向 latch(纯 goto 链)→ continue</li>
     *   <li>仅通向循环体外(纯 goto 链)→ break</li>
     *   <li>其余 → 体内普通内容(递归翻译,可嵌套 if-else)</li>
     * </ul>
     * 条件块据此构建 {@code if (cond) continue;/break;} 并递归翻译
     * 另一分支的区域;latch 块(如 i++)正常翻译为循环体末尾语句.</p>
     */
    static Statement translateLoopBodyStructured(ReducerOps ops, LoopInfo loopInfo, List<BlockGroup> allGroups,
                                                 LinearIr ir, Set<BlockGroup> consumed,
                                                 ControlFlowGraph graph,
                                                 PostDominatorTree postDom) {
        Set<BasicBlock> body = loopInfo.body();
        BasicBlock header = loopInfo.header();
        Set<BasicBlock> latches = loopInfo.latches();
        // 循环出口块:体内块的非异常后继中不在体内的块
        Set<BasicBlock> exitTargets = new HashSet<>();
        for (BasicBlock b : body) {
            for (var e : graph.outgoingOf(b)) {
                if (e.kind() != EdgeKind.EXCEPTION && !body.contains(e.target())) {
                    exitTargets.add(e.target());
                }
            }
        }
        List<Statement> stmts = new ArrayList<>();
        List<Integer> stmtGroupIdx = new ArrayList<>();
        ops.pushDeclaredScope();
        try {
            for (int gi = 0; gi < allGroups.size(); gi++) {
                BlockGroup g = allGroups.get(gi);
                // while(true) 的循环头块可能包含循环体开头的语句(条件在块末尾,
                // 是循环体内的 if 退出判断而非循环条件)——该头块也属于循环体.
                // 外层 reduce 已将头组标记 consumed,此处需放行该组.
                boolean headerHasBody = g.first() == header
                        && headerContainsBodyStatements(ops, g, ir);
                if (consumed.contains(g) && !headerHasBody) {
                    continue;
                }
                // 纯异常处理器组由 TryTranslator 吸收到 catch/finally,
                // 循环体翻译须跳过,否则 catch 体被当作循环普通语句重复发射.
                if (!g.blocks().isEmpty() && ops.handlerBlocks().containsAll(g.blocks())) {
                    consumed.add(g);
                    continue;
                }
                boolean inBody = false;
                for (BasicBlock b : g.blocks()) {
                    if (body.contains(b) && (b != header || headerHasBody)) {
                        inBody = true;
                        break;
                    }
                }
                if (!inBody) {
                    continue;
                }
                consumed.add(g);
                Statement stmt = translateLoopBodyGroup(ops, g, latches, header, body, exitTargets,
                        allGroups, ir, consumed, graph, null);
                if (stmt != null) {
                    stmts.add(stmt);
                    stmtGroupIdx.add(gi);
                }
            }
        } finally {
            ops.popDeclaredScope();
        }
        if (!stmts.isEmpty()) {
            // 保护范围包括循环测试时, 由外层包装整个循环, 不在循环内再捕获一次.
            Set<BasicBlock> inner = new LinkedHashSet<>(body);
            inner.remove(header);
            stmts = new ArrayList<>(wrapLoopTryStatements(ops, stmts, stmtGroupIdx,
                    allGroups, inner, ir));
        }
        if (stmts.isEmpty()) {
            return new BlockStatement(List.of());
        }
        if (stmts.size() == 1) {
            return stmts.getFirst();
        }
        return new BlockStatement(stmts);
    }


    /** 翻译循环体内的单个组(兼容单 latch 调用). */
    static Statement translateLoopBodyGroup(ReducerOps ops, BlockGroup g, BasicBlock latch,
                                            Set<BasicBlock> body,
                                            Set<BasicBlock> exitTargets,
                                            List<BlockGroup> allGroups, LinearIr ir,
                                            Set<BlockGroup> consumed,
                                            ControlFlowGraph graph) {
        return translateLoopBodyGroup(ops, g,
                latch != null ? Set.of(latch) : Set.of(), null,
                body, exitTargets, allGroups, ir, consumed, graph, null);
    }

    // D8 将计数器复位置于条件头之前, 部分回边跳过复位. 外层只能多出一个常量赋值块,
    // 其回边必须是内层独占的纯 goto, 不能将真正嵌套的循环降成单层.
    static BasicBlock resetTarget(ReducerOps ops, LoopInfo reset, ControlFlowGraph graph) {
        var start = reset.header();
        if (start.instructions().size() != 2 || !start.firstInstruction().mnemonic().startsWith("iconst_")
                || !start.lastInstruction().mnemonic().startsWith("istore") || graph.outgoingOf(start).size() != 1
                || reset.latches().size() != 1) {
            return null;
        }
        var target = graph.outgoingOf(start).getFirst().target();
        var loop = ops.loopAnnotation(target);
        var jump = reset.latches().iterator().next();
        if (loop == null || loop.header() != target || !target.endsWithConditionalJump()
                || !LoopAnalyzer.isPureGotoBlock(jump) || graph.incomingOf(jump).size() != 1
                || !loop.body().contains(jump) || loop.body().contains(start)
                || !reset.body().stream().allMatch(b -> b == start || loop.body().contains(b))) {
            return null;
        }
        return target;
    }

    /** 翻译循环体内的单个组:条件块构建 if+continue/break,普通块常规翻译 */
    static Statement translateLoopBodyGroup(ReducerOps ops, BlockGroup g,
                                            Set<BasicBlock> latches, BasicBlock header,
                                            Set<BasicBlock> body,
                                            Set<BasicBlock> exitTargets,
                                            List<BlockGroup> allGroups, LinearIr ir,
                                            Set<BlockGroup> consumed,
                                            ControlFlowGraph graph, BasicBlock stopAt) {
        BasicBlock last = g.last();
        // 嵌套循环:组是另一个循环的头——递归结构化内层循环体
        for (BasicBlock gb : g.blocks()) {
            LoopInfo nestedLoop = ops.loopAnnotation(gb);
            if (nestedLoop != null && nestedLoop.header() != null
                    && (header == null || nestedLoop.header() != header)) {
                var declarations = LocalExit.beforeLoop(ops, nestedLoop, allGroups, consumed);
                Statement nestedBody = translateLoopBodyStructured(ops, nestedLoop, allGroups,
                        ir, consumed, graph, null);
                if (nestedBody != null && !StatementUtils.isEmptyBlock(nestedBody)) {
                    boolean prefix = headerContainsBodyStatements(ops, new BlockGroup(nestedLoop.header()), ir);
                    Statement nested = wrapLoopStatement(ops, nestedLoop, nestedBody,
                            prefix ? new com.bingbaihanji.bdec.ast.expr.LitExpr(true,
                                    com.bingbaihanji.bdec.type.JavaType.BOOLEAN)
                                    : ops.extractConditionFromHeader(nestedLoop.header(), ir), !prefix);
                    nested = LocalExit.prepend(declarations, nested);
                    // 嵌套循环正常退出 return 补发(同 reduce 路径)
                    Statement followRet = loopFollowReturn(ops, nestedLoop, ir,
                            allGroups, consumed, graph);
                    if (followRet != null) {
                        return new BlockStatement(List.of(nested, followRet));
                    }
                    return nested;
                }
            }
        }
        boolean hasCond = ir.instructionsOf(last).stream()
                .anyMatch(i -> i.opcode() == IrOpcode.CONDITION);
        if (!hasCond) {
            if (LocalExit.breaksAfterStore(ops, header, last)) {
                var assignment = ops.translateGroup(g, ir);
                var stop = StatementUtils.branch(new com.bingbaihanji.bdec.ast.stmt.BreakStatement(), ir, last);
                return assignment == null ? stop : new BlockStatement(List.of(assignment, stop));
            }
            if (g.blocks().size() == 1 && LoopAnalyzer.isPureGotoBlock(last) && graph.outgoingOf(last).size() == 1) {
                var reset = ops.loopAnnotation(graph.outgoingOf(last).getFirst().target());
                if (reset != null && reset.latches().contains(last) && header != null
                        && resetTarget(ops, reset, graph) == header) {
                    return ops.translateGroup(new BlockGroup(reset.header()), ir);
                }
            }
            return ops.translateGroup(g, ir);
        }
        BasicBlock trueTarget = null;
        BasicBlock falseTarget = null;
        for (var e : graph.outgoingOf(last)) {
            if (e.kind() == EdgeKind.TRUE_BRANCH) {
                trueTarget = e.target();
            } else if (e.kind() == EdgeKind.FALSE_BRANCH) {
                falseTarget = e.target();
            }
        }
        if (trueTarget == null || falseTarget == null) {
            return ops.translateGroup(g, ir);
        }
        Expression cond = AstCleanup.simplifyCondition(ops.extractConditionFromHeader(last, ir));
        List<Statement> pre = ops.translateHeaderNonCondition(g, ir);

        Set<BasicBlock> back = backTargets(latches, header);
        BasicBlock primaryLatch = latches.isEmpty() ? header : latches.iterator().next();
        boolean tLatch = leadsOnlyTo(trueTarget, latches, header, body, graph, ir, new HashSet<>());
        boolean fLatch = leadsOnlyTo(falseTarget, latches, header, body, graph, ir, new HashSet<>());
        boolean tExit = leadsOnlyToExit(trueTarget, body, exitTargets, graph, ir, new HashSet<>());
        boolean fExit = leadsOnlyToExit(falseTarget, body, exitTargets, graph, ir, new HashSet<>());

        List<Statement> result = new ArrayList<>(pre);

        // 直接指向复位跳板时, 它是带赋值的 continue, 不是离开内层循环的 break.
        if (header != null && (tExit || fExit)) {
            var jump = tExit ? trueTarget : falseTarget;
            if (LoopAnalyzer.isPureGotoBlock(jump) && graph.outgoingOf(jump).size() == 1) {
                var reset = ops.loopAnnotation(graph.outgoingOf(jump).getFirst().target());
                if (reset != null && reset.latches().contains(jump) && resetTarget(ops, reset, graph) == header) {
                    var assignment = ops.translateGroup(new BlockGroup(reset.header()), ir);
                    allGroups.stream().filter(group -> group.first() == jump).forEach(consumed::add);
                    var branch = new BlockStatement(List.of(assignment, StatementUtils.continueStmt()));
                    result.add(StatementUtils.branch(new IfStatement(tExit ? cond : AstCleanup.negateCond(cond),
                            branch, null), ir, last));
                    return StatementUtils.blockOf(result);
                }
            }
        }
        if (fLatch && !tLatch && !tExit
                && !leadsToPhiMerge(falseTarget, primaryLatch, body, graph, ir)) {
            // FALSE 分支是 continue:if (!cond) continue; + TRUE 区域.
            // 排除值路径:分支空块通向 latch 但 latch 有 PHI 合并(值三元汇入
            // 循环尾,如 builder.append(cond?A:B) 的 value 分支被折叠成空 goto),
            // 发射 continue 会错误跳过值消费——交给纯菱形抑制处理.
            List<Statement> trueRegion = translateLoopRegion(ops, trueTarget, latches, header,
                    body, exitTargets, allGroups, ir, consumed, graph);
            if (AstCleanup.endsWithTerminator(trueRegion)) {
                // 真分支以 return/throw 等终止(如 for-each 内 if(x) return x;):
                // 直接输出 if(cond){...}(保持源码可读性与 if 形态).
                result.add(StatementUtils.branch(new IfStatement(cond,
                        StatementUtils.blockOf(trueRegion), null), ir, last));
            } else {
                result.add(StatementUtils.branch(new IfStatement(AstCleanup.negateCond(cond),
                        StatementUtils.continueStmt(), null), ir, last));
                result.addAll(trueRegion);
            }
            return StatementUtils.blockOf(result);
        }
        if (tLatch && !fLatch && !fExit
                && !leadsToPhiMerge(trueTarget, primaryLatch, body, graph, ir)) {
            // TRUE 分支是 continue:if (cond) continue; + FALSE 区域.
            List<Statement> falseRegion = translateLoopRegion(ops, falseTarget, latches, header,
                    body, exitTargets, allGroups, ir, consumed, graph);
            if (AstCleanup.endsWithTerminator(falseRegion)) {
                result.add(StatementUtils.branch(new IfStatement(AstCleanup.negateCond(cond),
                        StatementUtils.blockOf(falseRegion), null), ir, last));
            } else {
                result.add(StatementUtils.branch(new IfStatement(cond, StatementUtils.continueStmt(), null), ir, last));
                result.addAll(falseRegion);
            }
            return StatementUtils.blockOf(result);
        }
        // 体内守卫和循环条件跳向同一出口时, 守卫只负责 break. 出口上的调用和返回
        // 仍属于循环之后, 不能由 translateLoopRegion 提前消费.
        if (header != null && tExit != fExit && cond != null) {
            var exit = tExit ? trueTarget : falseTarget;
            // javac 可为多个 break 各发一条 goto, 汇入同一段循环后代码. 即使尾部含 return,
            // 也不能误判为分支内的提前返回, 更不能让已消费的出口产生空 if.
            if (last != header && sharesHeaderExit(header, exit, body, graph)) {
                var stop = new com.bingbaihanji.bdec.ast.stmt.BreakStatement();
                result.add(StatementUtils.branch(new IfStatement(tExit ? cond : AstCleanup.negateCond(cond),
                        stop, null), ir, last));
                return StatementUtils.blockOf(result);
            }
            // 带前置赋值的循环头自身也会在这里翻译, 两个守卫都必须保留公共后续.
            if (!body.contains(exit) && graph.outgoingOf(header).stream().anyMatch(e -> e.target() == exit
                    && (e.kind() == EdgeKind.TRUE_BRANCH || e.kind() == EdgeKind.FALSE_BRANCH))
                    && graph.incomingOf(exit).stream().anyMatch(e -> e.source() != header && body.contains(e.source())
                    && (e.kind() == EdgeKind.TRUE_BRANCH || e.kind() == EdgeKind.FALSE_BRANCH))) {
                result.add(StatementUtils.branch(new IfStatement(tExit ? cond : AstCleanup.negateCond(cond),
                        new com.bingbaihanji.bdec.ast.stmt.BreakStatement(), null), ir, last));
                return StatementUtils.blockOf(result);
            }
        }
        if (fExit && !tExit) {
            if (leadsOnlyToReturn(falseTarget, body, exitTargets, graph, ir, new HashSet<>())) {
                // FALSE 分支是方法返回:if (!cond) return <值>;(翻译区域产生 return)
                result.add(StatementUtils.branch(new IfStatement(AstCleanup.negateCond(cond),
                        StatementUtils.blockOf(translateLoopRegion(ops, falseTarget, latches, header,
                                body, exitTargets, allGroups, ir, consumed, graph)), null), ir, last));
            } else {
                // FALSE 分支是 break:if (!cond) break; + TRUE 区域
                result.add(StatementUtils.branch(new IfStatement(AstCleanup.negateCond(cond),
                        new com.bingbaihanji.bdec.ast.stmt.BreakStatement(), null), ir, last));
                if (!tLatch) {
                    result.addAll(translateLoopRegion(ops, trueTarget, latches, header, body, exitTargets,
                            allGroups, ir, consumed, graph));
                }
            }
            return StatementUtils.blockOf(result);
        }
        if (tExit && !fExit) {
            if (leadsOnlyToReturn(trueTarget, body, exitTargets, graph, ir, new HashSet<>())) {
                // TRUE 分支是方法返回:if (cond) return <值>;(for-each 早返回,
                // 如 for(e:list){if(...) return e;} —— 出口是方法 RETURN 而非 break)
                result.add(StatementUtils.branch(new IfStatement(cond,
                        StatementUtils.blockOf(translateLoopRegion(ops, trueTarget, latches, header,
                                body, exitTargets, allGroups, ir, consumed, graph)), null), ir, last));
            } else {
                // TRUE 分支是 break:if (cond) break; + FALSE 区域
                result.add(StatementUtils.branch(new IfStatement(cond,
                        new com.bingbaihanji.bdec.ast.stmt.BreakStatement(), null), ir, last));
                if (!fLatch) {
                    result.addAll(translateLoopRegion(ops, falseTarget, latches, header, body, exitTargets,
                            allGroups, ir, consumed, graph));
                }
            }
            return StatementUtils.blockOf(result);
        }
        // ifnull 和长度比较共享分配块. 不让非空路径的局部保存吞掉空值路径及整个公共后续.
        var guard = LoopArrayGuard.match(last, falseTarget, trueTarget, graph, body);
        if (guard != null && cond != null) {
            var test = ops.extractConditionFromHeader(guard.test(), ir);
            if (test != null) {
                result.addAll(ops.translateHeaderNonCondition(new BlockGroup(falseTarget), ir));
                for (var group : allGroups) {
                    if (group.first() == falseTarget || group.first() == guard.test()) {
                        consumed.add(group);
                    }
                }
                var allocate = translateLoopRegion(ops, trueTarget, latches, header, body, exitTargets,
                        allGroups, ir, consumed, graph, guard.join());
                var check = new BinExpr(BinaryOperator.OR, cond, AstCleanup.negateCond(test));
                check.setOrigins(StatementUtils.origins(ir, guard.test().endOffset()));
                result.add(StatementUtils.branch(new IfStatement(check, StatementUtils.blockOf(allocate), null), ir, last));
                // 后续交由当前区域的遍历发射, 避免越过外层 if 的 stop.
                return StatementUtils.blockOf(result);
            }
        }
        // 两次判断共享业务分支, 另一臂直接汇入带复制的回边. 不能套用 skip 模式.
        if (cond != null && latches.size() == 1 && !tExit && !fExit && !tLatch && !fLatch) {
            var split = sharedLatchArms(last, trueTarget, falseTarget, primaryLatch, back, body, graph, ir);
            if (split != null) {
                var second = ops.extractConditionFromHeader(falseTarget, ir);
                if (second != null) {
                    result.addAll(IfTranslator.hoistBranchVariables(ops, split.arms(), ir));
                    var test = new BinExpr(BinaryOperator.OR, cond, second);
                    test.setOrigins(StatementUtils.origins(ir, falseTarget.endOffset()));
                    var check = falseTarget;
                    allGroups.stream().filter(group -> group.first() == check).forEach(consumed::add);
                    var thenArm = translateLoopRegion(ops, trueTarget, latches, header, body, exitTargets,
                            allGroups, ir, consumed, graph, primaryLatch);
                    var elseArm = translateLoopRegion(ops, split.alternate(), latches, header, body, exitTargets,
                            allGroups, ir, consumed, graph, primaryLatch);
                    result.add(StatementUtils.branch(new IfStatement(test, StatementUtils.blockOf(thenArm),
                            StatementUtils.blockOf(elseArm)), ir, last));
                    return StatementUtils.blockOf(result);
                }
            }
        }
        // skip 分支模式:FALSE 分支汇入 TRUE 目标(分隔符等"跳过"分支,如
        // toString 循环体的 if(i<=0) 后接公共代码——FALSE 分支是 ", " 分隔符,
        // 汇入 TRUE 目标的公共代码).正确结构:
        //   if (!cond) { FALSE 分支 } + TRUE 目标区域(公共后续)
        // 否则普通 if-else 会把公共代码塞进 then,语义错误.
        if (!tLatch && !tExit && regionJoinsTarget(falseTarget, trueTarget, back, body, graph)) {
            List<Statement> falseRegion = translateLoopRegion(ops, falseTarget, latches, header, body,
                    exitTargets, allGroups, ir, consumed, graph, trueTarget);
            if (!falseRegion.isEmpty()) {
                result.add(StatementUtils.branch(new IfStatement(AstCleanup.negateCond(cond),
                        StatementUtils.blockOf(falseRegion), null), ir, last));
            }
            // 非空回边的更新属于所有分支, 由循环体主遍历统一处理.
            // 内层短路测试和外层测试可能跳往同一个汇合块, 不能在内层提前消费它.
            if (trueTarget != stopAt && !back.contains(trueTarget)) {
                result.addAll(translateLoopRegion(ops, trueTarget, latches, header, body, exitTargets,
                        allGroups, ir, consumed, graph));
            }
            return StatementUtils.blockOf(result);
        }
        // 纯三元菱形:两个分支都是无副作用的纯值计算(ldc/aload 等),汇入同一
        // 合并点,合并点的 PHI 被后续表达式消费(如 builder.append(cond ? A : B)
        // 的实参).不结构化 if——抑制空 if 让合并点继续,PHI 经 resolvePhiAsTernary
        // 还原为 CondExpr;否则一般 if-else 会把合并点(append 调用)吞进分支.
        if (!tLatch && !tExit && !fLatch && !fExit) {
            BasicBlock merge = commonMerge(trueTarget, falseTarget, back, body, graph);
            // 合并点可为 latch(值三元汇入循环尾,如 builder.append(cond?A:B) 的
            // append 在 latch)——两分支都纯时抑制,真 continue(另一分支有代码)
            // 的纯分支为单个 continue,isPureBranch 会因另一分支非纯而不命中.
            if (merge != null
                    && isPureBranch(trueTarget, merge, body, graph, ir)
                    && isPureBranch(falseTarget, merge, body, graph, ir)) {
                return StatementUtils.blockOf(result);
            }
        }
        // 两条直线分支的公共尾部必须在 if 之后执行. 不能让先翻译的一臂独占汇合块.
        if (!tLatch && !fLatch && !tExit && !fExit) {
            var join = commonMerge(trueTarget, falseTarget, back, body, graph);
            if (join != null && join != header && join != trueTarget && join != falseTarget
                    && linearArm(trueTarget, join, graph) && linearArm(falseTarget, join, graph)) {
                var yes = translateLoopRegion(ops, trueTarget, latches, header, body, exitTargets,
                        allGroups, ir, consumed, graph, join);
                var no = translateLoopRegion(ops, falseTarget, latches, header, body, exitTargets,
                        allGroups, ir, consumed, graph, join);
                result.add(StatementUtils.branch(new IfStatement(cond, StatementUtils.blockOf(yes),
                        StatementUtils.blockOf(no)), ir, last));
                if (!back.contains(join)) {
                    result.addAll(translateLoopRegion(ops, join, latches, header, body, exitTargets,
                            allGroups, ir, consumed, graph));
                }
                return StatementUtils.blockOf(result);
            }
        }
        // 无 continue/break——体内普通 if-else,递归翻译两个分支
        List<Statement> thenRegion = translateLoopRegion(ops, trueTarget, latches, header, body, exitTargets,
                allGroups, ir, consumed, graph);
        List<Statement> elseRegion = translateLoopRegion(ops, falseTarget, latches, header, body, exitTargets,
                allGroups, ir, consumed, graph);
        if (AstCleanup.endsWithTerminator(elseRegion)
                && !AstCleanup.endsWithTerminator(thenRegion)) {
            // else 分支以 return/throw 终止而 then 分支继续:规范化为
            // if (!cond) { return/throw } + then 区域(保持"提前返回"的源码形态).
            result.add(StatementUtils.branch(new IfStatement(AstCleanup.negateCond(cond),
                    StatementUtils.blockOf(elseRegion), null), ir, last));
            result.addAll(thenRegion);
            return StatementUtils.blockOf(result);
        }
        Statement thenBody = StatementUtils.blockOf(thenRegion);
        Statement elseBody = StatementUtils.blockOf(elseRegion);
        result.add(StatementUtils.branch(new IfStatement(cond, thenBody, elseBody), ir, last));
        return StatementUtils.blockOf(result);
    }


    private record LatchArms(BasicBlock alternate, IfInfo arms) {}

    private static LatchArms sharedLatchArms(BasicBlock first, BasicBlock shared, BasicBlock check, BasicBlock latch,
                                             Set<BasicBlock> back, Set<BasicBlock> body, ControlFlowGraph graph, LinearIr ir) {
        if (shared == latch || check == latch || !body.contains(shared) || !body.contains(check)
                || graph.incomingOf(check).size() != 1 || graph.outgoingOf(check).size() != 2
                || graph.incomingOf(shared).size() != 2 || ir.instructionsOf(latch).isEmpty()
                || ir.localPhis().stream().noneMatch(phi -> phi.blockId() == latch.id())) {
            return null;
        }
        // 不折叠带独立调用、写入或额外异常边的第二次测试.
        if (ir.instructionsOf(check).stream().anyMatch(i -> switch (i.opcode()) {
            case CONDITION, LOAD, CONST, FIELD_LOAD -> false;
            default -> true;
        })) {
            return null;
        }
        var alternate = graph.outgoingOf(check).stream().filter(e -> e.kind() == EdgeKind.FALSE_BRANCH)
                .map(e -> e.target()).findFirst().orElse(null);
        if (alternate == null || alternate == latch || !body.contains(alternate)
                || graph.incomingOf(alternate).size() != 1 || !linearArm(alternate, latch, graph)
                || graph.outgoingOf(check).stream().noneMatch(e -> e.kind() == EdgeKind.TRUE_BRANCH && e.target() == shared)) {
            return null;
        }
        var yes = reachable(shared, back, body, graph);
        var no = reachable(alternate, back, body, graph);
        if (!java.util.Collections.disjoint(yes, no) || !convergesOn(yes, latch, graph) || !convergesOn(no, latch, graph)) {
            return null;
        }
        return new LatchArms(alternate, new IfInfo(first, latch, yes, no));
    }

    private static boolean convergesOn(Set<BasicBlock> arm, BasicBlock latch, ControlFlowGraph graph) {
        return !arm.isEmpty() && arm.stream().allMatch(b -> graph.outgoingOf(b).stream()
                .allMatch(e -> e.kind() != EdgeKind.EXCEPTION && (e.target() == latch
                        || arm.contains(e.target()) && e.target().startOffset() > b.startOffset())));
    }

    // 跳过异常边, 不把嵌套循环和带提前退出路径的区域当成简单菱形.
    private static boolean linearArm(BasicBlock start, BasicBlock join, ControlFlowGraph graph) {
        Set<BasicBlock> seen = new HashSet<>();
        while (start != join) {
            if (!seen.add(start)) {
                return false;
            }
            var next = graph.outgoingOf(start).stream().filter(e -> e.kind() != EdgeKind.EXCEPTION).toList();
            if (next.size() != 1) {
                return false;
            }
            start = next.getFirst().target();
        }
        return true;
    }

    /** 检查从 t 出发的所有非异常路径是否仅通向 latch(兼容单 latch 调用). */
    static boolean leadsOnlyTo(BasicBlock t, BasicBlock latch, Set<BasicBlock> body,
                               ControlFlowGraph graph, LinearIr ir,
                               Set<BasicBlock> visited) {
        return leadsOnlyTo(t, latch != null ? Set.of(latch) : Set.of(), null,
                body, graph, ir, visited);
    }

    /** 检查从 t 出发的所有非异常路径是否仅通向回边目标(纯 goto 链,无语句内容). */
    static boolean leadsOnlyTo(BasicBlock t, Set<BasicBlock> latches, BasicBlock header,
                               Set<BasicBlock> body, ControlFlowGraph graph, LinearIr ir,
                               Set<BasicBlock> visited) {
        if (!visited.add(t)) {
            return true;
        }
        if (header != null && t == header) {
            return true; // 跳回循环头 = continue
        }
        if (latches.contains(t)) {
            // latch 块本身带语句(如 iterator.remove())时不是纯 continue 桥接块
            return ir.instructionsOf(t).isEmpty();
        }
        if (!body.contains(t)) {
            return false; // 离开循环体——不是 continue
        }
        // 桥接块必须无 IR 语句(纯 goto)
        if (!ir.instructionsOf(t).isEmpty()) {
            return false;
        }
        boolean any = false;
        for (var e : graph.outgoingOf(t)) {
            if (e.kind() == EdgeKind.EXCEPTION) {
                continue;
            }
            any = true;
            if (!leadsOnlyTo(e.target(), latches, header, body, graph, ir, visited)) {
                return false;
            }
        }
        return any; // 无后继(死块)视为 true
    }


    /** 检查从 t 出发的所有非异常路径是否仅通向循环出口(纯 goto 链,无语句内容) */
    static boolean leadsOnlyToExit(BasicBlock t, Set<BasicBlock> body,
                                   Set<BasicBlock> exitTargets, ControlFlowGraph graph,
                                   LinearIr ir, Set<BasicBlock> visited) {
        if (!visited.add(t)) {
            return true;
        }
        if (!body.contains(t) || exitTargets.contains(t)) {
            return true; // 已在循环体外
        }
        if (!ir.instructionsOf(t).isEmpty()) {
            return false;
        }
        boolean any = false;
        for (var e : graph.outgoingOf(t)) {
            if (e.kind() == EdgeKind.EXCEPTION) {
                continue;
            }
            any = true;
            if (!leadsOnlyToExit(e.target(), body, exitTargets, graph, ir, visited)) {
                return false;
            }
        }
        return any;
    }

    // 只合并不执行任何业务指令的跳板, 不越过异常边或环.
    private static boolean sharesHeaderExit(BasicBlock header, BasicBlock exit, Set<BasicBlock> body,
                                            ControlFlowGraph graph) {
        var target = skipExitJumps(exit, graph);
        if (target == null || body.contains(target)) {
            return false;
        }
        return graph.outgoingOf(header).stream()
                .filter(e -> e.kind() == EdgeKind.TRUE_BRANCH || e.kind() == EdgeKind.FALSE_BRANCH)
                .anyMatch(e -> skipExitJumps(e.target(), graph) == target);
    }

    // 解析单后继纯跳转链, 遇到环返回未知.
    private static BasicBlock skipExitJumps(BasicBlock block, ControlFlowGraph graph) {
        var seen = new HashSet<BasicBlock>();
        while (LoopAnalyzer.isPureGotoBlock(block) && graph.outgoingOf(block).size() == 1) {
            var edge = graph.outgoingOf(block).getFirst();
            if (edge.kind() == EdgeKind.EXCEPTION || !seen.add(block)) {
                return null;
            }
            block = edge.target();
        }
        return block;
    }

    /** 从 t 出发的路径是否最终通向方法 RETURN(而非普通循环 break). */
    static boolean leadsOnlyToReturn(BasicBlock t, Set<BasicBlock> body,
                                     Set<BasicBlock> exitTargets, ControlFlowGraph graph,
                                     LinearIr ir, Set<BasicBlock> visited) {
        if (!visited.add(t)) {
            return true;
        }
        if (!body.contains(t) || exitTargets.contains(t)) {
            // 在循环体外:出口块含 RETURN 指令即方法返回
            return blockIsReturn(t, ir);
        }
        if (!ir.instructionsOf(t).isEmpty()) {
            return false;
        }
        boolean any = false;
        for (var e : graph.outgoingOf(t)) {
            if (e.kind() == EdgeKind.EXCEPTION) {
                continue;
            }
            any = true;
            if (!leadsOnlyToReturn(e.target(), body, exitTargets, graph, ir, visited)) {
                return false;
            }
        }
        return any;
    }

    /**
     * FALSE 分支区域(止于 stop/latch)是否存在指向 joinTarget 的边,
     * 即 FALSE 分支汇入 TRUE 目标(skip/分隔符模式).
     */
    private static boolean regionJoinsTarget(BasicBlock start, BasicBlock joinTarget,
                                             Set<BasicBlock> backTargets, Set<BasicBlock> body,
                                             ControlFlowGraph graph) {
        if (start == joinTarget || joinTarget == null) {
            return false;
        }
        Set<BasicBlock> region = new LinkedHashSet<>();
        Deque<BasicBlock> queue = new ArrayDeque<>();
        queue.add(start);
        while (!queue.isEmpty()) {
            BasicBlock cur = queue.poll();
            if (!region.add(cur)) {
                continue;
            }
            for (var e : graph.outgoingOf(cur)) {
                if (e.kind() == EdgeKind.EXCEPTION) {
                    continue;
                }
                BasicBlock t = e.target();
                // 非空 latch 也可能是公共尾部(含 iinc 和数组写入), 不能放入单条分支.
                if (t == joinTarget) {
                    return true;
                }
                if (backTargets.contains(t) || !body.contains(t)) {
                    continue;
                }
                queue.add(t);
            }
        }
        return false;
    }

    /**
     * 两分支的公共合并点:从 trueTarget/falseTarget 出发(止于 latch),首个两分支
     * 都可达的块.用于纯三元菱形检测(分支纯值汇入同一合并点).
     */
    private static BasicBlock commonMerge(BasicBlock a, BasicBlock b,
                                          Set<BasicBlock> backTargets, Set<BasicBlock> body,
                                          ControlFlowGraph graph) {
        Set<BasicBlock> reachA = reachable(a, backTargets, body, graph);
        Set<BasicBlock> reachB = reachable(b, backTargets, body, graph);
        // 按 A 的遍历序找首个同时可达块(优先 A 直接目标)
        Deque<BasicBlock> queue = new ArrayDeque<>();
        Set<BasicBlock> seen = new HashSet<>();
        queue.add(a);
        while (!queue.isEmpty()) {
            BasicBlock cur = queue.poll();
            if (!seen.add(cur)) {
                continue;
            }
            if (reachB.contains(cur) && cur != a) {
                return cur;
            }
            for (var e : graph.outgoingOf(cur)) {
                if (e.kind() == EdgeKind.EXCEPTION || backTargets.contains(e.target())
                        || !body.contains(e.target())) {
                    continue;
                }
                queue.add(e.target());
            }
        }
        // 两分支都直达同一回边目标(如值三元汇入循环尾)
        for (BasicBlock bt : backTargets) {
            if (goesToTarget(a, bt, backTargets, body, graph)
                    && goesToTarget(b, bt, backTargets, body, graph)) {
                return bt;
            }
        }
        return null;
    }

    /** 区域(从 start 止于回边目标集)是否含指向 target 的边. */
    private static boolean goesToTarget(BasicBlock start, BasicBlock target,
                                        Set<BasicBlock> backTargets,
                                        Set<BasicBlock> body, ControlFlowGraph graph) {
        Set<BasicBlock> region = reachable(start, backTargets, body, graph);
        for (BasicBlock rb : region) {
            for (var e : graph.outgoingOf(rb)) {
                if (e.kind() != EdgeKind.EXCEPTION && e.target() == target) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 从 start 出发(止于 stop 集合),可达的循环体块集合. */
    private static Set<BasicBlock> reachable(BasicBlock start, Set<BasicBlock> stops,
                                             Set<BasicBlock> body,
                                             ControlFlowGraph graph) {
        Set<BasicBlock> result = new LinkedHashSet<>();
        Deque<BasicBlock> queue = new ArrayDeque<>();
        queue.add(start);
        while (!queue.isEmpty()) {
            BasicBlock cur = queue.poll();
            if (stops.contains(cur) || !result.add(cur)) {
                continue;
            }
            for (var e : graph.outgoingOf(cur)) {
                if (e.kind() == EdgeKind.EXCEPTION || stops.contains(e.target())
                        || !body.contains(e.target())) {
                    continue;
                }
                queue.add(e.target());
            }
        }
        return result;
    }

    /** 单 stop 版 reachable(兼容 isPureBranch/leadsToPhiMerge 调用). */
    private static Set<BasicBlock> reachable(BasicBlock start, BasicBlock stop,
                                             Set<BasicBlock> body,
                                             ControlFlowGraph graph) {
        Set<BasicBlock> stops = new HashSet<>();
        if (stop != null) {
            stops.add(stop);
        }
        return reachable(start, stops, body, graph);
    }

    /** 分支区域(从 start 到 stop)是否全为无副作用指令(纯值计算). */
    private static boolean isPureBranch(BasicBlock start, BasicBlock stop,
                                        Set<BasicBlock> body,
                                        ControlFlowGraph graph, LinearIr ir) {
        Set<BasicBlock> region = reachable(start, stop, body, graph);
        for (BasicBlock rb : region) {
            for (IrInstruction i : ir.instructionsOf(rb)) {
                if (i.opcode() == IrOpcode.STORE || i.opcode() == IrOpcode.INC
                        || i.opcode() == IrOpcode.INVOKE
                        || i.opcode() == IrOpcode.NEW
                        || i.opcode() == IrOpcode.NEW_ARRAY
                        || i.opcode() == IrOpcode.FIELD_STORE
                        || i.opcode() == IrOpcode.ARRAY_STORE
                        || i.opcode() == IrOpcode.MONITOR_ENTER
                        || i.opcode() == IrOpcode.MONITOR_EXIT
                        || i.opcode() == IrOpcode.THROW
                        || i.opcode() == IrOpcode.RETURN
                        || i.opcode() == IrOpcode.CONDITION) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 分支(空块→latch)是否通向含 PHI 的合并块(值路径而非 continue):
     * 值三元(如 builder.append(cond?A:B))把 A/B 推栈后空 goto 到 latch,
     * latch 的 PHI 合并两分支值;continue 分支则无值合并.
     */
    private static boolean leadsToPhiMerge(BasicBlock start, BasicBlock latch,
                                           Set<BasicBlock> body,
                                           ControlFlowGraph graph, LinearIr ir) {
        Set<BasicBlock> region = reachable(start, latch, body, graph);
        for (BasicBlock rb : region) {
            for (IrInstruction i : ir.instructionsOf(rb)) {
                if (i.opcode() == IrOpcode.PHI) {
                    return true;
                }
            }
        }
        // 也检查 latch 自身
        for (IrInstruction i : ir.instructionsOf(latch)) {
            if (i.opcode() == IrOpcode.PHI) {
                return true;
            }
        }
        return false;
    }

    /** 块中是否含 RETURN 指令(方法出口). */
    private static boolean blockIsReturn(BasicBlock b, LinearIr ir) {
        if (b == null) {
            return false;
        }
        // RETURN 或 THROW 都是方法终止分支:循环体内 if 的该分支应结构化
        // 为 if (!cond) return/throw(而非 if (cond) break + 循环后补 throw,
        // 后者把仅条件成立才执行的 throw 变成无条件执行,语义错误).
        return ir.instructionsOf(b).stream()
                .anyMatch(i -> i.opcode() == IrOpcode.RETURN
                        || i.opcode() == IrOpcode.THROW);
    }

    /**
     * 循环正常退出的补发 return:循环头条件不成立(while 的 FALSE 分支)通向的
     * 出口块若含 RETURN 且其组已被体内分支消费(同一出口块被体内 if 的 return
     * 复用),循环后的 fallthrough return 会丢失(如 indexOf 的
     * {@code while(i>=0){...}} 后缺 {@code return ~end})——此处补发.
     * 供 reduce() 与嵌套循环路径共用.
     *
     * @return 循环后应补发的 ReturnStatement;不需要补发返回 null
     */
    static Statement loopFollowReturn(ReducerOps ops, LoopInfo loopInfo, LinearIr ir,
                                      List<BlockGroup> groups, Set<BlockGroup> consumed,
                                      ControlFlowGraph graph) {
        BasicBlock header = loopInfo != null ? loopInfo.header() : null;
        if (header == null) {
            return null;
        }
        for (var e : graph.outgoingOf(header)) {
            if (e.kind() != EdgeKind.FALSE_BRANCH) {
                continue;
            }
            BasicBlock exit = e.target();
            if (loopInfo.body().contains(exit)) {
                continue;
            }
            // 仅当出口块组已被消费(否则 reduce() 会正常发射其后的 return)
            BlockGroup g = null;
            for (BlockGroup cg : groups) {
                if (cg.blocks().contains(exit)) {
                    g = cg;
                    break;
                }
            }
            if (g == null || !consumed.contains(g)) {
                continue;
            }
            boolean hasReturn = ir.instructionsOf(exit).stream()
                    .anyMatch(i -> i.opcode() == IrOpcode.RETURN);
            if (!hasReturn) {
                continue;
            }
            return ops.translateGroup(g, ir);
        }
        return null;
    }


    /** 将已翻译的循环体包装为 LoopStatement,统一 do-while/while 判定与条件取反.
     *  <p>reduce() 主循环与 translateBranchGroup(分支体内的循环)共用此逻辑.</p>
     *
     * @param loopInfo   循环注解
     * @param body       已翻译的循环体
     * @param rawCond    提取的原始条件(可为 null)
     * @return LoopStatement,或 body 本身(体为空时)
     */
    static Statement wrapLoopStatement(ReducerOps ops, LoopInfo loopInfo, Statement body, Expression rawCond) {
        return wrapLoopStatement(ops, loopInfo, body, rawCond, true);
    }

    /** 包装循环语句;invertCondition=false 用于 while(true) 头块内含循环体语句的情形
     *  (已显式指定循环条件 true,不能再按字节码退出条件取反). */
    static Statement wrapLoopStatement(ReducerOps ops, LoopInfo loopInfo, Statement body,
                                       Expression rawCond, boolean invertCondition) {
        if (body == null || StatementUtils.isEmptyBlock(body)) {
            return body;
        }
        Expression cond = AstCleanup.simplifyCondition(rawCond);
        // do-while 检测:回边从循环头直接指向自身(自环),
        // 或循环头不以条件跳转结尾(条件是体末尾的回边).
        // 此时字节码条件跳转本身就是"满足时继续"的语义,
        // 不需要取反.
        boolean isDoWhile = loopInfo.latches().contains(loopInfo.header())
                || !headerEndsWithConditionalJump(loopInfo.header());
        if (cond != null && !isDoWhile && invertCondition) {
            // bytecode 中的条件跳转(如 ifeq/iflt)表示"满足条件时跳转到循环出口".
            // 但 Java while 循环的条件表示"满足条件时继续循环".
            // 因此需要取反:while-loop 条件 = NOT(bytecode jump condition).
            // 例如 ifeq exit 表示 value==0 时退出,while 条件应为 value!=0.
            cond = new UnExpr(UnaryOperator.NOT, cond);
            cond = AstCleanup.simplifyCondition(cond);
        }
        {
            // 循环折叠可能把预置头块(STORE 初始化)并入循环体
            // (do-while 的入口块,while 的头部折叠).被条件引用的
            // 前导变量声明必须提升到循环外——声明在体内会与外部同名
            // 变量冲突(JLS 禁止局部变量遮蔽),且每次迭代重置初始值
            // 会改变语义.仅提升条件引用的声明:条件在体内声明之前
            // 求值,源码中不可能引用体内局部,这类声明必属预置头.
            // 真正的体内局部声明(如 while(c) { int x = f(); ... })
            // 不受影响.
            Statement[] hoisted = StatementUtils.hoistConditionReferencedDeclarations(body, cond);
            if (hoisted != null && hoisted[0] != null) {
                LoopStatement inner = new LoopStatement(
                        isDoWhile ? LoopStatement.LoopKind.DO_WHILE
                                : LoopStatement.LoopKind.WHILE,
                        cond != null ? cond : new VarExpr("true"), hoisted[1]);
                StatementUtils.branch(inner, ops.currentIr(), loopInfo.header());
                return new BlockStatement(List.of(hoisted[0], inner));
            }
        }
        var loop = new LoopStatement(
                isDoWhile ? LoopStatement.LoopKind.DO_WHILE : LoopStatement.LoopKind.WHILE,
                cond != null ? cond : new VarExpr("true"), body);
        return invertCondition && rawCond != null
                ? StatementUtils.branch(loop, ops.currentIr(), loopInfo.header()) : loop;
    }


}
