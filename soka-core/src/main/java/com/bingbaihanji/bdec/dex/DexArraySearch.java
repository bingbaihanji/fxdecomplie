package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 识别 D8 的浮点数组顺序搜索, 只在两个退出分支共享同一索引返回时还原循环. */
final class DexArraySearch {
    // 禁止实例化.
    private DexArraySearch() {
        throw new AssertionError();
    }

    // 两版布局相同, 从输入区和定义指令提取槽号, 不依赖调试名称.
    static DexFrontend.Preview emit(DexCode code, DexTypedRegisters slots, String header) {
        require(code != null && slots != null && header != null && !header.isBlank());
        require(code.handlers().isEmpty() && code.outputs() == 0);
        require(code.inputs() == (Modifier.isStatic(code.accessFlags()) ? 3 : 4));
        short[] words = code.units();
        int locals = code.registers() - code.inputs();
        int array = code.registers() - 3;
        int limit = array + 1;
        int threshold = array + 2;
        // if-ge 使用两个四位槽, 索引和元素临时槽必须独立且不能覆盖输入.
        require(words.length == 13 && locals >= 2 && limit <= 15);
        int index = operand(words[0], 0x12);
        int value = operand(words[3], 0x44);
        require(index < locals && value < locals && index != value);

        // const/4 的高半字必须为零, if-ge 在任何数组访问前检查调用方给出的上界.
        require(index < 16 && operand(words[1], 0x35) == (index | limit << 4) && 1 + words[2] == 12);
        require(words[4] == (array | index << 8));
        // cmpg-float 在任一操作数为 NaN 时返回正值, if-gez 退出, 继续条件只能是严格小于.
        require(operand(words[5], 0x2e) == value && words[6] == (value | threshold << 8));
        require(operand(words[7], 0x3b) == value && 7 + words[8] == 12);
        // 只允许原槽自增一并回到长度检查, 两个退出路径均返回未经修改的索引.
        require(operand(words[9], 0xd8) == index && words[10] == (index | 1 << 8));
        require(11 + (byte) operand(words[11], 0x28) == 1 && operand(words[12], 0x0f) == index);

        String values = slots.read(array, "[F");
        String length = slots.read(limit, "I");
        String bound = slots.read(threshold, "F");
        require(DexTypes.validName(values) && DexTypes.validName(length) && DexTypes.validName(bound));
        var names = Set.of(values, length, bound);
        String local = "index";
        for (int suffix = 1; names.contains(local); suffix++) {
            local = "index" + suffix;
        }
        String item = "element";
        for (int suffix = 1; names.contains(item); suffix++) {
            item = "element" + suffix;
        }
        String source = header + "    int " + local + " = 0;\n"
                + "    while (" + local + " < " + length + ") {\n"
                + "        float " + item + " = " + values + "[" + local + "];\n"
                + "        if (!(" + item + " < " + bound + ")) break;\n"
                + "        " + local + "++;\n    }\n"
                + "    return " + local + ";\n}\n";
        // 独立保留数组读取和比较行, 合并的退出跳转与回跳仅作为结构位置.
        var lines = Map.of(0, 2, 1, 3, 3, 4, 5, 5, 7, 5, 9, 6, 11, 7, 12, 8);
        return new DexFrontend.Preview(source, lines, Set.of(7, 11), List.of());
    }

    // 校验首字操作码并提取无符号高字节, 不截断保留位或立即数.
    private static int operand(short word, int opcode) {
        require((word & 0xff) == opcode);
        return Short.toUnsignedInt(word) >>> 8;
    }
}
