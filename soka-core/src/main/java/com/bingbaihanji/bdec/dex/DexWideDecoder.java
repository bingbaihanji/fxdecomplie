package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ir.ConstantValue;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

/** 直线片段的宽常量与成对移动. 未有浮点约束的常量只保留整数位模式, 不做数值强转. */
final class DexWideDecoder {
    private DexWideDecoder() {
        throw new AssertionError();
    }

    static int width(int op) {
        return switch (op) {
            case 4 -> 1;
            case 5, 0x16, 0x19 -> 2;
            case 6, 0x17 -> 3;
            case 0x18 -> 5;
            default -> 0;
        };
    }

    // move-wide 允许相邻重叠, 先完整读取旧的两字再一次性提交新定义.
    static DexRegisterIr.Step decode(short[] words, int pc, int id, Variable[] values) {
        int word = Short.toUnsignedInt(words[pc]);
        int op = word & 255;
        if (width(op) == 0 || width(op) > words.length - pc || op == 6 && word != 6) {
            return null;
        }
        int dest = op == 4 ? (word >>> 8) & 15 : op == 6 ? Short.toUnsignedInt(words[pc + 1]) : word >>> 8;
        if (dest + 1 >= values.length) {
            return null;
        }
        IrInstruction ir;
        if (op <= 6) {
            int src = op == 4 ? word >>> 12 : Short.toUnsignedInt(words[pc + (op == 5 ? 1 : 2)]);
            if (src + 1 >= values.length || values[src] == null || values[src] != values[src + 1]
                    || values[src].slot() != src || values[src].type().slotCount() != 2) {
                return null;
            }
            ir = IrInstruction.load(id, values[src], pc, 0);
        } else {
            long bits = switch (op) {
                case 0x16 -> words[pc + 1];
                case 0x17 -> Short.toUnsignedInt(words[pc + 1]) | words[pc + 2] << 16;
                case 0x18 -> Short.toUnsignedLong(words[pc + 1]) | Short.toUnsignedLong(words[pc + 2]) << 16
                        | Short.toUnsignedLong(words[pc + 3]) << 32 | (long) words[pc + 4] << 48;
                case 0x19 -> (long) words[pc + 1] << 48;
                default -> throw new AssertionError(op);
            };
            ir = IrInstruction.constInsn(id, new ConstantValue(bits, JavaType.LONG), pc, 0);
        }
        DexIntDecoder.bind(values, dest, id, ir);
        return new DexRegisterIr.Step(ir, null, null);
    }
}
