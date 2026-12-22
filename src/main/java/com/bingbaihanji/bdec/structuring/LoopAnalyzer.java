package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.DominatorTree;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.cfg.PostDominatorTree;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 循环分析器,通过支配树回边分析检测 CFG 中的自然循环.
 *
 * <p>回边定义:边 N → H 满足 H 支配 N(H dominates N).
 * 其中 H 为循环头(loop header),N 为循环尾(loop latch).
 */
public final class LoopAnalyzer {

    /**
     * 将循环列表按最内层优先排序(循环体最小的排在前面).
     *
     * @param loops 原始循环列表
     * @return 最内层优先排序后的列表
     */
    public static List<LoopInfo> sortInnermostFirst(List<LoopInfo> loops) {
        List<LoopInfo> sorted = new ArrayList<>(loops);
        sorted.sort(Comparator.comparingInt(l -> l.body().size()));
        return sorted;
    }

    /**
     * 分析控制流图中所有自然循环.
     *
     * <p>遍历图中所有边,通过支配树检测回边.
     * 返回按最内层优先排序的循环列表,ControlFlowStructurer 将按顺序折叠
     *(内层先于外层),从而正确处理嵌套关系.
     *
     * @param graph   控制流图
     * @param domTree 支配树
     * @return 最内层优先排序的 LoopInfo 列表
     */
    public List<LoopInfo> analyze(ControlFlowGraph graph, DominatorTree domTree) {
        // 同一循环头可能有多条回边(如 for 循环的 continue 块与正常迭代块分别 goto 头),
        // 自然循环须按头合并:body 取并集,latches 汇总全部回边块.
        java.util.Map<BasicBlock, LoopInfo> loopsByHeader = new java.util.LinkedHashMap<>();
        PostDominatorTree postDom = PostDominatorTree.compute(graph);

        for (BasicBlock block : graph.blocks()) {
            if (block == graph.entryBlock() || block == graph.exitBlock()) {
                continue;
            }
            for (var edge : graph.outgoingOf(block)) {
                // 异常边不参与自然循环回边检测.
                // 处理器块常因异常范围覆盖自身而带有 EXCEPTION 自环
                //(例如 catch Throwable 的处理器体),将其识别为循环
                // 会在折叠时破坏 try-catch 结构.
                if (edge.kind() == EdgeKind.EXCEPTION) {
                    continue;
                }
                BasicBlock succ = edge.target();
                if (domTree.dominates(succ, block)) {
                    // 发现回边:block(N) → succ(H)
                    LoopInfo loop = extractNaturalLoop(succ, block, graph, domTree, postDom);
                    LoopInfo existing = loopsByHeader.get(succ);
                    if (existing == null) {
                        loopsByHeader.put(succ, loop);
                    } else {
                        Set<BasicBlock> mergedBody = new LinkedHashSet<>(existing.body());
                        mergedBody.addAll(loop.body());
                        Set<BasicBlock> mergedLatches = new LinkedHashSet<>(existing.latches());
                        mergedLatches.addAll(loop.latches());
                        Set<BasicBlock> mergedExits = new HashSet<>();
                        for (BasicBlock b : mergedBody) {
                            for (BasicBlock s2 : graph.successorsOf(b)) {
                                if (!mergedBody.contains(s2)) {
                                    mergedExits.add(b);
                                }
                            }
                        }
                        loopsByHeader.put(succ, new LoopInfo(succ, mergedLatches,
                                mergedBody, mergedExits));
                    }
                }
            }
        }
        // 返回最内层优先排序的循环列表.ControlFlowStructurer 按此顺序折叠,
        // 确保嵌套循环的内层先于外层被处理.
        return sortInnermostFirst(new ArrayList<>(loopsByHeader.values()));
    }

    /** 基本块是否为空或仅含无条件 goto(无实际 IR 语句). */
    private static boolean isPureGotoBlock(BasicBlock b) {
        if (b.instructions().isEmpty()) {
            return true;
        }
        for (var insn : b.instructions()) {
            int op = insn.opcode();
            if (op != 167 && op != 200) { // GOTO / GOTO_W
                return false;
            }
        }
        return true;
    }

