package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 35c 和 3rc 数组构造. 所有元素在 move-result-object 覆盖原槽之前求值. */
record DexFilledArray(String descriptor, List<Integer> sources) {
    static boolean supports(int op) {
        return op == 0x24 || op == 0x25;
    }

    // 结果不能在别的分支或异常处理器中补取. 不用宽元素猜测寄存器字数.
    static DexFilledArray read(DexCode code, short[] words, int pc) {
        require(pc + 3 < words.length && (words[pc + 3] & 255) == 0x0c);
        String type = code.types().get(Short.toUnsignedInt(words[pc + 1]));
        require(DexTypes.validType(type) && type.startsWith("[") && "IFL[".indexOf(type.charAt(1)) >= 0);
        int word = Short.toUnsignedInt(words[pc]);
        boolean range = (word & 255) == 0x25;
        int count = range ? word >>> 8 : word >>> 12;
        int packed = Short.toUnsignedInt(words[pc + 2]) | (range ? 0 : (word & 0xf00) << 8);
        require(count <= code.outputs() && (range ? packed + count <= code.registers() : count <= 5));
        var sources = new ArrayList<Integer>(count);
        for (int i = 0; i < count; i++) {
            int slot = DexInvokeDecoder.registerAt(range, packed, i);
            require(slot < code.registers());
            sources.add(slot);
        }
        return new DexFilledArray(type, List.copyOf(sources));
    }

    String expression(DexTypedRegisters slots, DexWorkspace workspace) {
        var items = new StringJoiner(", ", "new " + workspace.type(descriptor) + "{", "}");
        for (int slot : sources) {
            items.add(workspace.argument(slots, slot, descriptor.substring(1)));
        }
        return items.toString();
    }
}
