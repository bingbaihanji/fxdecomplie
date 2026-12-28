package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;
import static java.util.Map.entry;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 识别带空值短路的对象数组顺序查找, 只接受首次命中即返回下标的循环. */
final class DexObjectSearch {
    // 禁止实例化.
    private DexObjectSearch() {
        throw new AssertionError();
    }

    // 从输入区和定义指令恢复槽号, 不依赖查找方法的名称或调试信息.
    static DexFrontend.Preview emit(DexCode code, DexTypedRegisters slots, String header) {
        require(code != null && slots != null && header != null && !header.isBlank());
        require(code.handlers().isEmpty() && code.outputs() >= 2 && code.outputs() <= 0xffff);
        require(code.inputs() == (Modifier.isStatic(code.accessFlags()) ? 2 : 3));
        short[] words = code.units();
        int locals = code.registers() - code.inputs();
        int array = code.registers() - 2;
        int key = array + 1;
        require(words.length == 21 && locals >= 3 && key <= 15);

        // const/4 -1 必须同时供两个失败出口使用, 非空分支恰好跳过第一次返回.
        int init = operand(words[0], 0x12);
        int missing = init & 15;
        require(init >>> 4 == 15 && missing < locals);
        require(operand(words[1], 0x39) == key && 1 + words[2] == 4 && operand(words[3], 0x0f) == missing);
        int index = operand(words[4], 0x12);
        require(index < locals && index != missing);

        // 长度, 元素和布尔结果可以复用同一槽, 但不能覆盖跨迭代存活的值.
        int length = operand(words[5], 0x21);
        int limit = length & 15;
        int element = operand(words[8], 0x46);
        int matched = operand(words[13], 0x0a);
        for (int temp : new int[]{limit, element, matched}) {
            require(temp < locals && temp != missing && temp != index);
        }
        require(length >>> 4 == array && operand(words[6], 0x35) == (index | limit << 4) && 6 + words[7] == 20);
        require(words[9] == (array | index << 8));

        // 35c 的接收者必须是非空查找值, 不能交换两侧或改成静态相等判断.
        require(operand(words[10], 0x6e) == 0x20 && words[12] == (key | element << 4));
        var target = code.methods().get(Short.toUnsignedInt(words[11]));
        require(target != null && "java/lang/Object".equals(target.owner()) && "equals".equals(target.name())
                && "(Ljava/lang/Object;)Z".equals(target.descriptor())
                && (target.accessFlags() == -1 || target.accessFlags() == Modifier.PUBLIC));

        // 比较失败才自增一并回到长度检查, 成功则直接返回当前下标.
        require(operand(words[14], 0x38) == matched && 14 + words[15] == 17 && operand(words[16], 0x0f) == index);
        require(operand(words[17], 0xd8) == index && words[18] == (index | 1 << 8));
        require(19 + (byte) operand(words[19], 0x28) == 5 && operand(words[20], 0x0f) == missing);

        String values = slots.read(array, "[Ljava/lang/CharSequence;");
        String value = slots.read(key, "Ljava/lang/CharSequence;");
        var reserved = Set.of("index", "element", "matched");
        require(DexTypes.validName(values) && DexTypes.validName(value) && !values.equals(value)
                && !reserved.contains(values) && !reserved.contains(value));
        String source = header + "    if (" + value + " == null) {\n"
                + "        return -1;\n    }\n"
                + "    int index = 0;\n"
                + "    while (index < " + values + ".length) {\n"
                + "        java.lang.CharSequence element = " + values + "[index];\n"
                + "        boolean matched = " + value + ".equals(element);\n"
                + "        if (matched) {\n            return index;\n        }\n"
                + "        index++;\n    }\n    return -1;\n}\n";
        // 共享哨兵被内联, 分支和回跳仅作结构定位. 调用和结果保留同一精确行.
        var lines = Map.ofEntries(entry(0, 3), entry(1, 2), entry(3, 3), entry(4, 5), entry(5, 6), entry(6, 6),
                entry(8, 7), entry(10, 8), entry(13, 8), entry(14, 9), entry(16, 10), entry(17, 12),
                entry(19, 13), entry(20, 14));
        return new DexFrontend.Preview(source, lines, Set.of(0, 1, 6, 14, 19), List.of());
    }

    // 校验低字节操作码, 返回包含槽号或立即数的无符号高字节.
    private static int operand(short word, int opcode) {
        require((word & 255) == opcode);
        return Short.toUnsignedInt(word) >>> 8;
    }
}
