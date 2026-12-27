package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.cfg.PostDominatorTree;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.LinearIr;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 结构化区域翻译器——将 switch case 区域或异常处理器/finally 区域内的
 * CFG 子区域翻译为语句列表.
 *
 * <p>支持线性序列、条件块 if/else(按后支配树计算汇合点)、循环、
 * 嵌套 switch 与嵌套 try-catch;switch 专用翻译与 try 处理器区域翻译
 * 共用同一套区域遍历逻辑,避免各自维护一份近似实现.</p>
 */
final class RegionTranslator {

    private RegionTranslator() {}

    /**
     * 翻译区域内的控制流(线性序列 + if/else + 汇合点后续 + 嵌套结构).
     *
     * <p>条件块按 CFG 边确定 THEN/ELSE 分支,并用后支配树计算汇合点(follow):
     * 若某一分支直接跳到 follow,则该分支为空、另一分支是单分支体(if-then);
     * 两分支都是纯值块(条件表达式三元)时不发射空 if,由 follow 块的
     * PHI 翻译还原为三元表达式;if 处理完后继续翻译 follow 及其后续语句,
     * 不能丢失汇合块(如 switch case 内的 CircleGeo 构造与收尾代码).</p>
     *
     * @param ops     归约回调
     * @param entry   区域入口块
     * @param region  区域块集合
     * @param ir      线性 IR
     * @param graph   控制流图
     * @param visited 已访问块集合(原地更新)
     * @param postDom 后支配树,可为 null
     * @param stopAt  停止块,可为 null
     * @return 翻译后的语句列表
     */
    static List<Statement> translateRegion(ReducerOps ops, BasicBlock entry,
                                           Set<BasicBlock> region, LinearIr ir,
                                           ControlFlowGraph graph,
                                           Set<BasicBlock> visited,
                                           PostDominatorTree postDom,
                                           BasicBlock stopAt) {
        return translateRegion(ops, entry, region, ir, graph, visited, postDom, stopAt,
                Set.of());
    }

