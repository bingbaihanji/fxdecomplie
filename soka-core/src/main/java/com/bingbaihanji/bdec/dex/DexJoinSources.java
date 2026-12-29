package com.bingbaihanji.bdec.dex;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 汇合点使用真实到达定义. 只有需要类型证据时才穿透复制链, 同一方法共享展开预算. */
final class DexJoinSources {
    private final DexExceptionSsa reaching;
    private final Map<Integer, Integer> moves;
    private final Set<Integer> constants;
    private final short[] words;
    private int joinBudget = 65_536;

    DexJoinSources(DexExceptionSsa reaching, Map<Integer, Integer> moves, Set<Integer> constants, short[] words) {
        this.words = words;
        this.reaching = reaching;
        this.moves = moves;
        this.constants = constants;
    }

    // 仅为真正跨轮的算术更新切换到区域发射器, 不把任意同槽常量重定义当作归纳变量.
    boolean hasCarriedValue(int header, int slot) {
        var sources = reaching.sources(header, slot);
        return sources.stream().anyMatch(pc -> pc >= header && !constants.contains(pc));
    }

    // 前向有名块内可能有独立返回路径, 这些路径上的覆盖不能污染块出口.
    boolean definedSince(int pc, int slot, int start) {
        return reaching.sources(pc, slot).stream().anyMatch(source -> source >= start);
    }

    // 入口上缺失定义或存在宽度冲突时, 不能生成 Java 局部变量.
    void verifyLive(int pc, int slot) {
        require(!reaching.sources(pc, slot).isEmpty());
    }

    // 只追踪关系分支的显式操作数, 判等和判空不能作为整数用途的证据.
    Set<Integer> orderedSources(DexExceptionGraph graph, short[] words, int registers) {
        if (constants.isEmpty()) {
            return Set.of();
        }
        var sources = new HashSet<Integer>();
        for (var node : graph.nodes()) {
            int pc = node.pc();
            int op = words[pc] & 255;
            if (op >= 0x34 && op <= 0x37 || op >= 0x3a && op <= 0x3d) {
                var test = DexCondition.readSigned(words, pc, registers).orElseThrow(IllegalArgumentException::new);
                sources.addAll(origins(pc, test.left()));
                if (test.right() >= 0) {
                    sources.addAll(origins(pc, test.right()));
                }
            }
        }
        return sources;
    }

    // 跨复制链统一提取合流来源, 不以第一条边推断布尔或引用类型.
    Set<Integer> origins(int pc, int slot) {
        return origins(pc, slot, false);
    }

    // 判空不产生显式类型约束, 因此引用合流本身就必须逐条核准 move-object.
    Set<Integer> referenceOrigins(int pc, int slot) {
        return origins(pc, slot, true);
    }

    private Set<Integer> origins(int pc, int slot, boolean reference) {
        var pending = new ArrayDeque<>(reaching.sources(pc, slot));
        var seen = new HashSet<Integer>();
        var origins = new HashSet<Integer>();
        while (!pending.isEmpty()) {
            require(--joinBudget >= 0);
            int definition = pending.removeFirst();
            if (!seen.add(definition)) {
                continue;
            }
            if (moves.containsKey(definition)) {
                require(!reference || (words[definition] & 255) >= 7);
                var sources = reaching.sources(definition, moves.get(definition));
                require(sources.size() <= joinBudget - pending.size());
                pending.addAll(sources);
            } else {
                origins.add(definition);
            }
        }
        require(!origins.isEmpty());
        return origins;
    }
}
