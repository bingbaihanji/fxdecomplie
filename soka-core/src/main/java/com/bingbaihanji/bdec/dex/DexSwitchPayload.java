package com.bingbaihanji.bdec.dex;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** 保存 DEX switch 的寄存器和表地址. targets 按键升序映射到绝对代码单元地址, 不含 default. */
record DexSwitchPayload(int pc, int register, int payload, Map<Integer, Integer> targets) {
    // 保留解码顺序并隔离调用方对原始映射的修改.
    DexSwitchPayload {
        targets = Collections.unmodifiableMap(new LinkedHashMap<>(targets));
    }

    /** 解码 31t 指令及末尾的分支表. 实际指令边界, 对齐填充和 default 由调用方验证. */
    static Optional<DexSwitchPayload> read(short[] words, int pc, int registers) {
        if (words == null || pc < 0 || pc > words.length - 3) {
            return Optional.empty();
        }
        int word = Short.toUnsignedInt(words[pc]);
        int opcode = word & 0xff;
        int register = word >>> 8;
        boolean packed = opcode == 0x2b;
        if ((!packed && opcode != 0x2c) || register >= registers) {
            return Optional.empty();
        }

        // 表和分支的偏移都相对 switch 指令. 先检查偏移再相加, 避免地址溢出.
        int offset = readInt(words, pc + 1);
        if (offset <= 3 || offset > words.length - pc - 2) {
            return Optional.empty();
        }
        int payload = pc + offset;
        if ((payload & 1) != 0 || words[payload] != (packed ? 0x0100 : 0x0200)) {
            return Optional.empty();
        }

        // packed 只存首键, sparse 存全部键. 目标数组必须恰好结束于代码末尾.
        int count = Short.toUnsignedInt(words[payload + 1]);
        int size = packed ? 4 + 2 * count : 2 + 4 * count;
        if (count < 1 || count > 1024 || size != words.length - payload) {
            return Optional.empty();
        }
        int firstKey = readInt(words, payload + 2);
        if (packed && (long) firstKey + count - 1 > Integer.MAX_VALUE) {
            return Optional.empty();
        }

        int targetStart = words.length - 2 * count;
        Map<Integer, Integer> targets = new LinkedHashMap<>();
        int previousKey = firstKey;
        for (int i = 0; i < count; i++) {
            int key = packed ? firstKey + i : readInt(words, payload + 2 + 2 * i);
            if (i > 0 && key <= previousKey) {
                return Optional.empty();
            }
            int branch = readInt(words, targetStart + 2 * i);
            if (branch < 3 || branch >= offset) {
                return Optional.empty();
            }
            targets.put(key, pc + branch);
            previousKey = key;
        }
        return Optional.of(new DexSwitchPayload(pc, register, payload, targets));
    }

    // 按低位在前的顺序合并两个代码单元, 保留高位的符号.
    private static int readInt(short[] words, int index) {
        return Short.toUnsignedInt(words[index]) | (words[index + 1] << 16);
    }
}