    private static List<Statement> translateRegion(ReducerOps ops, BasicBlock entry,
                                                   Set<BasicBlock> region, LinearIr ir,
                                                   ControlFlowGraph graph,
                                                   Set<BasicBlock> visited,
                                                   PostDominatorTree postDom,
                                                   BasicBlock stopAt,
                                                   Set<BasicBlock> excludedTryEntries) {
        List<Statement> result = new ArrayList<>();
        BasicBlock cur = entry;
        while (cur != null && cur != stopAt && region.contains(cur)) {
            if (!visited.add(cur)) {
                break;
            }
            // 处理器/finally 区域内的嵌套 try-catch:按嵌套 TryCatchInfo 还原
            // 为 TryStatement(含 catch/finally 结构化翻译),避免被线性平铺.
            TryCatchInfo nestedTry = excludedTryEntries.contains(cur)
                    ? null : findNestedTryEntry(ops, cur, region, ir);
            if (nestedTry != null) {
                Set<BasicBlock> nestedTryRegion = new LinkedHashSet<>(nestedTry.tryBlocks());
                List<IrInstruction> nestedInsns = TryRegionAnalyzer.handlerInstructions(nestedTry, ir);
                if (TryRegionAnalyzer.isFinallyHandler(nestedTry, nestedInsns)) {
                    nestedTryRegion.addAll(TryRegionAnalyzer.finallyExitBlocks(nestedTry, ir));
                }
                Set<BasicBlock> innerExcluded = new HashSet<>(excludedTryEntries);
                innerExcluded.add(cur);
                List<Statement> tryStmts = translateRegion(ops, cur, nestedTryRegion,
                        ir, graph, new HashSet<>(), postDom, null, innerExcluded);
                Statement tryBody = tryStmts.isEmpty()
                        ? new BlockStatement(List.of()) : StatementUtils.blockOf(tryStmts);
                result.add(TryTranslator.buildTryCatch(ops, nestedTry, tryBody, ir));
                visited.addAll(nestedTry.tryBlocks());
                visited.addAll(nestedTryRegion);
                Set<BasicBlock> nestedHandlers = TryRegionAnalyzer.handlerRegion(nestedTry, ir);
                visited.addAll(nestedHandlers);
                int maxOffset = nestedTryRegion.stream()
                        .mapToInt(BasicBlock::startOffset).max().orElse(cur.startOffset());
                for (BasicBlock hb : nestedHandlers) {
                    maxOffset = Math.max(maxOffset, hb.startOffset());
                }
                cur = nextRegionBlockByOffset(region, visited, stopAt, maxOffset);
                continue;
            }
            // 处理器/finally 区域内的嵌套 switch:复用 switch 翻译器构建
            // case 结构,并继续翻译 switch 之后的汇合/剩余块.
            SwitchInfo regionSwitch = ops.switchAnnotation(cur);
            if (regionSwitch != null && regionSwitch.header() != null
                    && regionSwitch.header().id() == cur.id()
                    && regionContainsSwitch(regionSwitch, region)) {
                BlockGroup swGroup = new BlockGroup(cur);
                Statement swStmt = SwitchTranslator.buildSwitch(ops, regionSwitch, swGroup, ir,
                        List.of(swGroup), new HashSet<>(), graph);
                if (swStmt != null) {
                    result.add(swStmt);
                    visited.add(cur);
                    int maxOffset = cur.startOffset();
                    for (Set<BasicBlock> bodies : regionSwitch.caseBodies().values()) {
                        visited.addAll(bodies);
                        for (BasicBlock b : bodies) {
                            maxOffset = Math.max(maxOffset, b.startOffset());
                        }
                    }
                    visited.addAll(regionSwitch.defaultBody());
                    for (BasicBlock b : regionSwitch.defaultBody()) {
                        maxOffset = Math.max(maxOffset, b.startOffset());
                    }
                    BasicBlock swFollow = SwitchTranslator.detectSwitchFollow(regionSwitch, graph);
                    if (swFollow != null && swFollow != stopAt && region.contains(swFollow)
                            && !visited.contains(swFollow)) {
                        cur = swFollow;
                    } else {
                        cur = nextRegionBlockByOffset(region, visited, stopAt, maxOffset);
                    }
                    continue;
                }
            }
            // 处理器/finally 区域内的循环(如 finally 中 for-each 清理循环):
            // 按 LoopInfo 还原为循环语句,而非退化成单次 if.
            LoopInfo regionLoop = ops.loopAnnotation(cur);
            if (regionLoop != null && regionLoop.header() == cur
                    && region.containsAll(regionLoop.body())) {
                List<BasicBlock> ordered = new ArrayList<>(region);
                ordered.sort(Comparator.comparingInt(BasicBlock::startOffset));
                List<BlockGroup> loopGroups = new ArrayList<>();
                for (BasicBlock rb : ordered) {
                    loopGroups.add(new BlockGroup(rb));
                }
                Set<BlockGroup> loopConsumed = new HashSet<>();
                Statement loopBody = LoopTranslator.translateLoopBodyStructured(ops, regionLoop,
                        loopGroups, ir, loopConsumed, graph, null);
                if (loopBody != null && !StatementUtils.isEmptyBlock(loopBody)) {
                    boolean infiniteHeader = LoopTranslator.headerContainsBodyStatements(ops,
                            new BlockGroup(cur), ir);
                    Expression loopCond = infiniteHeader
                            ? new LitExpr(true, JavaType.BOOLEAN)
                            : AstCleanup.simplifyCondition(
                            ops.extractCondition(new BlockGroup(cur), ir));
                    result.add(LoopTranslator.wrapLoopStatement(ops, regionLoop, loopBody,
                            loopCond, !infiniteHeader));
                    visited.addAll(regionLoop.body());
                    visited.addAll(regionLoop.latches());
                    // 继续翻译循环之后的剩余区域块(按偏移取下一块)
                    int maxOffset = cur.startOffset();
                    for (BasicBlock lb : regionLoop.body()) {
                        maxOffset = Math.max(maxOffset, lb.startOffset());
                    }
                    BasicBlock next = null;
                    for (BasicBlock rb : ordered) {
                        if (!visited.contains(rb) && rb != stopAt
                                && rb.startOffset() > maxOffset) {
                            next = rb;
                            break;
                        }
                    }
                    cur = next;
                    continue;
                }
            }
            boolean hasCond = ir.instructionsOf(cur).stream()
                    .anyMatch(i -> i.opcode() == IrOpcode.CONDITION);
            if (!hasCond) {
                result.addAll(ops.translateBlockGroup(new BlockGroup(cur), ir));
                cur = nextCaseBlock(cur, region, graph, visited, stopAt);
                continue;
            }
            // 条件块:条件前的语句 + 基于 CFG 边的 if 结构
            result.addAll(ops.translateHeaderNonCondition(new BlockGroup(cur), ir));
            Expression cond = AstCleanup.simplifyCondition(ops.extractConditionFromHeader(cur, ir));
            BasicBlock trueSucc = null;
            BasicBlock falseSucc = null;
            List<BasicBlock> succs = new ArrayList<>();
            for (var e : graph.outgoingOf(cur)) {
                if (e.kind() == EdgeKind.EXCEPTION) {
                    continue;
                }
                BasicBlock t = e.target();
                if (t == graph.exitBlock()) {
                    continue;
                }
                if (!succs.contains(t)) {
                    succs.add(t);
                }
                if (e.kind() == EdgeKind.TRUE_BRANCH) {
                    trueSucc = t;
                } else if (e.kind() == EdgeKind.FALSE_BRANCH) {
                    falseSucc = t;
                }
            }
            // 缺失一侧分支边时用剩余后继补齐
            if (trueSucc == null && falseSucc != null) {
                for (BasicBlock s : succs) {
                    if (s != falseSucc) {
                        trueSucc = s;
                        break;
                    }
                }
            } else if (falseSucc == null && trueSucc != null) {
                for (BasicBlock s : succs) {
                    if (s != trueSucc) {
                        falseSucc = s;
                        break;
                    }
                }
            }
            if (cond == null || (trueSucc == null && falseSucc == null)) {
                cur = nextCaseBlock(cur, region, graph, visited, stopAt);
                continue;
            }
            BasicBlock follow = postDom != null ? postDom.immediatePostDominator(cur) : null;
            if (follow == graph.exitBlock() || follow == cur) {
                follow = null;
            }
            boolean trueIsFollow = follow != null && trueSucc == follow;
            boolean falseIsFollow = follow != null && falseSucc == follow;
            if (trueIsFollow || falseIsFollow) {
                // 一侧直达汇合点(follow):另一侧是条件分支体,if 后继续翻译 follow.
                BasicBlock bodyEntry = trueIsFollow ? falseSucc : trueSucc;
                if (bodyEntry != null && bodyEntry != follow && region.contains(bodyEntry)) {
                    List<Statement> body = translateRegion(ops, bodyEntry, region,
                            ir, graph, visited, postDom, follow, excludedTryEntries);
                    if (!body.isEmpty()) {
                        Expression branchCond = trueIsFollow
                                ? AstCleanup.negateCond(cond) : cond;
                        result.add(StatementUtils.branch(new IfStatement(branchCond,
                                StatementUtils.blockOf(body), null), ir, cur));
                    }
                }
            } else {
                BasicBlock branchStop = follow != null ? follow : stopAt;
                boolean tIn = trueSucc != null && region.contains(trueSucc);
                boolean fIn = falseSucc != null && region.contains(falseSucc);
                List<Statement> thenB = tIn
                        ? translateRegion(ops, trueSucc, region, ir, graph,
                        visited, postDom, branchStop, excludedTryEntries)
                        : List.of();
                List<Statement> elseB = fIn
                        ? translateRegion(ops, falseSucc, region, ir, graph,
                        visited, postDom, branchStop, excludedTryEntries)
                        : List.of();
                // 两分支均无语句时是纯值三元(值经 follow 的 PHI 汇合),
                // 不发射空 if,后续 follow 块翻译时由 PHI 还原为三元表达式.
                if (!thenB.isEmpty() || !elseB.isEmpty()) {
                    Statement thenStmt = StatementUtils.blockOf(thenB);
                    Statement elseStmt = elseB.isEmpty()
                            ? null : StatementUtils.blockOf(elseB);
                    result.add(StatementUtils.branch(new IfStatement(cond, thenStmt, elseStmt), ir, cur));
                }
            }
            cur = (follow != null && follow != stopAt && region.contains(follow)) ? follow : null;
        }
        return result;
    }

