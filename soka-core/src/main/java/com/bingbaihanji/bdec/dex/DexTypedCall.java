package com.bingbaihanji.bdec.dex;

import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.List;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 35c/3rc 调用的实参首槽. 约束与发射共用一次原型和宽参数校验. */
record DexTypedCall(DexCode.Method method, int receiver, List<Argument> arguments, String result) {
    record Argument(int slot, String type) {}

    // 数组没有普通类声明, 只允许虚分派的无参浅复制, 返回值仍按原始擦除原型绑定.
    static boolean arrayClone(DexCode.Method method, int op) {
        return (op == 0x6e || op == 0x74) && method.owner().startsWith("[") && DexTypes.validType(method.owner())
                && method.accessFlags() == -1 && method.name().equals("clone")
                && method.descriptor().equals("()Ljava/lang/Object;");
    }

    // 数组所有者已经是描述符, 不能再包一层对象类型标记.
    String receiverType() {
        return method.owner().startsWith("[") ? method.owner() : "L" + method.owner() + ";";
    }

    // 已通过图的边界检查, count 计寄存器字而非参数个数.
    static DexTypedCall read(DexCode code, short[] words, int pc) {
        int word = Short.toUnsignedInt(words[pc]);
        int op = word & 255;
        boolean range = op >= 0x74;
        int count = range ? word >>> 8 : word >>> 12;
        int encoded = Short.toUnsignedInt(words[pc + 2]) | (range ? 0 : (word & 0xf00) << 8);
        var method = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
        require(method != null);
        require(!method.owner().startsWith("[") || arrayClone(method, op));
        var proto = MethodTypeDesc.ofDescriptor(method.descriptor());
        int index = 0;
        int receiver = op == 0x71 || op == 0x77 ? -1 : DexInvokeDecoder.registerAt(range, encoded, index++);
        var args = new ArrayList<Argument>();
        for (var param : proto.parameterList()) {
            require(index < count);
            int slot = DexInvokeDecoder.registerAt(range, encoded, index++);
            String type = param.descriptorString();
            if (DexTypedRegisters.width(type) == 2) {
                require(index < count && DexInvokeDecoder.registerAt(range, encoded, index++) == slot + 1);
            }
            args.add(new Argument(slot, type));
        }
        require(index == count);
        return new DexTypedCall(method, receiver, List.copyOf(args), proto.returnType().descriptorString());
    }
}
