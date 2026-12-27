package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 按地址排列的寄存器控制流图. offsets 记录求值单元的起点, 调用结果不能单独入块. */
record DexIntGraph(List<Block> blocks, List<Integer> offsets) {
    // 限制前驱集合的规模和归约开销.
    static final int MAX_REGISTERS = 256;
    static final int MAX_BLOCKS = 256;

    // 按真实指令计数, 操作数不单独计入.
    static final int MAX_INSTRUCTIONS = 2048;

    // 固定块编号和指令顺序.
    DexIntGraph {
        blocks = List.copyOf(blocks);
        offsets = List.copyOf(offsets);
    }

    /** start 是绝对地址, successors 是块索引. 条件先列跳转目标, 再列顺序后继. */
    record Block(int start, List<Integer> offsets, List<Integer> successors) {
        // 隔离源列表的切片和后继列表.
        Block {
            offsets = List.copyOf(offsets);
            successors = List.copyOf(successors);
        }
    }

    /** 只扫描指令宽度和控制转移, 寄存器定义由后续数据流验证. */
    static Optional<DexIntGraph> read(short[] words, int registers) {
        if (words == null || words.length == 0 || registers <= 0 || registers > MAX_REGISTERS) {
            return Optional.empty();
        }
        var offsets = new ArrayList<Integer>();
        var blockAt = new HashMap<Integer, Integer>();
        var exits = new HashMap<Integer, List<Integer>>();
        blockAt.put(0, -1);
        boolean hasReturn = false;
        for (int pc = 0; pc < words.length;) {
            if (offsets.size() == MAX_INSTRUCTIONS) {
                return Optional.empty();
            }
            offsets.add(pc);
            int op = words[pc] & 0xff;
            int width;
            List<Integer> targets;
            if (DexCondition.supports(op)) {
                var condition = DexCondition.readSigned(words, pc, registers).orElse(null);
                if (condition == null) {
                    return Optional.empty();
                }
                width = 2;
                targets = List.of(condition.target(), pc + width);
            } else if (op >= 0x28 && op <= 0x2a) {
                width = op - 0x28 + 1;
                if (width > words.length - pc || (width > 1 && words[pc] != op)) {
                    return Optional.empty();
                }
                int delta = gotoOffset(words, pc, op);
                // 先比较再加, 防止 32 位偏移回绕. 只有 goto/32 可以使用零偏移.
                if (delta < -pc || delta >= words.length - pc || (delta == 0 && op != 0x2a)) {
                    return Optional.empty();
                }
                targets = List.of(pc + delta);
            } else if (op == 0x0f) {
                width = 1;
                targets = List.of();
                hasReturn = true;
            } else {
                // invoke 和紧邻的结果指令形成不可拆分的求值单元. 跳入结果指令的边无法连到块首.
                width = DexInvokeDecoder.width(op);
                if (width != 0) {
                    int next = pc + width < words.length ? words[pc + width] & 255 : -1;
                    if (next >= 0x0a && next <= 0x0c) {
                        width++;
                    }
                } else {
                    // 仅完整的 0000 才是 nop, 不能把 payload 的伪操作码算作普通指令.
                    width = words[pc] == 0 ? 1 : Math.max(DexIntDecoder.width(op), DexMemberDecoder.width(op));
                }
                // 数据指令必须完整, 且其后必须还有一条可执行指令.
                if (width == 0 || width >= words.length - pc) {
                    return Optional.empty();
                }
                pc += width;
                continue;
            }

            // 暂存绝对目标. goto 和 return 之后也要切块, 但不添加顺序边.
            exits.put(pc, targets);
            for (int target : targets) {
                blockAt.put(target, -1);
            }
            pc += width;
            if (pc < words.length) {
                blockAt.put(pc, -1);
            }
            if (blockAt.size() > MAX_BLOCKS) {
                return Optional.empty();
            }
        }
        return hasReturn ? link(offsets, blockAt, exits) : Optional.empty();
    }

    // 按 10t, 20t 和 30t 格式保留符号, 双代码单元偏移的低位在前.
    private static int gotoOffset(short[] words, int pc, int op) {
        return switch (op) {
            case 0x28 -> words[pc] >> 8;
            case 0x29 -> words[pc + 1];
            case 0x2a -> Short.toUnsignedInt(words[pc + 1]) | (words[pc + 2] << 16);
            default -> throw new AssertionError(op);
        };
    }

    // 回边可能把已扫描的直线段切开, 全部块首确定后再编号和连边.
    private static Optional<DexIntGraph> link(List<Integer> offsets, Map<Integer, Integer> blockAt,
                                              Map<Integer, List<Integer>> exits) {
        int count = 0;
        for (int pc : offsets) {
            if (blockAt.containsKey(pc)) {
                blockAt.put(pc, count++);
            }
        }
        // 未能编号的目标落在多单元指令内部.
        if (count != blockAt.size()) {
            return Optional.empty();
        }
        var blocks = new ArrayList<Block>(count);
        int from = 0;
        for (int end = 1; end <= offsets.size(); end++) {
            if (end < offsets.size() && !blockAt.containsKey(offsets.get(end))) {
                continue;
            }
            var targets = exits.get(offsets.get(end - 1));
            // 若块因下一条指令是跳转目标而结束, 则只有顺序后继.
            var successors = targets == null ? List.of(blocks.size() + 1)
                    : targets.stream().map(blockAt::get).toList();
            blocks.add(new Block(offsets.get(from), offsets.subList(from, end), successors));
            from = end;
        }
        return reducesToEntry(blocks) ? Optional.of(new DexIntGraph(blocks, offsets)) : Optional.empty();
    }

    // T1 忽略自环, T2 把单前驱块并入其前驱. 入口固定, 不可达分量也必然留下至少一个块.
    private static boolean reducesToEntry(List<Block> blocks) {
        int size = blocks.size();
        var parents = new BitSet[size];
        for (int i = 0; i < size; i++) {
            parents[i] = new BitSet(size);
        }
        for (int i = 0; i < size; i++) {
            for (int next : blocks.get(i).successors()) {
                if (next != i && next != 0) {
                    parents[next].set(i);
                }
            }
        }
        for (int remaining = size - 1; remaining > 0; remaining--) {
            int block = 1;
            while (block < size && parents[block].cardinality() != 1) {
                block++;
            }
            if (block == size) {
                return false;
            }
            int parent = parents[block].nextSetBit(0);
            parents[block].clear();
            // 重定向出边, 位集合自动合并重复边, 不保留新产生的自环.
            for (int next = 1; next < size; next++) {
                if (parents[next].get(block)) {
                    parents[next].clear(block);
                    if (next != parent) {
                        parents[next].set(parent);
                    }
                }
            }
        }
        return true;
    }
}
