package com.bingbaihanji.bdec.dex;

import java.util.HashMap;
import java.util.List;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 单入口逐元素循环: 以数组长度为上界, 读取两个元素, 调用同型二元函数并写回. */
final class DexArrayLoop {
    private final short[] words;
    private final int locals;
    private final HashMap<Integer, Integer> lines = new HashMap<>();
    private int pc;

    private DexArrayLoop(DexCode code) {
        words = code.units();
        locals = code.registers() - code.inputs();
    }

    static DexFrontend.Preview emit(DexCode code, DexTypedRegisters slots, String owner, String header) {
        return new DexArrayLoop(code).decode(code, slots, owner, header);
    }

    // 每条可抛指令独立成行, 数组别名和越界情况下也不能交换两个读取或提前执行写入检查.
    private DexFrontend.Preview decode(DexCode code, DexTypedRegisters slots, String owner, String header) {
        int init = take(0x12, 1, 2);
        int index = init & 15;
        require(init < 16 && index < locals);
        int head = pc;
        int length = take(0x21, 1, 4);
        require((length & 15) < locals && (length & 15) != index);
        int bound = length >>> 4;
        String array = slots.descriptor(bound);
        require(array.equals("[F") || array.equals("[I"));
        String element = array.substring(1);
        String type = DexTypedMethod.type(element);
        String limit = slots.read(bound, array);
        int branch = pc;
        require(take(0x35, 2, 4) == index + (length & 15) * 16);
        int end = branch + words[branch + 1];
        int left = take(0x44, 2, 5);
        String first = array(slots, array, index);
        int right = take(0x44, 2, 6);
        String second = array(slots, array, index);
        require(left < locals && right < locals && index != left && index != right && left != right);
        int call = pc;
        require(take(0x71, 3, 7) == 0x20 && code.outputs() >= 2);
        var method = code.methods().get(Short.toUnsignedInt(words[call + 1]));
        require(DexInvokeDecoder.validTarget(method, owner, true, false));
        require(method.descriptor().equals("(" + element + element + ")" + element));
        String target = method.owner().replace('/', '.');
        require(!target.matches("(?:p[0-9]+|index|firstValue|secondValue|combined)(?:\\..*)?"));
        int args = Short.toUnsignedInt(words[call + 2]);
        String a = operand(args & 15, left, right);
        String b = operand(args >>> 4 & 15, left, right);
        int dest = take(0x0a, 1, 7);
        require(dest < locals && dest != index && take(0x4b, 2, 8) == dest);
        String out = array(slots, array, index);
        require(take(0xd8, 2, 9) == index && words[pc - 1] == 256 + index);
        int back = pc;
        require(back + (byte) take(0x28, 1, 10) == head && pc == end);
        require(take(0x0e, 1, 11) == 0 && pc == words.length);
        String source = header + "    int index = 0;\n"
                + "    while (true) {\n"
                + "        if (index >= " + limit + ".length) break;\n"
                + "        " + type + " firstValue = " + first + "[index];\n"
                + "        " + type + " secondValue = " + second + "[index];\n"
                + "        " + type + " combined = " + target + "." + method.name() + "(" + a + ", " + b + ");\n"
                + "        " + out + "[index] = combined;\n"
                + "        index++;\n    }\n    return;\n}\n";
        // 长度计算和比较共用条件行, 回跳落在循环闭括号.

        return new DexFrontend.Preview(source, lines, Set.of(branch, back), List.of());
    }

    private static String operand(int slot, int left, int right) {
        require(slot == left || slot == right);
        return slot == left ? "firstValue" : "secondValue";
    }

    private String array(DexTypedRegisters slots, String type, int index) {
        int pair = Short.toUnsignedInt(words[pc - 1]);
        require(pair >>> 8 == index);
        return slots.read(pair & 255, type);
    }

    private int take(int opcode, int size, int line) {
        require(pc <= words.length - size && (words[pc] & 255) == opcode);
        lines.put(pc, line);
        int value = Short.toUnsignedInt(words[pc]) >>> 8;
        pc += size;
        return value;
    }
}
