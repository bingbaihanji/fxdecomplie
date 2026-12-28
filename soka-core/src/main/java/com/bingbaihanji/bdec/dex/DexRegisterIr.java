package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.model.BinaryOperator;
import com.bingbaihanji.bdec.model.UnaryOperator;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

/** 逐指令建立寄存器版本. 简单方法直接构造, 复杂控制流由独立的建图与 SSA 分析处理. */
final class DexRegisterIr {
    private DexRegisterIr() {
        throw new AssertionError();
    }

    /** 运算符独立于 JVM 的 originalOpcode. */
    record Step(IrInstruction instruction, BinaryOperator operator, UnaryOperator unary, DexInvokeDecoder.Call call) {
        Step(IrInstruction instruction, BinaryOperator operator, UnaryOperator unary) {
            this(instruction, operator, unary, null);
        }

        // 35c/3rc 固定占三个代码单元. 只有解码器验证过紧邻的 move-result 才有第二个来源.
        int resultPc() {
            return call != null && call.dest() >= 0 ? instruction.sourceOffset() + 3 : -1;
        }
    }

    /** 两条边都有整数定义时建立 PHI, 不引入虚构的指令偏移. */
    record Phi(Variable result, Variable taken, Variable fallthrough) { }

    /** 所有程序只列出实际可执行指令, 不包含数据表、对齐填充和合成复制. */
    sealed interface Program permits Sequence, DexSwitchIr, DexFlowIr {
        List<Integer> offsets();
    }

    /** 指令顺序为前缀、条件、顺序臂、目标块. 没有分支时两个索引均为 -1. */
    record Sequence(List<Step> steps, int condition, int target, boolean earlyReturn, List<Phi> phis) implements Program {
        @Override
        public List<Integer> offsets() {
            return offsetsWithResults(steps.stream().map(s -> s.instruction().sourceOffset()).toList(), steps.stream());
        }
    }

    // 图中调用和结果作为不可拆分节点, 发布前恢复每一条真实指令的偏移.
    static List<Integer> offsetsWithResults(List<Integer> pcs, Stream<Step> steps) {
        var results = steps.map(Step::resultPc).filter(pc -> pc >= 0).toList();
        return results.isEmpty() ? pcs : Stream.concat(pcs.stream(), results.stream()).sorted().toList();
    }

    // 参数位于寄存器文件末端. 实例方法的 this 不是整数, 保持未定义.
    static Optional<Program> decode(DexCode code, String[] parameters) {
        return decode(code, parameters, null);
    }

    static Optional<Program> decode(DexCode code, String[] parameters, String owner) {
        // 普通 CFG 不能忽略受保护区间或把处理器当作普通基本块.
        if (!code.handlers().isEmpty() || parameters.length > code.registers()) {
            return Optional.empty();
        }
        short[] words = code.units();
        return simple(words, code, parameters, owner)
                .or(() -> DexFlowIr.decode(words, code, parameters, owner));
    }

