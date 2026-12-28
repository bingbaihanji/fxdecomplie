package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexRegisterIr.Step;
import com.bingbaihanji.bdec.ir.ConstantValue;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.model.BinaryOperator;
import com.bingbaihanji.bdec.model.UnaryOperator;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.List;

/** 单条整数数据指令的语义, 不处理控制转移. 调用方先校验宽度和块边界. */
final class DexIntDecoder {
    private DexIntDecoder() {
        throw new AssertionError();
    }

    // DEX int 算术的 23x 和 12x 编码按相同次序排列, 字面量形式的第 2 项是反向减法.
    private static final List<BinaryOperator> INT_OPS = List.of(BinaryOperator.ADD, BinaryOperator.SUB,
            BinaryOperator.MUL, BinaryOperator.DIV, BinaryOperator.REM, BinaryOperator.BIT_AND,
            BinaryOperator.BIT_OR, BinaryOperator.BIT_XOR, BinaryOperator.SHL, BinaryOperator.SHR, BinaryOperator.USHR);

    // 非法操作数或未定义的源寄存器返回 null. 每条指令的 id 在整个方法内唯一.
    static Step decode(short[] words, int pc, int id, int block, Variable[] values) {
        int word = Short.toUnsignedInt(words[pc]);
        int op = word & 255;
        int a = word >>> 8;
        int b = a >>> 4;
        int extra = width(op) > 1 ? Short.toUnsignedInt(words[pc + 1]) : 0;
        UnaryOperator unary = null;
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
            instruction = IrInstruction.constInsn(id, constant(literal), pc, block);
        } else if (op >= 1 && op <= 3) {
            // move, move/from16, move/16. 32x 的空白位必须为零.
            if (op == 3 && a != 0) {
                return null;
            }
            dest = op == 1 ? a & 15 : op == 2 ? a : extra;
            int src = op == 1 ? b : op == 2 ? extra : Short.toUnsignedInt(words[pc + 2]);
            if (!defined(values, src)) {
                return null;
            }
            instruction = IrInstruction.load(id, values[src], pc, block);
        } else if (op == 0x7b || op == 0x7c) {
            if (!defined(values, b)) {
                return null;
            }
            dest = a & 15;
            unary = op == 0x7b ? UnaryOperator.NEG : UnaryOperator.COMPLEMENT;
            instruction = new IrInstruction(id, IrOpcode.UNARY, JavaType.INT, List.of(values[b]), pc, block);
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
            } else {
                var value = literal(words, pc);
                operator = value.operator();
                dest = value.dest();
                left = value.source();
                right = constant(value.number());
                reverse = operator == BinaryOperator.SUB;
            }
            if (!defined(values, left) || right == null) {
                return null;
            }
            instruction = IrInstruction.binary(id, IrOpcode.BINARY, reverse ? right : values[left],
                    reverse ? values[left] : right, JavaType.INT, pc, block);
        }
        if (dest >= values.length) {
            return null;
        }
        bind(values, dest, id, instruction);
        return new Step(instruction, operator, unary);
    }

    // 先读取旧定义再绑定写入. 不删除死赋值, 除余和数组访问即使结果未用也可能抛错.
    static void bind(Variable[] values, int dest, int id, IrInstruction instruction) {
        var result = new Variable(dest, id + 1, instruction.resultType(), false, dest);
        result.setName("v" + dest + "_" + (id + 1));
        instruction.setResultValue(result);
        values[dest] = result;
        // 两槽共用一个定义对象. 单槽覆盖后剩余半边不再满足成对读取条件, 也不会重新变成 this.
        if (instruction.resultType().slotCount() == 2) {
            values[dest + 1] = result;
        }
    }

    // 22s 和 22b 共用运算符表. rsub 的字面量位于左侧, 移位量也要按有符号字节读取.
    record Literal(int dest, int source, int number, BinaryOperator operator) {
        String expression(DexTypedRegisters slots) {
            String value = slots.read(source, "I");
            if (operator == BinaryOperator.SUB) {
                return number + " - " + value;
            }
            String symbol = switch (operator) {
                case ADD -> "+";
                case MUL -> "*";
                case DIV -> "/";
                case REM -> "%";
                case BIT_AND -> "&";
                case BIT_OR -> "|";
                case BIT_XOR -> "^";
                case SHL -> "<<";
                case SHR -> ">>";
                case USHR -> ">>>";
                default -> throw new IllegalArgumentException();
            };
            return value + " " + symbol + " " + number;
        }
    }

    static boolean literalOp(int op) {
        return op >= 0xd0 && op <= 0xe2;
    }

    static Literal literal(short[] words, int pc) {
        int op = words[pc] & 255;
        int a = Short.toUnsignedInt(words[pc]) >>> 8;
        short extra = words[pc + 1];
        return op < 0xd8 ? new Literal(a & 15, a >>> 4, extra, INT_OPS.get(op - 0xd0))
                : new Literal(a, extra & 255, extra >> 8, INT_OPS.get(op - 0xd8));
    }

    // 各格式宽度以 16 位代码单元计. 未支持的指令直接拒绝, 不猜测下一条地址.
    static int width(int op) {
        if (op >= 0x90 && op <= 0x9a || op >= 0xd0 && op <= 0xe2) {
            return 2;
        }
        if (op >= 0xb0 && op <= 0xba) {
            return 1;
        }
        return switch (op) {
            case 1, 0x12, 0x7b, 0x7c -> 1;
            case 2, 0x13, 0x15 -> 2;
            case 3, 0x14 -> 3;
            default -> 0;
        };
    }

    // 越界和未初始化都不能补默认值.
    static Variable read(Variable[] values, int index) {
        var value = index < values.length ? values[index] : null;
        return value != null && JavaType.INT.equals(value.type()) ? value : null;
    }

    // 指令中的寄存器号已经按无符号数解码.
    private static boolean defined(Variable[] values, int index) {
        return read(values, index) != null;
    }

    // 原始位模式仅用于已确认的整数指令.
    static ConstantValue constant(int value) {
        return new ConstantValue(value, JavaType.INT);
    }
}