    /** 查找以 cur 为入口且完全位于 region 内的嵌套 try 区域(排除合成清理处理器). */
    private static TryCatchInfo findNestedTryEntry(ReducerOps ops, BasicBlock cur,
                                                   Set<BasicBlock> region, LinearIr ir) {
        List<TryCatchInfo> all = ops.tryCatchAnnotations();
        for (TryCatchInfo tci : all) {
            if (tci.tryBlocks().isEmpty() || tci.handlerBlock() == null) {
                continue;
            }
            if (!region.containsAll(tci.tryBlocks()) || !region.contains(tci.handlerBlock())) {
                continue;
            }
            // 处理器正常路径本身回到保护入口时, 这是重试边, 不能再次递归展开同一处理器.
            if (TryRegionAnalyzer.handlerRegion(tci, ir).contains(cur)) {
                continue;
            }
            BasicBlock entry = null;
            for (BasicBlock b : tci.tryBlocks()) {
                if (entry == null || b.startOffset() < entry.startOffset()) {
                    entry = b;
                }
            }
            if (entry == null || entry.id() != cur.id()) {
                continue;
            }
            // try-with-resources 合成 close/addSuppressed 处理器嵌套在另一 try 内,
            // 不是源码层面的独立 try,跳过.
            if (isInternalCleanupHandler(tci, all)) {
                continue;
            }
            // try-with-resources 合成 close/addSuppressed 子 try 的处理器含
            // addSuppressed,交由资源重写器统一还原,不在此包装为嵌套 try.
            if (isSyntheticCleanupTry(tci, ir)) {
                continue;
            }
            return tci;
        }
        return null;
    }

