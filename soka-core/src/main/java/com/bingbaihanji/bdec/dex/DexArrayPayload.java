package com.bingbaihanji.bdec.dex;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.StringJoiner;
import java.util.TreeSet;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 只合并直线代码中等长的新数组与紧邻的 fill-array-data. 数据区不参加 CFG 或异常 SSA. */
final class DexArrayPayload {
    private DexArrayPayload() {
        throw new AssertionError();
    }

    // 每个跳转偏移相对填充指令而非分配点, 只允许引用尾部完整对齐的数据块.
    static void verifyTail(short[] words, int end, List<Integer> fills, int[] widths, DexCode code) {
        require(code.handlers().isEmpty());
        int previous = -1;
        var targets = new TreeSet<Integer>();
        for (int pc = 0; pc < end; pc += widths[pc]) {
            int op = words[pc] & 255;
            require(!DexCondition.supports(op) && (op < 0x27 || op > 0x2a)
                    && (op < 0xe || op > 0x11 || pc == end - 1));
            if (op == 0x26) {
                require(previous >= 0 && (words[previous] & 255) == 0x23);
                int array = Short.toUnsignedInt(words[previous]) >>> 8;
                require((array & 15) == Short.toUnsignedInt(words[pc]) >>> 8);
                int target = target(words, pc);
                require(target >= end && (target & 1) == 0 && target <= words.length - 4
                        && words[target] == 0x300 && number(words, target + 2) > 0);
                String type = code.types().get(Short.toUnsignedInt(words[previous + 1]));
                require(type != null && type.length() == 2 && type.startsWith("[") && words[target + 1] == switch (type) {
                    case "[Z", "[B" -> 1;
                    case "[S", "[C" -> 2;
                    case "[F", "[I" -> 4;
                    case "[J", "[D" -> 8;
                    default -> throw new IllegalArgumentException();
                });
                targets.add(target);
            }
            previous = pc;
        }
        require(targets.size() == fills.size());
        for (int target : targets) {
            if ((end & 1) != 0) {
                require(end < words.length && words[end++] == 0);
            }
            require(target == end);
            long bytes = (long) words[target + 1] * number(words, target + 2);
            require(bytes <= (words.length - target - 4) * 2L);
            end = target + 4 + ((int) bytes + 1) / 2;
        }
        require(end == words.length);
    }

    // 同一长度常量可能被多个数组共享, 只能依据分配点之前的唯一到达定义核对.
    static void verifyLength(short[] words, int allocation, int slot, DexExceptionSsa reaching) {
        var sources = reaching.sources(allocation, slot);
        require(sources.size() == 1);
        int pc = sources.iterator().next();
        require(pc >= 0 && length(words, pc, slot) == number(words, target(words, allocation + 2) + 2));
    }

    private static int length(short[] words, int pc, int slot) {
        int a = Short.toUnsignedInt(words[pc]) >>> 8;
        if ((words[pc] & 255) == 0x12) {
            require((a & 15) == slot);
            return words[pc] >> 12;
        }
        require(a == slot);
        return switch (words[pc] & 255) {
            case 0x13 -> words[pc + 1];
            case 0x14 -> number(words, pc + 1);
            default -> throw new IllegalArgumentException();
        };
    }

    private static int target(short[] words, int pc) {
        int offset = number(words, pc + 1);
        require(offset > 0 && offset < words.length - pc);
        return pc + offset;
    }

    private static int number(short[] words, int index) {
        return Short.toUnsignedInt(words[index]) | words[index + 1] << 16;
    }

    // 载荷已经完整核准. 按分量而非存储宽度区分有符号值, 字符和浮点位模式.
    static String elements(short[] words, int pc, String type) {
        int start = target(words, pc);
        int count = number(words, start + 2);
        var data = ByteBuffer.allocate(words[start + 1] * count + 1).order(ByteOrder.LITTLE_ENDIAN);
        for (int index = start + 4; data.remaining() >= 2; index++) {
            data.putShort(words[index]);
        }
        data.flip();
        var result = new StringJoiner(", ", "{", "}");
        for (int i = 0; i < count; i++) {
            long bits = switch (type) {
                case "[Z", "[B" -> data.get();
                case "[C" -> data.getChar();
                case "[S" -> data.getShort();
                case "[I", "[F" -> data.getInt();
                case "[J", "[D" -> data.getLong();
                default -> throw new IllegalArgumentException();
            };
            result.add(DexTypedMethod.literal(type.substring(1), bits));
        }
        return result.toString();
    }
}
