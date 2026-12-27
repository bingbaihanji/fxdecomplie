package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;
import com.bingbaihanji.bdec.dex.DexRegisterIr.Step;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.type.TypeKind;

import java.util.List;

/** 本类 this 字段读写, 静态数组读取和数组操作. 每次访问独立求值, 包括 volatile 访问. */
final class DexMemberDecoder {
    // aget 只支持 int[] 元素读取.
    private static final JavaType INT_ARRAY = JavaType.array(JavaType.INT, 1);

    // 禁止实例化.
    private DexMemberDecoder() {
        throw new AssertionError();
    }

    // 按 16 位代码单元计数, 不接受其他宽度或类型的字段指令.
    static int width(int op) {
        return switch (op) {
            case 0x21 -> 1; // array-length
            case 0x44, 0x52, 0x54, 0x59, 0x5b, 0x62 -> 2; // aget, iget, iget-object, iput, iput-object, sget-object
            default -> 0;
        };
    }

    // 22c 的 A 在 iput 时是来源而非目标. 21c 和 23x 使用完整的 AA.
    static Step decode(DexCode code, String owner, short[] words, int pc, int id, int block, Variable[] values) {
        if (pc < 0 || pc >= words.length || values.length != code.registers()) {
            return null;
        }
        int word = Short.toUnsignedInt(words[pc]);
        int op = word & 255;
        int size = width(op);
        int reg = op == 0x44 || op == 0x62 ? word >>> 8 : (word >>> 8) & 15;
        if (size == 0 || size > words.length - pc || reg >= values.length) {
            return null;
        }
        if (op == 0x21 || op == 0x44) {
            return arrayRead(words, pc, id, block, values, reg, op);
        }

        var field = code.fields().get(Short.toUnsignedInt(words[pc + 1]));
        if (field == null || field.isStatic() != (op == 0x62) || !DexTypes.validOwner(owner)) {
            return null;
        }
        var type = DexTypes.fieldType(field.descriptor());
        boolean integerAccess = op == 0x52 || op == 0x59;
        if (type == null || integerAccess != JavaType.INT.equals(type)) {
            return null;
        }
        IrInstruction instruction;
        if (op == 0x62) {
            if (type.kind() != TypeKind.ARRAY || owner.indexOf('$') >= 0) {
                return null;
            }
            String name = owner.replace('/', '.') + "." + field.name();
            instruction = IrInstruction.fieldLoad(id, null, type, pc, block, name);
        } else {
            int source = word >>> 12;
            // 只有未被覆盖的实例输入首槽仍表示 this, 不接受同型对象作为替身.
            if ((code.accessFlags() & AccessFlags.ACC_STATIC) != 0 || source >= values.length
                    || source != code.registers() - code.inputs() || values[source] != null) {
                return null;
            }
            var receiver = new Variable(source, 0, JavaType.classType(owner), true, source);
            receiver.setName("this");
            if (op == 0x59 || op == 0x5b) {
                var value = values[reg];
                if (field.isFinal() || value == null || !type.equals(value.type())) {
                    return null;
                }
                // 写入只消费旧版本, 即使紧接着读取同一字段也不能转发或合并.
                var store = IrInstruction.fieldStore(id, receiver, value, pc, block, field.name());
                return new Step(store, null, null);
            }
            instruction = IrInstruction.fieldLoad(id, receiver, type, pc, block, field.name());
        }
        DexIntDecoder.bind(values, reg, id, instruction);
        return new Step(instruction, null, null);
    }

    // 先捕获数组和索引的旧版本, 再允许目标覆盖源寄存器.
    private static Step arrayRead(short[] words, int pc, int id, int block, Variable[] values, int dest, int op) {
        int source = op == 0x44 ? words[pc + 1] & 255 : Short.toUnsignedInt(words[pc]) >>> 12;
        var array = source < values.length ? values[source] : null;
        if (array == null || array.type().kind() != TypeKind.ARRAY
                || (op == 0x44 && !INT_ARRAY.equals(array.type()))) {
            return null;
        }
        IrInstruction instruction;
        if (op == 0x21) {
            instruction = new IrInstruction(id, IrOpcode.ARRAY_LENGTH, JavaType.INT, List.of(array), pc, block);
        } else {
            var index = DexIntDecoder.read(values, Short.toUnsignedInt(words[pc + 1]) >>> 8);
            if (index == null) {
                return null;
            }
            instruction = new IrInstruction(id, IrOpcode.ARRAY_LOAD, JavaType.INT, List.of(array, index), pc, block);
        }
        DexIntDecoder.bind(values, dest, id, instruction);
        return new Step(instruction, null, null);
    }
}
