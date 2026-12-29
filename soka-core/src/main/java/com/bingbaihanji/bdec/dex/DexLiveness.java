package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexTypeConstraints.Use;

import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 一个方法的指令入口活跃解. 仅在约束求解补齐全部读取后构建, 不向发射器泄露可变位集. */
final class DexLiveness {
    // 给异常边和回边的不动点计算设置统一预算.
    private static final int MAX_WORK = 65_536;
    private final Map<Integer, BitSet> inputs;
    private final BitSet unused = new BitSet();

    DexLiveness(DexExceptionGraph graph, short[] words, int registers, Map<Integer, Integer> moves,
                Map<Integer, Integer> writes, Set<Integer> wideWrites, List<Use> uses) {
        inputs = solve(graph, words, registers, moves, writes, wideWrites, uses);
        for (var node : graph.nodes()) {
            int pc = node.pc();
            Integer dest = writes.get(pc);
            if (dest == null || node.next().size() != 1 || !DexEffects.of(words[pc] & 255).discardable()) {
                continue;
            }
            // 只消除没有任何后继读取的定义, 包括后续抛出点的异常前值.
            var live = inputs.get(node.next().getFirst());
            if (!live.get(dest) && (!wideWrites.contains(pc) || !live.get(dest + 1))) {
                unused.set(pc);
            }
        }
    }

    // 死定义判定保留原始 PC, 不改变槽覆盖和定位.
    boolean unusedPureDefinition(int pc) {
        return unused.get(pc);
    }

    boolean hasEntry(int pc) {
        return inputs.containsKey(pc);
    }

    boolean isLive(int pc, int slot) {
        return at(pc).get(slot);
    }

    boolean intersects(int pc, BitSet writes) {
        return at(pc).intersects(writes);
    }

    // 只有需要自行做集合运算的调用者才复制快照.
    BitSet snapshot(int pc) {
        return (BitSet) at(pc).clone();
    }

    // 未知入口不是空活跃集. 缺少证明时拒绝发射.
    private BitSet at(int pc) {
        var live = inputs.get(pc);
        require(live != null);
        return live;
    }

    // 每条指令入口按值的首槽记录活跃集. move, throw 和条件的读取不在类型约束表中.
    private static Map<Integer, BitSet> solve(DexExceptionGraph graph, short[] words, int registers,
                                               Map<Integer, Integer> moves, Map<Integer, Integer> writes,
                                               Set<Integer> wideWrites, List<Use> uses) {
        var live = new HashMap<Integer, BitSet>();
        for (var node : graph.nodes()) {
            int pc = node.pc();
            int op = words[pc] & 255;
            var reads = new BitSet(registers);
            live.put(pc, reads);
            if (moves.containsKey(pc)) {
                reads.set(moves.get(pc));
            }
            // 锁也是可观察的输入. 短路分支修改锁槽时必须参与合流, 不能沿用分支前的对象.
            if (op == 0x1d || op == 0x1e || op == 0x27) {
                reads.set(Short.toUnsignedInt(words[pc]) >>> 8);
            } else if (DexCondition.supports(op)) {
                var test = DexCondition.readSigned(words, pc, registers).orElseThrow(IllegalArgumentException::new);
                reads.set(test.left());
                if (test.right() >= 0) {
                    reads.set(test.right());
                }
            }
        }
        for (var use : uses) {
            live.get(use.pc()).set(use.slot());
        }
        // 从指令自身的读取集单调扩张, 处理器回边也参与不动点计算.
        int budget = MAX_WORK;
        boolean changed;
        do {
            changed = false;
            for (var node : graph.nodes().reversed()) {
                budget -= 1 + node.handlers().size();
                require(budget >= 0);
                int pc = node.pc();
                var next = new BitSet(registers);
                for (int target : node.next()) {
                    next.or(live.get(target));
                }
                // 只有正常完成才覆盖目的槽. 异常边看到写入前的值, 包括宽写入覆盖的第二槽.
                Integer dest = writes.get(pc);
                if (dest != null) {
                    next.clear(dest, dest + (wideWrites.contains(pc) ? 2 : 1));
                }
                for (var handler : node.handlers()) {
                    next.or(live.get(handler.target()));
                }
                var current = live.get(pc);
                next.andNot(current);
                if (!next.isEmpty()) {
                    current.or(next);
                    changed = true;
                }
            }
        } while (changed);
        return live;
    }
}
