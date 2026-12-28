package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexRegisterIr.Step;
import com.bingbaihanji.bdec.ir.Variable;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/** 每个 switch 目标必须是独立的直线区域, 以 return 或跳至同一个共享 return 结束. */
record DexSwitchIr(List<Step> prefix, int pc, Variable selector, List<Arm> arms, int join,
                   List<Integer> offsets) implements DexRegisterIr.Program {
    /** exit 是本臂的末条指令, returnPc 是该路径实际执行的返回指令. */
    record Arm(List<Integer> keys, boolean fallback, List<Step> steps, int exit, int returnPc, Variable value) {
        // 直接返回时两个地址相同, 仅 goto 需要生成 break.
        boolean jump() {
            return exit != returnPc;
        }
    }

    static Optional<DexRegisterIr.Program> decode(short[] words, int pc, Variable[] values, List<Step> prefix) {
        var table = DexSwitchPayload.read(words, pc, values.length).orElse(null);
        if (table == null || values[table.register()] == null) {
            return Optional.empty();
        }
        int fallback = pc + 3;
        var keys = new TreeMap<Integer, List<Integer>>();
        keys.put(fallback, new ArrayList<>());
        table.targets().forEach((key, target) -> keys.computeIfAbsent(target, _ -> new ArrayList<>()).add(key));
        // 对齐只允许紧跟在终止指令之后的单个零单元, 不把普通 nop 从程序中删除.
        int last = table.payload() - 1;
        if (words[last] == 0) {
            last--;
        }
        // 限制分支寄存器快照总开销, 不为超大输入反复克隆寄存器文件.
        if (keys.lastKey() > last || (words[last] & 255) != 0x0f || (long) keys.size() * values.length > 1_000_000) {
            return Optional.empty();
        }
        var offsets = new ArrayList<Integer>();
        prefix.forEach(step -> offsets.add(step.instruction().sourceOffset()));
        offsets.add(pc);
        var arms = new ArrayList<Arm>();
        int join = -1;
        int joinIndex = -1;
        for (var entry : keys.entrySet()) {
            int start = entry.getKey();
            Integer next = keys.higherKey(start);
            int end = next == null ? last + 1 : next;
            var arm = readArm(words, start, end, last, values.clone(), arms.size() + 1, offsets,
                    entry.getValue(), start == fallback);
            if (arm == null) {
                return Optional.empty();
            }
            if (arm.jump()) {
                if (join >= 0 && join != arm.returnPc()) {
                    return Optional.empty();
                }
                join = arm.returnPc();
            } else if (arm.exit() == join) {
                joinIndex = arms.size();
            }
            arms.add(arm);
        }
        if (join >= 0) {
            // 只认可独立解码出的 return, 不能跳入恰好含有 0x0f 的操作数.
            if (joinIndex < 0) {
                return Optional.empty();
            }
            // 该臂没有 break, 必须最后发射才能直接落到共享返回. 偏移表仍按原地址排列.
            arms.add(arms.remove(joinIndex));
        }
        return Optional.of(new DexSwitchIr(List.copyOf(prefix), pc, values[table.register()], List.copyOf(arms),
                join, List.copyOf(offsets)));
    }

    // 即使共享 return, 每条路径也只能读取本臂寄存器快照中的返回值.
    private static Arm readArm(short[] words, int pc, int end, int last, Variable[] values, int block,
                               List<Integer> offsets, List<Integer> keys, boolean fallback) {
        var steps = new ArrayList<Step>();
        while (pc < end) {
            int op = words[pc] & 255;
            int id = offsets.size();
            offsets.add(pc);
            boolean jump = op >= 0x28 && op <= 0x2a;
            if (op == 0x0f || jump) {
                int returnPc = jump ? forwardReturn(words, pc, end, last) : pc;
                if (returnPc < 0 || !jump && pc + 1 != end) {
                    return null;
                }
                int reg = Short.toUnsignedInt(words[returnPc]) >>> 8;
                if (reg >= values.length || values[reg] == null) {
                    return null;
                }
                return new Arm(List.copyOf(keys), fallback, List.copyOf(steps), pc, returnPc, values[reg]);
            }
            int width = DexIntDecoder.width(op);
            if (width == 0 || pc + width > end) {
                return null;
            }
            var step = DexIntDecoder.decode(words, pc, id, block, values);
            if (step == null) {
                return null;
            }
            steps.add(step);
            pc += width;
        }
        // 无终结指令可能是真实贯穿或跳进了操作数, 未证明前拒绝整个方法.
        return null;
    }

    // 只允许完整终结本臂的前向 goto. 先校验相对距离再相加, 避免 32 位偏移溢出.
    private static int forwardReturn(short[] words, int pc, int end, int last) {
        int distance = switch (words[pc] & 255) {
            case 0x28 -> end - pc == 1 ? words[pc] >> 8 : -1;
            case 0x29 -> end - pc == 2 && words[pc] == 0x29 ? words[pc + 1] : -1;
            case 0x2a -> end - pc == 3 && words[pc] == 0x2a
                    ? Short.toUnsignedInt(words[pc + 1]) | (words[pc + 2] << 16) : -1;
            default -> -1;
        };
        if (distance < end - pc || distance > last - pc) {
            return -1;
        }
        int target = pc + distance;
        return (words[target] & 255) == 0x0f ? target : -1;
    }
}
