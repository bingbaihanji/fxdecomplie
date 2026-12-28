package com.bingbaihanji.bdec.dex;

import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按指令计算寄存器的到达定义, 将同槽 PHI 展开为原始定义的集合. */
final class DexExceptionSsa {
    // 与异常图的展开上限一致, 共享处理器也按实际边数计费.
    private static final int MAX_EXCEPTION_EDGES = 65_536;
    // 每个位集至多含 256 个入口位和 2048 个写入位, 另限制回边导致的重复传播.
    private static final int MAX_WORK = 1_048_576;

    // 输入占据末尾的寄存器槽.
    private final int inputStart;
    // 位集按指令序号编号, 对外查询才转换为代码单元地址.
    private final int[] pcs;
    // 每个槽的定义掩码, 包括一个表示输入或未定义的入口位.
    private final BitSet[] definitions;
    // 每条指令执行前的全部到达定义, null 表示从入口不可达.
    private final BitSet[] before;

    // 只为实际存在的指令和槽分配空间.
    private DexExceptionSsa(int registers, int inputs, int size) {
        inputStart = registers - inputs;
        pcs = new int[size];
        definitions = new BitSet[registers];
        before = new BitSet[size];
    }

    /** 写入表只列出有目的槽的指令, 不推断操作码或寄存器类型. */
    static DexExceptionSsa analyze(DexExceptionGraph graph, int registers, int inputs, Map<Integer, Integer> writes) {
        require(graph != null && writes != null && registers >= 0 && registers <= DexIntGraph.MAX_REGISTERS);
        require(inputs >= 0 && inputs <= registers);
        var nodes = graph.nodes();
        require(!nodes.isEmpty() && nodes.size() <= DexIntGraph.MAX_INSTRUCTIONS && writes.size() <= nodes.size());
        var result = new DexExceptionSsa(registers, inputs, nodes.size());
        int[][] targets = result.indexGraph(nodes);
        int[] slots = result.indexWrites(writes);
        result.propagate(nodes, targets, slots);
        return result;
    }

    /** 返回执行前可见的写入地址, 输入用 -1-register 表示. 不可达或任一路径未定义时拒绝查询. */
    Set<Integer> sources(int pc, int register) {
        require(register >= 0 && register < definitions.length);
        BitSet state = before[index(pc)];
        require(state != null);
        var sources = new LinkedHashSet<Integer>();
        if (state.get(register)) {
            // 即使回边或其他前驱提供了定义, 也不能掩盖未初始化的入口路径.
            require(register >= inputStart);
            sources.add(-1 - register);
        }
        BitSet mask = definitions[register];
        for (int bit = mask.nextSetBit(definitions.length); bit >= 0; bit = mask.nextSetBit(bit + 1)) {
            if (state.get(bit)) {
                sources.add(pcs[bit - definitions.length]);
            }
        }
        return Collections.unmodifiableSet(sources);
    }

    // 先建立地址索引, 再校验并转换所有边, 包括不可达指令的后继.
    private int[][] indexGraph(List<DexExceptionGraph.Node> nodes) {
        require(nodes.getFirst().pc() == 0);
        int remaining = MAX_EXCEPTION_EDGES;
        long end = 0;
        for (int i = 0; i < nodes.size(); i++) {
            var node = nodes.get(i);
            require(node.pc() >= end && node.width() > 0 && node.next().size() <= 2);
            end = (long) node.pc() + node.width();
            pcs[i] = node.pc();
            require(node.handlers().size() <= remaining);
            remaining -= node.handlers().size();
        }
        // 先分派异常边, 避免正常自环合并时改变本轮的入口状态.
        int[][] targets = new int[nodes.size()][];
        for (int i = 0; i < nodes.size(); i++) {
            var node = nodes.get(i);
            int[] row = new int[node.next().size() + node.handlers().size()];
            int pos = 0;
            for (var handler : node.handlers()) {
                row[pos++] = index(handler.target());
            }
            for (int next : node.next()) {
                row[pos++] = index(next);
            }
            targets[i] = row;
        }
        return targets;
    }

    // 前 registers 位分别代表各槽入口状态, 其后每条指令独占一个定义位.
    private int[] indexWrites(Map<Integer, Integer> writes) {
        int registers = definitions.length;
        for (int reg = 0; reg < registers; reg++) {
            definitions[reg] = new BitSet(registers + pcs.length);
            definitions[reg].set(reg);
        }
        int[] slots = new int[pcs.length];
        Arrays.fill(slots, -1);
        for (var entry : writes.entrySet()) {
            Integer reg = entry.getValue();
            require(entry.getKey() != null && reg != null && reg >= 0 && reg < registers);
            int i = index(entry.getKey());
            slots[i] = reg;
            definitions[reg].set(registers + i);
        }
        return slots;
    }

    // 从方法入口迭代到不动点, 仅在前驱带来新定义时重新调度后继.
    private void propagate(List<DexExceptionGraph.Node> nodes, int[][] targets, int[] slots) {
        var pending = new LinkedHashSet<Integer>();
        before[0] = new BitSet(definitions.length + pcs.length);
        before[0].set(0, definitions.length);
        pending.add(0);
        int budget = MAX_WORK;
        while (!pending.isEmpty()) {
            int i = pending.removeFirst();
            budget -= 1 + targets[i].length;
            require(budget >= 0);
            BitSet incoming = before[i];
            BitSet outgoing = incoming;
            if (slots[i] >= 0) {
                // 只有正常完成才杀死同槽的旧定义, 不可原地修改异常边所需的入口状态.
                outgoing = (BitSet) incoming.clone();
                outgoing.andNot(definitions[slots[i]]);
                outgoing.set(definitions.length + i);
            }
            int exceptional = nodes.get(i).handlers().size();
            for (int edge = 0; edge < targets[i].length; edge++) {
                int target = targets[i][edge];
                if (merge(target, edge < exceptional ? incoming : outgoing)) {
                    pending.add(target);
                }
            }
        }
    }

    // 首次到达时复制前驱状态, 后续只取并集, 因此位数增加等价于状态改变.
    private boolean merge(int target, BitSet state) {
        BitSet current = before[target];
        if (current == null) {
            before[target] = (BitSet) state.clone();
            return true;
        }
        int count = current.cardinality();
        current.or(state);
        return current.cardinality() != count;
    }

    // 仅接受真实指令的起始地址.
    private int index(int pc) {
        int i = Arrays.binarySearch(pcs, pc);
        require(i >= 0);
        return i;
    }

    // 统一拒绝非法模型, 无效查询和超预算传播.
    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException();
        }
    }
}
