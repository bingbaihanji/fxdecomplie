package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.model.BinaryOperator;

import java.util.Optional;

/**
 * 表示 DEX 条件分支. right 为 -1 时表示常量 0, target 为代码单元的绝对下标.
 */
record DexCondition(int left, int right, BinaryOperator operator, int target) {
    // 判断原始操作码是否属于 if-test 或 if-testz.
    static boolean supports(int opcode) {
        return opcode >= 0x32 && opcode <= 0x3d;
    }

    /** 保留原有的前向分支限制, 不接受回边. */
    static Optional<DexCondition> read(short[] words, int pc, int registers) {
        return readSigned(words, pc, registers).filter(branch -> branch.target() > pc);
    }

    /** 解码有符号分支, 目标是否为其他指令的起点由建图时统一验证. */
    static Optional<DexCondition> readSigned(short[] words, int pc, int registers) {
        if (words == null || pc < 0 || pc >= words.length - 2) {
            return Optional.empty();
        }
        int word = Short.toUnsignedInt(words[pc]);
        int opcode = word & 0xff;
        if (!supports(opcode)) {
            return Optional.empty();
        }

        // 允许回边, 但不能跳向自身, 操作数或顺序后继.
        int offset = words[pc + 1];
        if (offset < -pc || offset >= words.length - pc || (offset >= 0 && offset <= 2)) {
            return Optional.empty();
        }

        // 22t 的高字节存放两个 4 位寄存器, 21t 则存放一个 8 位寄存器.
        boolean compareZero = opcode >= 0x38;
        int left = compareZero ? word >>> 8 : (word >>> 8) & 0xf;
        int right = compareZero ? -1 : word >>> 12;
        if (left >= registers || right >= registers) {
            return Optional.empty();
        }

        BinaryOperator operator = switch (opcode) {
            case 0x32, 0x38 -> BinaryOperator.EQ;
            case 0x33, 0x39 -> BinaryOperator.NE;
            case 0x34, 0x3a -> BinaryOperator.LT;
            case 0x35, 0x3b -> BinaryOperator.GE;
            case 0x36, 0x3c -> BinaryOperator.GT;
            case 0x37, 0x3d -> BinaryOperator.LE;
            default -> throw new AssertionError(opcode);
        };
        return Optional.of(new DexCondition(left, right, operator, pc + offset));
    }
}
