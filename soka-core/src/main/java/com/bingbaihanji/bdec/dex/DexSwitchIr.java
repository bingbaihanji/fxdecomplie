package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexRegisterIr.Step;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeMap;

/** 每个目标是独立的直线区域. 共享计算只记录一次, join 始终指向真实返回指令. */
record DexSwitchIr(List<Step> prefix, int pc, Variable selector, List<Arm> arms, int join,
                   List<Step> tail, List<Integer> offsets) implements DexRegisterIr.Program {
    /** exit 对应显式出口, 自然落入尾部的臂以共享返回地址标识. */
    record Arm(List<Integer> keys, boolean fallback, List<Step> steps, int exit, int returnPc, Variable value) {
        // 直接返回时两个地址相同, 仅 goto 需要生成 break.
        boolean jump() {
            return exit != returnPc;
        }
    }

    // 按物理地址划分臂, 跳转目标必须在后续解码中得到独立的边界证明.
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
            var arm = readArm(words, start, end, last, join, values.clone(), arms.size() + 1, offsets,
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
        List<Step> tail = List.of();
        if (join >= 0) {
            // 只认可独立解码出的汇合点, 不能跳入操作数.
            if (joinIndex < 0) {
                return Optional.empty();
            }
            if ((words[join] & 255) != 0x0f) {
                // 最后一个 case 可直接分派到共享尾, 其入口值由 switch 前的快照提供.
                if (join < keys.lastKey()) {
                    return Optional.empty();
                }
                tail = readTail(words, join, last, values.clone(), arms, offsets);
                if (tail.isEmpty()) {
                    return Optional.empty();
                }
                join = last;
            }
            // 该臂没有 break, 必须最后发射才能直接落到共享返回. 偏移表仍按原地址排列.
            arms.add(arms.remove(joinIndex));
        }
        return Optional.of(new DexSwitchIr(List.copyOf(prefix), pc, values[table.register()], List.copyOf(arms),
                join, tail, List.copyOf(offsets)));
    }

    // 即使共享 return, 每条路径也只能读取本臂寄存器快照中的返回值.
    private static Arm readArm(short[] words, int pc, int end, int last, int join, Variable[] values, int block,
                               List<Integer> offsets, List<Integer> keys, boolean fallback) {
        var steps = new ArrayList<Step>();
        while (pc < end) {
            int op = words[pc] & 255;
            if (pc == join && op != 0x0f) {
                return end == last + 1 ? incoming(keys, fallback, steps, pc, join) : null;
            }
            int id = offsets.size();
            offsets.add(pc);
            boolean jump = op >= 0x28 && op <= 0x2a;
            if (op == 0x0f || jump) {
                int returnPc = jump ? forwardTarget(words, pc, end, last) : pc;
                if (returnPc < 0 || !jump && pc + 1 != end) {
                    return null;
                }
                if (jump && (words[returnPc] & 255) != 0x0f) {
                    return incoming(keys, fallback, steps, pc, returnPc);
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

    // 空前驱暂不绑定值, 等 readTail 从其他前驱证明合流槽后再读取入口快照.
    private static Arm incoming(List<Integer> keys, boolean fallback, List<Step> steps, int exit, int target) {
        var value = steps.isEmpty() ? null : (Variable) steps.getLast().instruction().resultValue();
        return new Arm(List.copyOf(keys), fallback, List.copyOf(steps), exit, target, value);
    }

    // 至少一个前驱显式写入, 所有非空前驱的末次写入必须指向同一槽.
    private static List<Step> readTail(short[] words, int start, int last, Variable[] values,
                                       List<Arm> arms, List<Integer> offsets) {
        int slot = -1;
        for (var arm : arms) {
            if (arm.returnPc() != start || arm.steps().isEmpty()) {
                continue;
            }
            if (slot >= 0 && slot != arm.value().slot()) {
                return List.of();
            }
            slot = arm.value().slot();
        }
        if (slot < 0) {
            return List.of();
        }
        // 清除分支写入前先保存旧值. 空臂只可沿用该值, 不能借用其他臂的定义.
        var inherited = DexIntDecoder.read(values, slot);
        for (int i = 0; i < arms.size(); i++) {
            var arm = arms.get(i);
            if (arm.returnPc() != start) {
                continue;
            }
            var value = arm.steps().isEmpty() ? inherited : arm.value();
            if (value == null) {
                return List.of();
            }
            for (var step : arm.steps()) {
                values[((Variable) step.instruction().resultValue()).slot()] = null;
            }
            arms.set(i, new Arm(arm.keys(), arm.fallback(), arm.steps(), arm.jump() ? arm.exit() : last,
                    last, value));
        }
        var joined = new Variable(slot, -1, JavaType.INT, false, slot);
        joined.setName("joined");
        values[slot] = joined;
        var tail = new ArrayList<Step>();
        boolean used = false;
        int block = arms.size() + 1;
        for (int pc = start; pc < last;) {
            int width = DexIntDecoder.width(words[pc] & 255);
            if (width == 0 || pc + width > last) {
                return List.of();
            }
            var step = DexIntDecoder.decode(words, pc, offsets.size(), block, values);
            if (step == null) {
                return List.of();
            }
            used |= step.instruction().operands().contains(joined);
            tail.add(step);
            offsets.add(pc);
            pc += width;
        }
        var result = DexIntDecoder.read(values, Short.toUnsignedInt(words[last]) >>> 8);
        if (!used || result == null) {
            return List.of();
        }
        tail.add(new Step(IrInstruction.returnInsn(offsets.size(), result, last, block), null, null));
        offsets.add(last);
        return List.copyOf(tail);
    }

    // 只允许完整终结本臂的前向 goto. 先校验相对距离再相加, 避免 32 位偏移溢出.
    private static int forwardTarget(short[] words, int pc, int end, int last) {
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
        return pc + distance;
    }
}
