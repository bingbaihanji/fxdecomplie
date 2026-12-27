package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;
import com.bingbaihanji.bdec.dex.DexRegisterIr.Step;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.List;

/** 只读取本类声明的 int 及 int[] 实例字段. 每次访问独立求值, 包括 volatile 读. */
final class DexMemberDecoder {
    private static final JavaType INT_ARRAY = JavaType.array(JavaType.INT, 1);

    private DexMemberDecoder() {
        throw new AssertionError();
    }

    static int width(int op) {
        return switch (op) {
            case 0x21 -> 1; // array-length
            case 0x44, 0x52, 0x54 -> 2; // aget, iget, iget-object
            default -> 0;
        };
    }

    // 调用方已验证宽度, 这里只接受没有分支的块 0. AA 或 A 允许覆盖任一源寄存器.
    static Step decode(DexCode code, String owner, short[] words, int pc, int id, Variable[] values) {
        int word = Short.toUnsignedInt(words[pc]);
        int op = word & 255;
        int dest = op == 0x44 ? word >>> 8 : (word >>> 8) & 15;
        int source = op == 0x44 ? words[pc + 1] & 255 : word >>> 12;
        if (dest >= values.length || source >= values.length) {
            return null;
        }
        IrInstruction instruction;
        if (op == 0x52 || op == 0x54) {
            // this 不在整数定义表中. 若该槽已重写, 即使编号吻合也不再是原接收者.
            if (owner == null || (code.accessFlags() & AccessFlags.ACC_STATIC) != 0
                    || source != code.registers() - code.inputs() || values[source] != null) {
                return null;
            }
            var field = code.fields().get(Short.toUnsignedInt(words[pc + 1]));
            JavaType type = op == 0x52 ? JavaType.INT : INT_ARRAY;
            if (field == null || !type.descriptor().equals(field.descriptor())) {
                return null;
            }
            var receiver = new Variable(source, 0, JavaType.classType(owner), true, source);
            receiver.setName("this");
            instruction = IrInstruction.fieldLoad(id, receiver, type, pc, 0, field.name());
        } else {
            var array = values[source];
            if (array == null || !INT_ARRAY.equals(array.type())) {
                return null;
            }
            if (op == 0x21) {
                instruction = new IrInstruction(id, IrOpcode.ARRAY_LENGTH, JavaType.INT, List.of(array), pc, 0);
            } else {
                var index = DexIntDecoder.read(values, Short.toUnsignedInt(words[pc + 1]) >>> 8);
                if (index == null) {
                    return null;
                }
                instruction = new IrInstruction(id, IrOpcode.ARRAY_LOAD, JavaType.INT, List.of(array, index), pc, 0);
            }
        }
        DexIntDecoder.bind(values, dest, id, instruction);
        return new Step(instruction, null, null);
    }
}
