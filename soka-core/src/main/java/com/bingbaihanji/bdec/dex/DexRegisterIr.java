package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ir.ConstantValue;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.model.BinaryOperator;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 将 DEX 单直线区域的整数寄存器版本化. 不构造 JVM 操作数栈或伪造 JVM opcode. */
final class DexRegisterIr {
    // DEX int 算术的 23x 和 12x 编码按相同次序排列, 字面量形式的第 2 项是反向减法.
    private static final List<BinaryOperator> INT_OPS = List.of(BinaryOperator.ADD, BinaryOperator.SUB,
            BinaryOperator.MUL, BinaryOperator.DIV, BinaryOperator.REM, BinaryOperator.BIT_AND,
            BinaryOperator.BIT_OR, BinaryOperator.BIT_XOR, BinaryOperator.SHL, BinaryOperator.SHR, BinaryOperator.USHR);

    /** 公共 IR 保留原始 code unit 地址, 运算符独立于 JVM 的 originalOpcode. */
    record Step(IrInstruction instruction, BinaryOperator operator) { }

    // 禁止实例化.
    private DexRegisterIr() {
        throw new AssertionError();
    }

    // 参数位于寄存器文件末端. 实例方法的 this 不是可用的 int, 保持未定义.
    static Optional<List<Step>> decode(DexCode code, String[] parameters) {
        short[] words = code.units();
        Variable[] values = new Variable[code.registers()];
        for (int i = 0; i < parameters.length; i++) {
            int reg = values.length - parameters.length + i;
            values[reg] = new Variable(reg, 0, JavaType.INT, true, reg);
            values[reg].setName(parameters[i]);
        }
        var steps = new ArrayList<Step>();
        for (int pc = 0; pc < words.length;) {
            int word = Short.toUnsignedInt(words[pc]);
            int op = word & 255;
            int a = word >>> 8;
            int b = a >>> 4;
            int id = steps.size();
            int width = width(op);
            if (width == 0 || pc + width > words.length) {
                return Optional.empty();
            }
            int extra = width > 1 ? Short.toUnsignedInt(words[pc + 1]) : 0;
            if (op == 0x0f) {
                if (pc + 1 != words.length || !defined(values, a)) {
                    return Optional.empty();
                }
                steps.add(new Step(IrInstruction.returnInsn(id, values[a], pc, 0), null));
                return Optional.of(List.copyOf(steps));
            }
            int dest = a;
            IrInstruction instruction;
            BinaryOperator operator = null;
            if (op >= 0x12 && op <= 0x15) {
                // const/4 与 const/16 需要符号扩展, const/high16 保留高半字.
                int literal = switch (op) {
                    case 0x12 -> words[pc] >> 12;
                    case 0x13 -> (short) extra;
                    case 0x14 -> extra | words[pc + 2] << 16;
                    case 0x15 -> extra << 16;
                    default -> throw new AssertionError();
                };
                dest = op == 0x12 ? a & 15 : a;
                instruction = IrInstruction.constInsn(id, constant(literal), pc, 0);
            } else if (op >= 1 && op <= 3) {
                // move, move/from16, move/16. 32x 的空白位必须为零.
                if (op == 3 && a != 0) {
                    return Optional.empty();
                }
                dest = op == 1 ? a & 15 : op == 2 ? a : extra;
                int src = op == 1 ? b : op == 2 ? extra : Short.toUnsignedInt(words[pc + 2]);
                if (!defined(values, src)) {
                    return Optional.empty();
                }
                instruction = IrInstruction.load(id, values[src], pc, 0);
            } else {
                // 23x: AA, BB, CC. 12x: A 同时作为左操作数与目的寄存器.
                int left;
                Value right;
                boolean reverse = false;
                if (op <= 0x9a) {
                    operator = INT_OPS.get(op - 0x90);
                    left = extra & 255;
                    right = read(values, extra >>> 8);
                } else if (op <= 0xba) {
                    operator = INT_OPS.get(op - 0xb0);
                    left = dest = a & 15;
                    right = read(values, b);
                } else if (op <= 0xd7) {
                    operator = INT_OPS.get(op - 0xd0);
                    dest = a & 15;
                    left = b;
                    right = constant((short) extra);
                    reverse = op == 0xd1;
                } else {
                    operator = INT_OPS.get(op - 0xd8);
                    left = extra & 255;
                    right = constant((byte) (extra >>> 8));
                    reverse = op == 0xd9;
                }
                if (!defined(values, left) || right == null) {
                    return Optional.empty();
                }
                instruction = IrInstruction.binary(id, IrOpcode.BINARY, reverse ? right : values[left],
                        reverse ? values[left] : right, JavaType.INT, pc, 0);
            }
            if (dest >= values.length) {
                return Optional.empty();
            }
            // 先读取旧定义再绑定写入. 不删除死赋值, 除余等运算即使结果未用也可能抛错.
            var result = new Variable(dest, id + 1, JavaType.INT, false, dest);
            result.setName("v" + dest + "_" + (id + 1));
            instruction.setResultValue(result);
            values[dest] = result;
            steps.add(new Step(instruction, operator));
            pc += width;
        }
        return Optional.empty();
    }

    // 各格式宽度以 16 位代码单元计. 未支持的指令直接拒绝, 不猜测下一条地址.
    private static int width(int op) {
        if (op >= 0x90 && op <= 0x9a || op >= 0xd0 && op <= 0xe2) {
            return 2;
        }
        if (op >= 0xb0 && op <= 0xba) {
            return 1;
        }
        return switch (op) {
            case 1, 0x0f, 0x12 -> 1;
            case 2, 0x13, 0x15 -> 2;
            case 3, 0x14 -> 3;
            default -> 0;
        };
    }

    // 越界和未初始化都不能补默认值.
    private static Variable read(Variable[] values, int index) {
        return index < values.length ? values[index] : null;
    }

    // 指令中的寄存器号已经按无符号数解码.
    private static boolean defined(Variable[] values, int index) {
        return read(values, index) != null;
    }

    // 原始位模式仅用于已确认的整数指令.
    private static ConstantValue constant(int value) {
        return new ConstantValue(value, JavaType.INT);
    }
}
