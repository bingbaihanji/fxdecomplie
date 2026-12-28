package com.bingbaihanji.bdec.dex;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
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

    // 建图和直接解码共用寄存器字检查, 不依赖方法引用或父类解析.
    static void checkRegisters(DexCode code, short[] words, int pc) {
        require(code != null && words != null && pc >= 0 && pc <= words.length - 3);
        int word = Short.toUnsignedInt(words[pc]);
        int op = word & 255;
        require(DexInvokeDecoder.typedWidth(op) == 3);
        boolean range = op >= 0x74;
        int count = range ? word >>> 8 : word >>> 12;
        require(count <= code.outputs() && (count > 0 || op == 0x71 || op == 0x77));
        int args = Short.toUnsignedInt(words[pc + 2]);
        if (range) {
            require(args + count <= code.registers());
        } else {
            require(count <= 5);
            // 35c 的第五个寄存器位于首字的 G 字段.
            int packed = args | (word & 0xf00) << 8;
            for (int i = 0; i < count; i++) {
                require(DexInvokeDecoder.registerAt(false, packed, i) < code.registers());
            }
        }
    }

    // count 计寄存器字而非参数个数, 宽参数必须占用连续两字.
    static DexTypedCall read(DexCode code, short[] words, int pc) {
        checkRegisters(code, words, pc);
        int word = Short.toUnsignedInt(words[pc]);
        int op = word & 255;
        boolean range = op >= 0x74;
        int count = range ? word >>> 8 : word >>> 12;
        int encoded = Short.toUnsignedInt(words[pc + 2]) | (range ? 0 : (word & 0xf00) << 8);
        var method = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
        require(method != null && method.owner() != null && method.descriptor() != null);
        require(!method.owner().startsWith("[") || arrayClone(method, op));
        if (DexInvokeDecoder.isSuper(op)) {
            require(!Modifier.isStatic(code.accessFlags()) && code.inputs() > 0 && code.inputs() <= code.registers());
            // 仅检查符号和已知声明标志, 父类关系和访问权限仍需工作区证明.
            require(DexInvokeDecoder.validTarget(method, null, false, false));
            require(method.accessFlags() == -1 || !Modifier.isAbstract(method.accessFlags()));
        }
        var proto = MethodTypeDesc.ofDescriptor(method.descriptor());
        int index = 0;
        int receiver = op == 0x71 || op == 0x77 ? -1 : DexInvokeDecoder.registerAt(range, encoded, index++);
        var args = new ArrayList<Argument>();
        for (var param : proto.parameterList()) {
            require(index < count);
            int slot = DexInvokeDecoder.registerAt(range, encoded, index++);
            String type = param.descriptorString();
            // 标记在原始原型中保留. 这里只按单字读取, 单独校验空值和实际桥接后才允许省略.
            if (type.endsWith("-IA;")) {
                require(type.startsWith("L") && method.name().equals("<init>") && (op == 0x70 || op == 0x76)
                        && index == count && DexConstructorBridge.hasMarker(method.descriptor()));
                type = "Ljava/lang/Object;";
            }
            if (DexTypedRegisters.width(type) == 2) {
                require(index < count && DexInvokeDecoder.registerAt(range, encoded, index++) == slot + 1);
            }
            args.add(new Argument(slot, type));
        }
        require(index == count);
        return new DexTypedCall(method, receiver, List.copyOf(args), proto.returnType().descriptorString());
    }
}