    /**
     * 提取由给定头块和尾块定义的自然循环.
     *
     * <p>循环体 = 头块 + 所有反向到达尾块(不含头块)的前驱节点.
     *
     * @param header  循环头块
     * @param latch   循环尾块
     * @param graph   控制流图
     * @param domTree 支配树
     * @return 提取的自然循环信息
     */
    private LoopInfo extractNaturalLoop(BasicBlock header, BasicBlock latch,
                                        ControlFlowGraph graph, DominatorTree domTree,
                                        PostDominatorTree postDom) {
        Set<BasicBlock> body = new LinkedHashSet<>();
        body.add(header);

        if (!header.equals(latch)) {
            Deque<BasicBlock> worklist = new ArrayDeque<>();
            worklist.push(latch);
            while (!worklist.isEmpty()) {
                BasicBlock curr = worklist.pop();
                if (!body.add(curr)) {
                    continue;
                }
                // 循环体只沿非异常边反向扩展——异常前驱不属于循环体
                for (var predEdge : graph.incomingOf(curr)) {
                    if (predEdge.kind() == EdgeKind.EXCEPTION) {
                        continue;
                    }
                    BasicBlock pred = predEdge.source();
                    if (!body.contains(pred)) {
                        worklist.push(pred);
                    }
                }
            }
        }

        // 扩展 break/return 路径块:自然循环(仅含可达回边的块)不包含只从循环体
        // 分支离开的块(如 for(...) { if (cond) { ...; break; } } 或
        // if (match) { setText(); return; } 的返回路径).这些块被 header 支配、
        // 且不是循环正常出口 follow 之后的代码,属于循环体语义范围;漏掉会把
        // break/return 前的语句错误地移到循环之外或被误当普通 break.
        BasicBlock follow = postDom.immediatePostDominator(header);
        if (follow == graph.exitBlock() || follow == header) {
            follow = null;
        }
        // 循环正常出口目标(循环头非异常边直接指向循环体外的块)属于循环之后的
        // 延续代码,不能纳入循环体(否则 break 目标/循环后续 return 会被吞入).
        Set<BasicBlock> headerExitTargets = new HashSet<>();
        for (var e : graph.outgoingOf(header)) {
            if (e.kind() == EdgeKind.EXCEPTION) {
                continue;
            }
            BasicBlock t = e.target();
            if (t != graph.exitBlock() && !body.contains(t)) {
                headerExitTargets.add(t);
            }
        }
        Deque<BasicBlock> expand = new ArrayDeque<>();
        for (BasicBlock b : body) {
            if (b != header) {
                expand.add(b);
            }
        }
        while (!expand.isEmpty()) {
            BasicBlock b = expand.poll();
            for (var e : graph.outgoingOf(b)) {
                if (e.kind() == EdgeKind.EXCEPTION) {
                    continue;
                }
                BasicBlock t = e.target();
                if (t == graph.exitBlock() || t == header || body.contains(t)) {
                    continue;
                }
                if (headerExitTargets.contains(t)) {
                    continue;
                }
                // 纯 goto 桥接块若直接指向循环正常出口(如 break 的空桥接块),
                // 保留在循环体外作为 break 目标,不纳入循环体.
                if (isPureGotoBlock(t)) {
                    boolean leadsNormalExit = false;
                    for (var e2 : graph.outgoingOf(t)) {
                        if (e2.kind() != EdgeKind.EXCEPTION
                                && headerExitTargets.contains(e2.target())) {
                            leadsNormalExit = true;
                            break;
                        }
                    }
                    if (leadsNormalExit) {
                        continue;
                    }
                }
                if (follow != null && (t == follow || domTree.dominates(follow, t))) {
                    continue;
                }
                if (domTree.dominates(header, t)) {
                    body.add(t);
                    expand.add(t);
                }
            }
        }

        // 收集循环出口块:循环体内某块的后继不在循环体中的情况
        Set<BasicBlock> exits = new HashSet<>();
        for (BasicBlock b : body) {
            for (BasicBlock succ : graph.successorsOf(b)) {
                if (!body.contains(succ)) {
                    exits.add(b);
                }
            }
        }

        return new LoopInfo(header, Set.of(latch), body, exits);
    }
}
