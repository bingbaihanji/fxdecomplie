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
    /** 同一个动作在每个正常出口及异常臂中的调用位置. */
    record Action(List<Integer> copies, int exceptional) {}

    /** 动作按执行顺序排列, 其余异常臂指令映射到 finally 头. */
    record Layer(List<Action> actions, List<Integer> structural) {}

    /** 异常臂的重抛目标决定外层, 不依赖处理器在文件中的先后次序. */
    private record Arm(int entry, int outer, List<Integer> calls, List<Integer> structural) {}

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
        // 一个外层只能有一个直接内层. 从方法出口反向消费整条重抛链, 拒绝分叉和环.
        var byOuter = new HashMap<Integer, Arm>();
        for (int entry : targets) {
            var arm = readArm(plan, normal, entry);
            require(byOuter.putIfAbsent(arm.outer(), arm) == null);
        }
        var releases = new HashSet<Integer>();
        var layers = new ArrayList<Layer>();
        int inner = -1;
        while (!byOuter.isEmpty()) {
            var arm = byOuter.remove(inner);
            require(arm != null);
            // 从每条 return 同步向前匹配, 不允许跳过中间指令或从分支进入动作序列中间.
            var actions = new ArrayList<Action>();
            for (int exceptional : arm.calls().reversed()) {
                var copies = new ArrayList<Integer>();
                for (int j = 0; j < exits.size(); j++) {
                    int pc = previous.getOrDefault(exits.get(j), -1);
                    require(pc >= 0 && releases.add(pc) && target(plan.nodes.get(pc)) == arm.outer());
                    DexCleanupRegion.verifyCall(graph, plan.words, plan.values, 0, pc, exceptional);
                    copies.add(pc);
                    exits.set(j, pc);
                }
                actions.add(new Action(List.copyOf(copies), exceptional));
            }
            layers.add(new Layer(List.copyOf(actions.reversed()), arm.structural()));
            inner = arm.entry();
        }
        // 清理前所有可能失败的动作必须先到最内层, 不得有未受保护的调用.
        boolean protectedBody = false;
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if (normal.get(pc) && !releases.contains(pc) && DexExceptionGraph.canThrow(plan.op(pc))) {
                require(target(node) == inner);
                protectedBody = true;
            }
        }
        require(protectedBody);
        return new DexFinallyStack(List.copyOf(layers.reversed()), Set.copyOf(releases));
    }

    // 只接受捕获, 非空直线调用序列和原异常重抛. 每次调用失败也必须进入同一个外层.
    private static Arm readArm(DexProtectedPlan plan, BitSet normal, int entry) {
        require(plan.op(entry) == 0x0d);
        var calls = new ArrayList<Integer>();
        var structural = new ArrayList<Integer>();
        for (int pc = entry; ; ) {
            var node = plan.nodes.get(pc);
            require(!normal.get(pc));
            if (pc == entry || plan.op(pc) == 0) {
                structural.add(pc);
            } else if (plan.op(pc) == 0x27) {
                int slot = Short.toUnsignedInt(plan.words[pc]) >>> 8;
                require(!calls.isEmpty() && plan.values.reference(pc, slot).equals("caught" + entry));
                int outer = target(node);
                for (int call : calls) {
                    require(target(plan.nodes.get(call)) == outer);
                }
                structural.add(pc);
                return new Arm(entry, outer, List.copyOf(calls), List.copyOf(structural));
            } else {
                require(plan.values.call(pc) != null);
                calls.add(pc);
            }
            require(node.next().size() == 1);
            pc = node.next().getFirst();
        }
    }

    // 此路径只接受单一兜底入口, 最外层失败直接离开方法.
    private static int target(DexExceptionGraph.Node node) {
        require(node.handlers().size() <= 1);
        return node.handlers().isEmpty() ? -1 : node.handlers().getFirst().target();
    }
}
