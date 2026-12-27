package com.bingbaihanji.bdec.dex;

import java.util.Arrays;
import java.util.BitSet;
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
        for (var block : blocks) {
            if (block == null || block.steps() == null || block.successors() == null
                    || block.steps().size() > DexIntGraph.MAX_INSTRUCTIONS - steps) {
                return Optional.empty();
            }
            steps += block.steps().size();
        }

        var result = new DexIntSsa(registers, parameterCount, steps);
        var flow = new Flow(registers * blocks.size(), parameterCount + steps);
        var predecessors = new BitSet[blocks.size()];
        Arrays.setAll(predecessors, i -> new BitSet(blocks.size()));
        int index = 0;
        int definition = parameterCount;
        for (int b = 0; b < blocks.size(); b++) {
            var block = blocks.get(b);
            for (Integer next : block.successors()) {
                if (next == null || next < 0 || next >= blocks.size()) {
                    return Optional.empty();
                }
                predecessors[next].set(b);
            }
            int base = b * registers;
            for (var step : block.steps()) {
                if (step == null || step.pc() < 0 || (index > 0 && step.pc() <= result.pcs[index - 1])
                        || step.reads() == null || step.reads().size() > DexIntGraph.MAX_REGISTERS
                        || step.write() < -1 || step.write() >= registers) {
                    return Optional.empty();
                }
                result.pcs[index] = step.pc();
                int[] operands = new int[2 * step.reads().size()];
                int pos = 0;
                for (Integer reg : step.reads()) {
                    if (reg == null || reg < 0 || reg >= registers) {
                        return Optional.empty();
                    }
                    operands[pos++] = reg;
                    operands[pos++] = flow.use(base + reg);
                }
                result.reads[index] = operands;
                // 即使源和目的相同, 本次写入也从独立定义开始.
                if (step.write() >= 0) {
                    flow.lastWrite[base + step.write()] = definition;
                    result.writes[index] = definition++;
                }
                index++;
            }
        }
        if (!flow.mergeInputs(predecessors, registers, result.parameterStart) || !result.bind(flow)) {
            return Optional.empty();
        }
        return Optional.of(result);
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

    // 全部回边接入后再解析代表, 不让早期读取保留临时编号.
    private boolean bind(Flow flow) {
        for (int i = 0; i < pcs.length; i++) {
            if (writes[i] >= 0) {
                writes[i] = flow.root(writes[i]);
            }
            for (int j = 1; j < reads[i].length; j += 2) {
                int group = flow.root(reads[i][j]);
                // 防止缺少真实来源的孤立环泄漏入口占位编号.
                if (group >= flow.firstEntry) {
                    return false;
                }
                reads[i][j] = group;
            }
        }
        return true;
    }

    /** 每个块槽用一个入口占位定义, 反向求活跃性时同步合并 PHI 等式. */
    private static final class Flow {
        // 槽索引为 block * registers + reg, 未写时沿用入口定义
        private final int[] lastWrite;
        // 定义依次为参数, 指令写入, 块入口
        private final int firstEntry;
        private final int[] parent;
        // 每个活跃入口只入队一次
        private final BitSet live;
        private final int[] pending;
        private int tail;

        // 按模型上界分配原生数组, 不为每条边复制定义集合.
        private Flow(int slots, int firstEntry) {
            this.firstEntry = firstEntry;
            lastWrite = new int[slots];
            Arrays.fill(lastWrite, -1);
            live = new BitSet(slots);
            pending = new int[slots];
            parent = new int[firstEntry + slots];
            Arrays.setAll(parent, i -> i);
        }

        // 块内写入截断活跃性, 否则将需求传到块入口.
        private int use(int slot) {
            if (lastWrite[slot] >= 0) {
                return lastWrite[slot];
            }
            if (!live.get(slot)) {
                live.set(slot);
                pending[tail++] = slot;
            }
            return firstEntry + slot;
        }

        // 工作队列耗尽即达到固定点. 已连接的入口随并查集传递后续定义, 环上无需重复扫描.
        private boolean mergeInputs(BitSet[] predecessors, int registers, int parameterStart) {
            for (int head = 0; head < tail; head++) {
                int slot = pending[head];
                int block = slot / registers;
                int reg = slot % registers;
                int entry = firstEntry + slot;
                // 块 0 除真实回边外还有虚拟入边, 首轮只能读取参数.
                if (block == 0) {
                    if (reg < parameterStart) {
                        return false;
                    }
                    merge(entry, reg - parameterStart);
                }
                var incoming = predecessors[block];
                for (int p = incoming.nextSetBit(0); p >= 0; p = incoming.nextSetBit(p + 1)) {
                    merge(entry, use(p * registers + reg));
                }
            }
            return true;
        }

        // 同槽合并时保留较早的真实定义, 参数优先于写入, 写入优先于入口.
        private void merge(int a, int b) {
            int left = root(a);
            int right = root(b);
            parent[Math.max(left, right)] = Math.min(left, right);
        }

        // 迭代压缩路径, 避免深回边链递归.
        private int root(int id) {
            while (parent[id] != id) {
                parent[id] = parent[parent[id]];
                id = parent[id];
            }
            return id;
        }
    }
}
