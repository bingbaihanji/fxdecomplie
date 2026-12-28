package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 所有返回出口具有相同清理栈时, 从正常后缀和异常重抛链双向核对每一层. */
record DexFinallyStack(List<Layer> layers, Set<Integer> releases) {
    /** 按内到外顺序记录正常副本和异常副本, 不把多份调用标成唯一精确来源. */
    record Layer(List<Integer> copies, List<Integer> exceptional) {}

    // 只移动紧邻 return 的无返回值调用, return 只读取已计算的局部值.
    static DexFinallyStack read(DexProtectedPlan plan, DexExceptionGraph graph, BitSet normal) {
        var previous = new HashMap<Integer, Integer>();
        var targets = new HashSet<Integer>();
        var exits = new ArrayList<Integer>();
        for (var node : graph.nodes()) {
            int pc = node.pc();
            int op = plan.op(pc);
            require(op != 0x1d && op != 0x1e && op != 0x22);
            if (normal.get(pc)) {
                if (node.next().isEmpty()) {
                    require(op == 0x0f);
                    exits.add(pc);
                }
                for (int next : node.next()) {
                    previous.merge(next, pc, (a, b) -> -1);
                }
            }
            for (var h : node.handlers()) {
                require(h.type() == null && !normal.get(h.target()));
                targets.add(h.target());
            }
        }
        require(!exits.isEmpty() && !targets.isEmpty() && targets.size() <= 16);
        var releases = new HashSet<Integer>();
        var levels = new ArrayList<List<Integer>>();
        for (int i = 0; i < targets.size(); i++) {
            var copies = new ArrayList<Integer>();
            for (int j = 0; j < exits.size(); j++) {
                int pc = previous.getOrDefault(exits.get(j), -1);
                require(pc >= 0 && plan.values.call(pc) != null && releases.add(pc));
                copies.add(pc);
                exits.set(j, pc);
            }
            levels.add(List.copyOf(copies));
        }
        // 清理前所有可能失败的动作必须先到最内层, 不得有未受保护的调用.
        int inner = -1;
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if (normal.get(pc) && !releases.contains(pc) && DexExceptionGraph.canThrow(plan.op(pc))) {
                int target = target(node);
                require(target >= 0 && (inner < 0 || inner == target));
                inner = target;
            }
        }
        var layers = new ArrayList<Layer>();
        for (var copies : levels.reversed()) {
            require(targets.remove(inner));
            int outer = target(plan.nodes.get(copies.getFirst()));
            var arm = new ArrayList<Integer>();
            int action = -1;
            for (int pc = inner; ; ) {
                var node = plan.nodes.get(pc);
                require(!normal.get(pc));
                arm.add(pc);
                if (pc == inner) {
                    require(plan.op(pc) == 0x0d);
                } else if (plan.op(pc) == 0x27) {
                    require(action >= 0 && target(node) == outer);
                    require(plan.values.reference(pc, Short.toUnsignedInt(plan.words[pc]) >>> 8).equals("caught" + inner));
                    break;
                } else if (plan.op(pc) != 0) {
                    require(action < 0 && plan.values.call(pc) != null && target(node) == outer);
                    action = pc;
                }
                require(node.next().size() == 1);
                pc = node.next().getFirst();
            }
            for (int pc : copies) {
                require(target(plan.nodes.get(pc)) == outer);
                DexCleanupRegion.verifyCall(graph, plan.words, plan.values, 0, pc, action);
            }
            layers.add(new Layer(copies, List.copyOf(arm)));
            inner = outer;
        }
        require(inner < 0 && targets.isEmpty());
        return new DexFinallyStack(List.copyOf(layers), Set.copyOf(releases));
    }

    // 此路径只接受单一兜底入口, 最外层失败直接离开方法.
    private static int target(DexExceptionGraph.Node node) {
        require(node.handlers().size() <= 1);
        return node.handlers().isEmpty() ? -1 : node.handlers().getFirst().target();
    }
}
