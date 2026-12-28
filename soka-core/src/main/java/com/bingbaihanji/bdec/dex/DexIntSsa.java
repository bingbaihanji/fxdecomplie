package com.bingbaihanji.bdec.dex;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;

/** 按整数寄存器构建裁剪 SSA, 同槽 PHI 的输入与输出共用一个局部变量组. */
final class DexIntSsa {
    /** 单条指令先读后写, -1 表示无写入. */
    record Access(int pc, List<Integer> reads, int write) {}

    /** 块按地址排列, 后继为可达块列表中的索引. */
    record Block(List<Access> steps, List<Integer> successors) {}

    // 参数仅占末尾的整数槽, 不含 this
    private final int registers;
    private final int parameterStart;
    // 按指令序号存储, 避免按稀疏 pc 或全部寄存器展开读取表
    private final int[] pcs;
    private final int[] writes;
    // 每行交替保存寄存器号和对应的定义编号
    private final int[][] reads;

    // 结果不保留控制流图和分析工作区.
    private DexIntSsa(int registers, int parameterCount, int steps) {
        this.registers = registers;
        parameterStart = registers - parameterCount;
        pcs = new int[steps];
        reads = new int[steps][];
        writes = new int[steps];
        Arrays.fill(writes, -1);
    }

    /** 只接受有界且每条读取路径都有定义的模型. */
    static Optional<DexIntSsa> analyze(int registers, int parameterCount, List<Block> blocks) {
        if (registers < 0 || registers > DexIntGraph.MAX_REGISTERS || parameterCount < 0 || parameterCount > registers
                || blocks == null || blocks.isEmpty() || blocks.size() > DexIntGraph.MAX_BLOCKS) {
            return Optional.empty();
        }
        int steps = 0;
        int size = 0;
        int[] starts = new int[blocks.size()];
        for (int i = 0; i < blocks.size(); i++) {
            var block = blocks.get(i);
            if (block == null || block.steps() == null || block.successors() == null
                    || block.successors().size() > DexIntGraph.MAX_BLOCKS
                    || block.steps().size() > DexIntGraph.MAX_INSTRUCTIONS - steps) {
                return Optional.empty();
            }
            starts[i] = size;
            steps += block.steps().size();
            size += Math.max(1, block.steps().size());
        }
        var result = new DexIntSsa(registers, parameterCount, steps);
        try {
            return result.bind(blocks, starts, size) ? Optional.of(result) : Optional.empty();
        } catch (IllegalArgumentException invalid) {
            // 任一前驱未初始化, 或共享 SSA 传播超预算.
            return Optional.empty();
        }
    }

    // 用稠密序号适配合并调用和空块, 原始 pc 仍是对外的唯一地址.
    private boolean bind(List<Block> blocks, int[] starts, int size) {
        var nodes = new ArrayList<DexExceptionGraph.Node>(size);
        var destinations = new HashMap<Integer, Integer>();
        int[] ordinal = new int[pcs.length];
        // 按真实写入编号, 不让空块和无写入指令改变既有局部变量名.
        int[] definitions = new int[size];
        int definition = registers - parameterStart;
        int index = 0;
        for (var block : blocks) {
            var exits = new ArrayList<Integer>();
            for (Integer next : block.successors()) {
                if (next == null || next < 0 || next >= blocks.size()) {
                    return false;
                }
                exits.add(starts[next]);
            }
            if (block.steps().isEmpty()) {
                nodes.add(new DexExceptionGraph.Node(nodes.size(), 1, exits, List.of()));
            }
            int remaining = block.steps().size();
            for (var step : block.steps()) {
                if (step == null || step.pc() < 0 || (index > 0 && step.pc() <= pcs[index - 1])
                        || step.reads() == null || step.reads().size() > DexIntGraph.MAX_REGISTERS
                        || step.write() < -1 || step.write() >= registers) {
                    return false;
                }
                int id = nodes.size();
                ordinal[index] = id;
                pcs[index] = step.pc();
                int[] operands = new int[2 * step.reads().size()];
                int pos = 0;
                for (Integer reg : step.reads()) {
                    if (reg == null || reg < 0 || reg >= registers) {
                        return false;
                    }
                    operands[pos] = reg;
                    pos += 2;
                }
                reads[index] = operands;
                if (step.write() >= 0) {
                    destinations.put(id, step.write());
                    definitions[id] = definition++;
                    writes[index] = definitions[id];
                }
                var edges = --remaining == 0 ? exits : List.of(id + 1);
                nodes.add(new DexExceptionGraph.Node(id, 1, edges, List.of()));
                index++;
            }
        }
        var ssa = DexExceptionSsa.analyzeFlow(new DexExceptionGraph(nodes), registers,
                registers - parameterStart, destinations);
        return group(ssa, ordinal, definitions);
    }

    // 只对实际读取合并到达定义, 先覆盖再读的槽不产生 PHI. 参数优先作为代表.
    private boolean group(DexExceptionSsa ssa, int[] ordinal, int[] definitions) {
        int[] parent = new int[registers + definitions.length];
        Arrays.setAll(parent, i -> i);
        int budget = 1_048_576;
        for (int i = 0; i < pcs.length; i++) {
            for (int j = 0; j < reads[i].length; j += 2) {
                var incoming = ssa.sources(ordinal[i], reads[i][j]);
                budget -= incoming.size();
                if (incoming.isEmpty() || budget < 0) {
                    return false;
                }
                int group = -1;
                for (int source : incoming) {
                    int id = source < 0 ? parameter(-1 - source) : definitions[source];
                    int next = root(parent, id);
                    if (group >= 0) {
                        parent[Math.max(group, next)] = Math.min(group, next);
                    }
                    group = parent[next];
                }
                reads[i][j + 1] = group;
            }
        }
        // 不让先处理的读取保留后续汇合前的临时编号.
        for (int i = 0; i < pcs.length; i++) {
            if (writes[i] >= 0) {
                writes[i] = root(parent, writes[i]);
            }
            for (int j = 1; j < reads[i].length; j += 2) {
                reads[i][j] = root(parent, reads[i][j]);
            }
        }
        return true;
    }

    private static int root(int[] parent, int id) {
        while (parent[id] != id) {
            parent[id] = parent[parent[id]];
            id = parent[id];
        }
        return id;
    }

    // 查询写入前的读取组, 非该指令的源槽返回 -1.
    int read(int pc, int reg) {
        int index = Arrays.binarySearch(pcs, pc);
        if (index >= 0) {
            int[] operands = reads[index];
            for (int i = 0; i < operands.length; i += 2) {
                if (operands[i] == reg) {
                    return operands[i + 1];
                }
            }
        }
        return -1;
    }

    // 查询目的组, 无写入返回 -1.
    int write(int pc) {
        int index = Arrays.binarySearch(pcs, pc);
        return index < 0 ? -1 : writes[index];
    }

    // 参数定义编号最小, 合并后仍是所在组的代表.
    int parameter(int reg) {
        return reg >= parameterStart && reg < registers ? reg - parameterStart : -1;
    }
}
