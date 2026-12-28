package com.bingbaihanji.bdec.dex;

import java.lang.constant.ClassDesc;

import javax.lang.model.SourceVersion;

/** 数值指令的寄存器和类型约束. 一元转换的 right 为 -1, 二元运算的两侧共用 input. */
record DexNumeric(int dest, String result, int left, String input, int right, String operator, int width) {
    // 只识别数值转换, int 和 long 四则运算和取余和浮点运算, 宽度以 16 位指令单元计.
    static int width(int op) {
        if ((op >= 0x81 && op <= 0x8f) || (op >= 0xb0 && op <= 0xb4)
                || (op >= 0xbb && op <= 0xbf) || (op >= 0xc6 && op <= 0xcf)) {
            return 1;
        }
        return (op >= 0x90 && op <= 0x94) || (op >= 0x9b && op <= 0x9f)
                || (op >= 0xa6 && op <= 0xaf) ? 2 : 0;
    }

    // 解码前检查指令范围, 解码后按各自描述符检查完整的寄存器区间.
    static DexNumeric read(short[] words, int pc, int registers) {
        if (words == null || pc < 0 || pc >= words.length || registers < 0 || registers > 0xffff) {
            throw new IllegalArgumentException("数值指令位置或寄存器数量越界");
        }
        int word = Short.toUnsignedInt(words[pc]);
        int op = word & 0xff;
        int units = width(op);
        if (units == 0 || units > words.length - pc) {
            throw new IllegalArgumentException("不支持或截断的数值指令: " + op);
        }

        DexNumeric value;
        if (units == 2) {
            // 23x 的第二个指令单元从低到高依次为左槽和右槽.
            int sources = Short.toUnsignedInt(words[pc + 1]);
            value = binary(op, word >>> 8, sources & 0xff, sources >>> 8, units);
        } else {
            // 12x 的 2addr 形式在写回前读取目标槽的旧值.
            int a = (word >>> 8) & 0xf;
            int b = word >>> 12;
            value = op <= 0x8f ? conversion(op, a, b) : binary(op - 0x20, a, a, b, units);
        }
        if (value.dest > registers - DexTypedRegisters.width(value.result)
                || Math.max(value.left, value.right) > registers - DexTypedRegisters.width(value.input)) {
            throw new IllegalArgumentException("数值指令寄存器越界: " + pc);
        }
        return value;
    }

    // 保留转换后的精确基本类型, 特别是 byte, char 和 short 的窄化语义.
    private static DexNumeric conversion(int op, int dest, int source) {
        String input = switch (op) {
            case 0x81, 0x82, 0x83, 0x8d, 0x8e, 0x8f -> "I";
            case 0x84, 0x85, 0x86 -> "J";
            case 0x87, 0x88, 0x89 -> "F";
            case 0x8a, 0x8b, 0x8c -> "D";
            default -> throw new IllegalArgumentException("非法转换操作码: " + op);
        };
        String result = switch (op) {
            case 0x84, 0x87, 0x8a -> "I";
            case 0x81, 0x88, 0x8b -> "J";
            case 0x82, 0x85, 0x8c -> "F";
            case 0x83, 0x86, 0x89 -> "D";
            case 0x8d -> "B";
            case 0x8e -> "C";
            case 0x8f -> "S";
            default -> throw new IllegalArgumentException("非法转换操作码: " + op);
        };
        String cast = "(" + ClassDesc.ofDescriptor(result).displayName() + ")";
        return new DexNumeric(dest, result, source, input, -1, cast, 1);
    }

    // 两种编码归一到 23x 操作码, 整数除余的异常边由副作用模型保留.
    private static DexNumeric binary(int op, int dest, int left, int right, int units) {
        String type = switch (op) {
            case 0x90, 0x91, 0x92, 0x93, 0x94 -> "I";
            case 0x9b, 0x9c, 0x9d, 0x9e, 0x9f -> "J";
            default -> op < 0xab ? "F" : "D";
        };
        String operator = switch (op) {
            case 0x90, 0x9b, 0xa6, 0xab -> "+";
            case 0x91, 0x9c, 0xa7, 0xac -> "-";
            case 0x92, 0x9d, 0xa8, 0xad -> "*";
            case 0x93, 0x9e, 0xa9, 0xae -> "/";
            case 0x94, 0x9f, 0xaa, 0xaf -> "%";
            default -> throw new IllegalArgumentException("非法二元数值操作码: " + op);
        };
        return new DexNumeric(dest, type, left, type, right, operator, units);
    }

    // SSA 只在 int-to-float 的使用点允许有符号 short 提升, 不改变定义本身的类型.
    static boolean acceptsShortPromotion(int op, String actual, String expected) {
        return op == 0x82 && "S".equals(actual) && "I".equals(expected);
    }

    // 从左到右读取旧定义, 不折叠同槽运算或改写浮点运算顺序.
    String expression(DexTypedRegisters slots) {
        // int-to-float 是唯一输入为 I 且输出为 F 的指令. short 的全部取值均可精确表示为 float.
        boolean promote = input.equals("I") && result.equals("F") && slots.descriptor(left).equals("S");
        String first = operand(slots.read(left, promote ? "S" : input));
        if (right == -1) {
            return operator + " " + first;
        }
        return first + " " + operator + " " + operand(slots.read(right, input));
    }

    // 简单变量直接使用, 复合表达式加括号以固定转换范围和运算优先级.
    private static String operand(String expression) {
        return SourceVersion.isIdentifier(expression) ? expression : "(" + expression + ")";
    }
}
