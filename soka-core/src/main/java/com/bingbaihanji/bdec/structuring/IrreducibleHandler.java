package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.EdgeKind;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 不可归约控制流图处理器.
 *
 * <p>提供 T1/T2 可归约性检测({@link #isReducible},参照 Vineflower
 * {@code IrreducibleCFGDeobfuscator}).节点分裂(克隆多前驱块使图可归约)已尝试:
 * 分裂后图可归约,循环可结构化为 do-while,但变量生命周期错误(循环内联了
 * init 值,init 块排在循环后,重复声明)→ 静默错误输出,已回退.需更根本的
 * 方案(如 Procyon 式 labeled-goto 兜底,或重构分裂后的变量作用域).</p>
 */
public final class IrreducibleHandler {

    /**
     * 用 T1/T2 变换判定 CFG 是否可归约.
     *
     * <p>T1:删除自环;T2:合并单前驱节点.反复应用直到无可归约变换,剩余节点
     * ≤1 则可归约.仅考察常规边,异常边不参与(参照 Vineflower).</p>
     *
     * @param graph 待判定的 CFG
     * @return 可归约返回 {@code true}
     */
    public static boolean isReducible(ControlFlowGraph graph) {
        // 异常跳转不是普通循环入口. 对可达处理器独立分析, 不能因存在任一异常边就跳过整个方法.
        var roots = new ArrayDeque<BasicBlock>();
        Set<BasicBlock> scheduled = new HashSet<>();
        scheduled.add(graph.entryBlock());
        roots.add(graph.entryBlock());
        while (!roots.isEmpty()) {
            var root = roots.removeFirst();
            Map<BasicBlock, Set<BasicBlock>> preds = new HashMap<>();
            Map<BasicBlock, Set<BasicBlock>> succs = new HashMap<>();
            var pending = new ArrayDeque<BasicBlock>();
            preds.put(root, new HashSet<>());
            pending.add(root);
            while (!pending.isEmpty()) {
                var block = pending.removeFirst();
                var targets = new HashSet<BasicBlock>();
                succs.put(block, targets);
                for (var edge : graph.outgoingOf(block)) {
                    var target = edge.target();
                    if (target == graph.exitBlock()) {
                        continue;
                    }
                    if (edge.kind() == EdgeKind.EXCEPTION) {
                        if (scheduled.add(target)) {
                            roots.add(target);
                        }
                    } else if (target != block && target != root && targets.add(target)) {
                        if (!preds.containsKey(target)) {
                            preds.put(target, new HashSet<>());
                            pending.add(target);
                        }
                        preds.get(target).add(block);
                    }
                }
            }
            if (!reduce(preds, succs)) {
                return false;
            }
        }
        return true;
    }

    /** T1 忽略自环和回到根的边. T2 合并单前驱并只重新检查受影响的后继. */
    private static boolean reduce(Map<BasicBlock, Set<BasicBlock>> preds, Map<BasicBlock, Set<BasicBlock>> succs) {
        var queue = new ArrayDeque<BasicBlock>();
        preds.forEach((block, parents) -> {
            if (parents.size() == 1) {
                queue.add(block);
            }
        });
        while (!queue.isEmpty()) {
            var block = queue.removeFirst();
            var parents = preds.remove(block);
            if (parents == null) {
                continue;
            }
            var parent = parents.iterator().next();
            var targets = succs.get(parent);
            targets.remove(block);
            for (var next : succs.remove(block)) {
                var incoming = preds.get(next);
                incoming.remove(block);
                if (parent != next) {
                    incoming.add(parent);
                    targets.add(next);
                }
                if (incoming.size() == 1) {
                    queue.add(next);
                }
            }
        }
        return preds.size() == 1;
    }

    /**
     * 处理不可归约的控制流图.
     *
     * @param graph 原始 CFG
     * @return 处理后的 CFG
     * @deprecated 该方法为透传占位,当前不再被任何代码调用;不可归约 CFG
     *             的降级输出由 {@code ControlFlowStructurer} 的扁平
     *             labeled-goto 回退实现.
     */
    @Deprecated
    public ControlFlowGraph handle(ControlFlowGraph graph) {
        return graph;
    }
}