    /** 判断 try 是否为 javac try-with-resources 合成的 close/addSuppressed 清理块. */
    private static boolean isSyntheticCleanupTry(TryCatchInfo tci, LinearIr ir) {
        if (!TryRegionAnalyzer.isCatchAll(tci)) {
            return false;
        }
        for (IrInstruction insn : TryRegionAnalyzer.handlerInstructions(tci, ir)) {
            if (insn.opcode() == IrOpcode.INVOKE
                    && "addSuppressed".equals(insn.nameHint())) {
                return true;
            }
        }
        return false;
    }

    /** 判断 catch-all 处理器是否完全嵌套在另一 try 区域内(合成清理链). */
    private static boolean isInternalCleanupHandler(TryCatchInfo tci,
                                                    List<TryCatchInfo> all) {
        if (!TryRegionAnalyzer.isCatchAll(tci)) {
            return false;
        }
        for (TryCatchInfo other : all) {
            if (other == tci) {
                continue;
            }
            if (other.tryBlocks().contains(tci.handlerBlock())
                    && other.tryBlocks().containsAll(tci.tryBlocks())) {
                return true;
            }
        }
        return false;
    }

    /** switch 所有 case/default 体是否都位于给定区域内. */
    private static boolean regionContainsSwitch(SwitchInfo info, Set<BasicBlock> region) {
        for (Set<BasicBlock> body : info.caseBodies().values()) {
            if (!region.containsAll(body)) {
                return false;
            }
        }
        return region.containsAll(info.defaultBody());
    }

    /** 按起始偏移选择区域中尚未访问的下一个块(优先 minOffset 之后,兜底最早块). */
    private static BasicBlock nextRegionBlockByOffset(Set<BasicBlock> region,
                                                      Set<BasicBlock> visited,
                                                      BasicBlock stopAt,
                                                      int minOffset) {
        BasicBlock next = null;
        for (BasicBlock b : region) {
            if (visited.contains(b) || b == stopAt) {
                continue;
            }
            if (b.startOffset() <= minOffset) {
                continue;
            }
            if (next == null || b.startOffset() < next.startOffset()) {
                next = b;
            }
        }
        if (next != null) {
            return next;
        }
        for (BasicBlock b : region) {
            if (visited.contains(b) || b == stopAt) {
                continue;
            }
            if (next == null || b.startOffset() < next.startOffset()) {
                next = b;
            }
        }
        return next;
    }

    /** 取当前块在区域内尚未访问的下一个后继(异常边/汇合终止块除外). */
    private static BasicBlock nextCaseBlock(BasicBlock cur, Set<BasicBlock> region,
                                            ControlFlowGraph graph, Set<BasicBlock> visited,
                                            BasicBlock stopAt) {
        BasicBlock chosen = null;
        for (var e : graph.outgoingOf(cur)) {
            if (e.kind() == EdgeKind.EXCEPTION) {
                continue;
            }
            BasicBlock t = e.target();
            if (t == stopAt || !region.contains(t) || visited.contains(t)) {
                continue;
            }
            if (chosen == null || t.startOffset() < chosen.startOffset()) {
                chosen = t;
            }
        }
        return chosen;
    }
}
