package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.List;

/** 只在完整的正常控制流上证明指令支配关系, 对外使用代码单元 PC. */
final class DexRegionGraph {
    // 每轮按实际传播的边数计费, 限制复杂回边造成的重复求交.
    private static final int MAX_WORK = 65_536;

    // 位集使用稠密序号, 不按最大地址分配空间.
    private final int[] pcs;
    // 每条指令的支配者, 包含自身.
    private final BitSet[] dom;
    // 每条指令的后支配者, 包含自身.
    private final BitSet[] post;
    // 最近真后支配的真实地址, 不包含虚拟汇点.
    private final int[] joins;

    /** 拒绝异常分派和入口不可达的指令, 避免遗漏区域的其他入口. */
    DexRegionGraph(DexExceptionGraph graph) {
        require(graph != null && !graph.nodes().isEmpty() && graph.nodes().size() <= DexIntGraph.MAX_INSTRUCTIONS);
        var nodes = graph.nodes();
        int size = nodes.size();
        pcs = new int[size];
        var next = new ArrayList<List<Integer>>(size);
        var previous = new ArrayList<List<Integer>>(size);
        var exits = new ArrayList<Integer>();
        long end = 0;
        for (int i = 0; i < size; i++) {
            var node = nodes.get(i);
            require(node.pc() >= end && node.width() > 0 && node.next().size() <= 2 && node.handlers().isEmpty());
            end = (long) node.pc() + node.width();
            require(end <= (long) Integer.MAX_VALUE + 1);
            pcs[i] = node.pc();
            previous.add(new ArrayList<>());
        }
        require(pcs[0] == 0);
        for (int i = 0; i < size; i++) {
            var targets = nodes.get(i).next().stream().map(this::index).toList();
            next.add(targets);
            if (targets.isEmpty()) {
                exits.add(i);
            }
            for (int target : targets) {
                previous.get(target).add(i);
            }
        }

        dom = new BitSet[size];
        propagate(next, dom, List.of(0));
        for (var set : dom) {
            require(set != null);
        }
        // 省略所有出口共有的虚拟汇点位, 每个真实出口只以自身开始.
        post = new BitSet[size];
        propagate(previous, post, exits);
        // 无法退出的指令只证明自身, 再反传一次以免混合分支漏掉闭环路径.
        var trapped = new ArrayList<Integer>();
        for (int i = 0; i < size; i++) {
            if (post[i] == null) {
                trapped.add(i);
            }
        }
        propagate(previous, post, trapped);
        joins = findJoins();
    }

    /** 从入口到 other 的所有路径是否都经过 pc. */
    boolean dominates(int pc, int other) {
        return dom[index(other)].get(index(pc));
    }

    /** 从 other 到出口是否必经 pc, 闭环不提供额外证明. */
    boolean postDominates(int pc, int other) {
        return post[index(other)].get(index(pc));
    }

    /** 返回最近真后支配的 PC, 只有虚拟汇点或无法退出时返回 -1. */
    int join(int pc) {
        return joins[index(pc)];
    }

    // 正向和反向共用工作队列. 首次到达时复制路径, 后续只保留各路径共有的位.
    private static void propagate(List<List<Integer>> edges, BitSet[] sets, List<Integer> roots) {
        var pending = new LinkedHashSet<>(roots);
        for (int root : roots) {
            sets[root] = new BitSet(sets.length);
            sets[root].set(root);
        }
        int remaining = MAX_WORK;
        while (!pending.isEmpty()) {
            int from = pending.removeFirst();
            for (int to : edges.get(from)) {
                require(--remaining >= 0);
                BitSet current = sets[to];
                if (current == null) {
                    sets[to] = (BitSet) sets[from].clone();
                    sets[to].set(to);
                } else {
                    int count = current.cardinality();
                    current.and(sets[from]);
                    current.set(to);
                    if (current.cardinality() == count) {
                        continue;
                    }
                }
                pending.add(to);
            }
        }
    }

    // 真后支配者构成一条祖先链, 直接父节点的集合恰好少自身这一位.
    private int[] findJoins() {
        int[] depths = Arrays.stream(post).mapToInt(BitSet::cardinality).toArray();
        int[] result = new int[pcs.length];
        Arrays.fill(result, -1);
        for (int i = 0; i < pcs.length; i++) {
            for (int j = post[i].nextSetBit(0); j >= 0; j = post[i].nextSetBit(j + 1)) {
                if (depths[j] == depths[i] - 1) {
                    result[i] = pcs[j];
                    break;
                }
            }
        }
        return result;
    }

    // 只接受真实指令起点.
    private int index(int pc) {
        int i = Arrays.binarySearch(pcs, pc);
        require(i >= 0);
        return i;
    }
}
