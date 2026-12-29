package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** check-cast 和 instance-of 先读原引用. 转换成功才覆盖同槽, 类型测试则写独立的布尔定义. */
record DexReferenceOp(int input, int output, String target, boolean test) {
    static DexReferenceOp read(DexCode code, short[] words, int pc, DexWorkspace workspace, String owner) {
        int a = Short.toUnsignedInt(words[pc]) >>> 8;
        boolean test = (words[pc] & 255) == 0x20;
        String name = code.types().get(Short.toUnsignedInt(words[pc + 1]));
        require(name != null);
        String descriptor = name.startsWith("[") ? name : "L" + name + ";";
        require(DexTypes.validType(descriptor));
        int base = descriptor.lastIndexOf('[') + 1;
        if (descriptor.charAt(base) == 'L') {
            workspace.verifySignatureType(descriptor.substring(base + 1, descriptor.length() - 1), owner);
        }
        return new DexReferenceOp(test ? a >>> 4 : a, test ? a & 15 : a, descriptor, test);
    }

    String result() {
        return test ? "Z" : target;
    }

    // Java 不允许在互不相关的 final 类型间直接转换. 通过 Object 保留 DEX 的运行时检查位置.
    String expression(DexTypedRegisters slots, DexWorkspace workspace, String owner, String inferred) {
        String actual = slots.descriptor(input);
        require(actual.startsWith("L") || actual.startsWith("["));
        String value = slots.read(input, actual);
        if (inferred != null) {
            require(!test && (actual.equals("Ljava/lang/Object;") || actual.equals("Ljava/lang/Number;")));
            return "(" + inferred + ") " + value;
        }
        if (!actual.equals("Ljava/lang/Object;")) {
            value = "((java.lang.Object) " + value + ")";
        }
        String type = workspace.type(target, owner);
        return test ? value + " instanceof " + type : "(" + type + ") " + value;
    }
}