    private static Optional<Program> simple(short[] words, DexCode code, String[] parameters, String owner) {
        Variable[] values = new Variable[code.registers()];
        for (int i = 0; i < parameters.length; i++) {
            int reg = values.length - parameters.length + i;
            values[reg] = new Variable(reg, 0, JavaType.INT, true, reg);
            values[reg].setName(parameters[i]);
        }
        var steps = new ArrayList<Step>();
        var phis = new ArrayList<Phi>();
        Variable[] taken = null;
        int condition = -1;
        int target = -1;
        int end = words.length;
        boolean earlyReturn = false;
        boolean hasMembers = false;
        int block = 0;
        for (int pc = 0; pc < words.length;) {
            if (pc == end) {
                target = steps.size();
                if (!earlyReturn) {
                    merge(taken, values, phis);
                }
                values = taken;
                block = 2;
                end = words.length;
            }
            int op = words[pc] & 255;
            int id = steps.size();
            // 尚不允许引用和整数跨控制流汇合, 避免把数组或 null 误当 int.
            if (hasMembers && (DexCondition.supports(op) || op == 0x2b || op == 0x2c)) {
                return Optional.empty();
            }
            if ((op == 0x2b || op == 0x2c) && condition < 0) {
                return DexSwitchIr.decode(words, pc, values, steps);
            }
            if (DexCondition.supports(op)) {
                var branch = DexCondition.read(words, pc, values.length).orElse(null);
                if (condition >= 0 || branch == null) {
                    return Optional.empty();
                }
                var left = values[branch.left()];
                Value right = branch.right() < 0 ? DexIntDecoder.constant(0) : values[branch.right()];
                if (left == null || right == null) {
                    return Optional.empty();
                }
                var test = IrInstruction.binary(id, IrOpcode.BINARY, left, right, JavaType.BOOLEAN, pc, block);
                steps.add(new Step(test, branch.operator(), null));
                condition = id;
                taken = values.clone();
                end = branch.target();
                block = 1;
                pc += 2;
            } else if (op == 0x0f) {
                int reg = Short.toUnsignedInt(words[pc]) >>> 8;
                if (DexIntDecoder.read(values, reg) == null || pc + 1 != end) {
                    return Optional.empty();
                }
                steps.add(new Step(IrInstruction.returnInsn(id, values[reg], pc, block), null, null));
                if (end == words.length) {
                    return Optional.of(new Sequence(List.copyOf(steps), condition, target, earlyReturn,
                            List.copyOf(phis)));
                }
                earlyReturn = true;
                pc++;
            } else if (condition < 0 && DexInvokeDecoder.width(op) != 0) {
                var step = invoke(code, owner, words, pc, id, block, values);
                if (step == null) {
                    return Optional.empty();
                }
                steps.add(step);
                hasMembers = true;
                pc += step.resultPc() < 0 ? 3 : 4;
            } else if (condition < 0 && DexWideDecoder.width(op) != 0) {
                var step = DexWideDecoder.decode(words, pc, id, values);
                if (step == null) {
                    return Optional.empty();
                }
                steps.add(step);
                hasMembers = true;
                pc += DexWideDecoder.width(op);
            } else {
                int memberWidth = condition < 0 ? DexMemberDecoder.width(op) : 0;
                int width = memberWidth > 0 ? memberWidth : DexIntDecoder.width(op);
                // 拒绝跳入多单元指令中间, 以及未实现的分支、回边和 payload.
                if (width == 0 || pc + width > end) {
                    return Optional.empty();
                }
                hasMembers |= memberWidth > 0;
                var step = memberWidth > 0 ? DexMemberDecoder.decode(code, owner, words, pc, id, block, values)
                        : DexIntDecoder.decode(words, pc, id, block, values);
                if (step == null) {
                    return Optional.empty();
                }
                steps.add(step);
                pc += width;
            }
        }
        return Optional.empty();
    }

    // 先捕获所有实参的旧版本, 再写回结果. 无 move-result 的调用仍然保留为独立语句.
    static Step invoke(DexCode code, String owner, short[] words, int pc, int id, int block, Variable[] values) {
        var call = DexInvokeDecoder.decode(code, owner, words, pc, values);
        if (call == null) {
            return null;
        }
        var ir = IrInstruction.invoke(id, call.receiver(), new ArrayList<>(call.arguments()), call.resultType(),
                pc, block, call.method().name());
        if (call.dest() >= 0) {
            DexIntDecoder.bind(values, call.dest(), id, ir);
        }
        return new Step(ir, null, null, call);
    }

    // 单边才有定义的寄存器在汇合后不可读, 后续可以重新写入. 不补零也不预测条件.
    private static void merge(Variable[] taken, Variable[] other, List<Phi> phis) {
        for (int i = 0; i < taken.length; i++) {
            if (taken[i] == other[i]) {
                continue;
            }
            if (taken[i] == null || other[i] == null) {
                taken[i] = null;
                continue;
            }
            var merged = new Variable(i, -1, JavaType.INT, false, i);
            merged.setName("joined" + i);
            phis.add(new Phi(merged, taken[i], other[i]));
            taken[i] = merged;
        }
    }
}
