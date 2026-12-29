package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.Map;

/** 只折叠经过验证的 map[enumValue.ordinal()] 读取. 标签键是数组元素值, 不是枚举序号. */
record DexEnumSwitch(int ordinalPc, int receiver, int arrayPc, int result, Map<Integer, String> labels,
                     String enumType) {
    /** 仅记录字段读取至数组槽被覆盖的局部证据, 不能据此单独还原标签. */
    private record Lookup(DexCode.FieldRef field, String enumOwner, int ordinalPc, int receiver, int result) {}

    // 保留求值调用供普通 SSA 和发射器核验. 单入口及被消去寄存器的后续活性由分支区域核对.
    static DexEnumSwitch read(DexCode code, String owner, DexWorkspace workspace) {
        var use = lookup(code);
        var labels = DexEnumSwitchMap.read(workspace, owner, use.field(), use.enumOwner());
        // 所有读取都须证明数组不逃逸. 只重读命中方法, 不递归执行整套 switch 还原.
        var keys = DexEnumSwitchUses.readers(workspace.completeFiles(owner), owner, use.field());
        var def = workspace.definition(owner).orElseThrow(IllegalArgumentException::new);
        for (String key : keys) {
            var other = lookup(def.read(owner, key).orElseThrow(IllegalArgumentException::new));
            require(other.field().equals(use.field()) && other.enumOwner().equals(use.enumOwner()));
        }
        return new DexEnumSwitch(use.ordinalPc(), use.receiver(), use.ordinalPc() + 4, use.result(),
                labels, "L" + use.enumOwner() + ";");
    }

    // 只认无异常边的方法入口. 从读表到数组槽覆盖之间不得有任意分支或别名传递.
    private static Lookup lookup(DexCode code) {
        var words = code.units();
        require(code.handlers().isEmpty() && words.length >= 8 && (words[0] & 255) == 0x62);
        int fieldId = Short.toUnsignedInt(words[1]);
        var field = code.fieldRefs().get(fieldId);
        require(field != null && "[I".equals(field.descriptor()) && !code.fields().containsKey(fieldId));
        int array = Short.toUnsignedInt(words[0]) >>> 8;
        int ordinalPc = 2;
        var call = DexTypedCall.read(code, words, ordinalPc);
        if (!"ordinal".equals(call.method().name())) {
            // 不跳过任意指令, 只允许一次返回同型枚举的调用并立即接收其结果.
            require(ordinalPc <= words.length - 10 && (words[ordinalPc + 3] & 255) == 0x0c);
            verifyEvaluation(call, array);
            int value = Short.toUnsignedInt(words[ordinalPc + 3]) >>> 8;
            ordinalPc += 4;
            var ordinal = DexTypedCall.read(code, words, ordinalPc);
            require(ordinal.receiver() == value && call.result().equals(ordinal.receiverType()));
            call = ordinal;
        }
        String enumOwner = call.method().owner();
        require(DexTypes.validOwner(enumOwner) && call.receiver() != array);
        DexEnumSwitchMap.verifyOrdinal(words, ordinalPc, call, enumOwner);
        int index = Short.toUnsignedInt(words[ordinalPc + 3]) >>> 8;
        int arrayPc = ordinalPc + 4;
        var read = DexArrayOp.read(words, arrayPc, code.registers());
        require(read.op() == 0x44 && read.array() == array && read.index() == index && index != array);
        // D8 要么将映射值写回数组槽, 要么紧接着用比较常量覆盖它.
        int next = arrayPc + 2;
        require(read.value() == array || next < words.length && (words[next] & 255) == 0x12
                && (words[next] >>> 8 & 15) == array);
        return new Lookup(field, enumOwner, ordinalPc, call.receiver(), read.value());
    }

    // 防止求值过程泄漏合成数组, 宽参数的第二个字同样不得使用数组槽.
    private static void verifyEvaluation(DexTypedCall call, int array) {
        require(call.receiver() != array);
        for (var arg : call.arguments()) {
            require(array < arg.slot() || array >= arg.slot() + DexTypedRegisters.width(arg.type()));
        }
    }
}
