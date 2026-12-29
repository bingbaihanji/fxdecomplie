package com.bingbaihanji.bdec.dex;

import java.lang.constant.ClassDesc;

import javax.lang.model.SourceVersion;

/** 数值指令的寄存器和类型约束. 一元运算的 right 为 -1, 二元运算的右侧类型由 rightInput() 给出. */
record DexNumeric(int dest, String result, int left, String input, int right, String operator, int width) {
    // 一元和双地址运算使用 12x, 三寄存器运算使用 23x. 宽度以 16 位指令单元计.
    static int width(int op) {
        if ((op >= 0x7b && op <= 0x8f) || (op >= 0xb0 && op <= 0xcf)) {
            return 1;
        }
        return op >= 0x90 && op <= 0xaf ? 2 : 0;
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
            value = op <= 0x8f ? unary(op, a, b) : binary(op - 0x20, a, a, b, units);
        }
        if (value.dest > registers - DexTypedRegisters.width(value.result)
                || value.left > registers - DexTypedRegisters.width(value.input)
                || (value.right >= 0 && value.right > registers - DexTypedRegisters.width(value.rightInput()))) {
            throw new IllegalArgumentException("数值指令寄存器越界: " + pc);
        }
        return value;
    }

    // 取负和按位取反保持输入类型, 转换则保留 byte, char 和 short 等精确的窄化类型.
    private static DexNumeric unary(int op, int dest, int source) {
        String input = switch (op) {
            case 0x7b, 0x7c, 0x81, 0x82, 0x83, 0x8d, 0x8e, 0x8f -> "I";
            case 0x7d, 0x7e, 0x84, 0x85, 0x86 -> "J";
            case 0x7f, 0x87, 0x88, 0x89 -> "F";
            case 0x80, 0x8a, 0x8b, 0x8c -> "D";
            default -> throw new IllegalArgumentException("非法一元数值操作码: " + op);
        };
        if (op <= 0x80) {
            String operator = op == 0x7c || op == 0x7e ? "~" : "-";
            return new DexNumeric(dest, input, source, input, -1, operator, 1);
        }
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
            case 0x90, 0x91, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9a -> "I";
            case 0x9b, 0x9c, 0x9d, 0x9e, 0x9f, 0xa0, 0xa1, 0xa2, 0xa3, 0xa4, 0xa5 -> "J";
            default -> op < 0xab ? "F" : "D";
        };
        String operator = switch (op) {
            case 0x90, 0x9b, 0xa6, 0xab -> "+";
            case 0x91, 0x9c, 0xa7, 0xac -> "-";
            case 0x92, 0x9d, 0xa8, 0xad -> "*";
            case 0x93, 0x9e, 0xa9, 0xae -> "/";
            case 0x94, 0x9f, 0xaa, 0xaf -> "%";
            case 0x95, 0xa0 -> "&";
            case 0x96, 0xa1 -> "|";
            case 0x97, 0xa2 -> "^";
            case 0x98, 0xa3 -> "<<";
            case 0x99, 0xa4 -> ">>";
            case 0x9a, 0xa5 -> ">>>";
            default -> throw new IllegalArgumentException("非法二元数值操作码: " + op);
        };
        return new DexNumeric(dest, type, left, type, right, operator, units);
    }

    // 移位距离始终为单槽 int, 即使左操作数和结果为双槽 long.
    String rightInput() {
        return switch (operator) {
            case "<<", ">>", ">>>" -> "I";
            default -> input;
        };
    }

    // 数值指令只在显式 int-to-byte 时接受布尔值, 不参与普通数值提升.
    static boolean acceptsConversion(int op, String actual, String expected) {
        return (op == 0x8d && "Z".equals(actual) && "I".equals(expected))
                || acceptsShortPromotion(op, actual, expected);
    }

    // 只在元素访问处还原布尔索引, 其他索引仍要求精确的 int 定义.
    static String arrayIndex(DexTypedRegisters slots, int slot) {
        return "Z".equals(slots.descriptor(slot)) ? booleanAsInt(slots.read(slot, "Z")) : slots.read(slot, "I");
    }

    // 按 DEX 的零一编码投影, 不改变布尔定义或重复求值.
    private static String booleanAsInt(String value) {
        return "(" + value + " ? 1 : 0)";
    }

    // 显式转换固定目标类型, 防止重载分派变化.
    static String booleanAsByte(String value) {
        return "((byte) " + booleanAsInt(value) + ")";
    }

    // 保留 SSA 入口名. 只允许整数运算的 int 输入提升, long 移位只有距离满足该条件.
    static boolean acceptsShortPromotion(int op, String actual, String expected) {
        if (!"I".equals(expected)) {
            return false;
        }
        if (op == 0x82) {
            return "S".equals(actual);
        }
        // 将 2addr 归一到对应的 23x 操作码, 不接纳调用, 返回或其他类型转换.
        int base = op >= 0xb0 && op <= 0xcf ? op - 0x20 : op;
        return isNarrowInteger(actual) && (base == 0x7b || base == 0x7c
                || (base >= 0x90 && base <= 0x9a) || (base >= 0xa3 && base <= 0xa5));
    }

    // boolean 虽然也占单槽, 但不能参与 Java 整型提升.
    private static boolean isNarrowInteger(String type) {
        return "B".equals(type) || "S".equals(type) || "C".equals(type);
    }

    // 从左到右读取旧定义, 不折叠同槽运算或改写浮点运算顺序.
    String expression(DexTypedRegisters slots) {
        if (right == -1 && input.equals("I") && result.equals("B") && "Z".equals(slots.descriptor(left))) {
            return booleanAsByte(slots.read(left, "Z"));
        }
        String first = operand(slots, left, input);
        if (right == -1) {
            return operator.startsWith("(") ? operator + " " + first : operator + first;
        }
        return first + " " + operator + " " + operand(slots, right, rightInput());
    }

    // 按原类型读取, 由 Java 对 byte 和 short 做符号扩展, 对 char 做零扩展.
    private String operand(DexTypedRegisters slots, int slot, String expected) {
        String actual = slots.descriptor(slot);
        boolean integerOp = right >= 0 || result.equals("I");
        boolean shortToFloat = result.equals("F") && "S".equals(actual);
        boolean promote = expected.equals("I") && ((integerOp && isNarrowInteger(actual)) || shortToFloat);
        String expression = slots.read(slot, promote ? actual : expected);
        // 复合表达式加括号以固定转换范围和运算优先级.
        return SourceVersion.isIdentifier(expression) ? expression : "(" + expression + ")";
    }
}
