package com.bingbaihanji.bdec.dex;

import java.util.regex.Pattern;

/** DEX 浮点和长整数三值比较, 两个源的类型相同, 结果始终为单槽 int. */
record DexCompare(int dest, int left, int right, String input, boolean greaterOnNaN) {
    // 只接受解码器输出的带类型后缀的十进制字面量.
    private static final Pattern LITERAL = Pattern.compile("-?[0-9]+\\.[0-9]+(?:E[+-]?[0-9]+)?[FD]");

    // 23x 三值比较从 cmpl-float 到 cmp-long.
    static boolean supports(int op) {
        return op >= 0x2d && op <= 0x31;
    }

    // 23x 的首字高字节为目标槽, 次字从低到高依次为左源槽和右源槽.
    static DexCompare read(short[] words, int pc, int registers) {
        if (words == null || pc < 0 || pc > words.length - 2 || registers < 0 || registers > 0xffff) {
            throw new IllegalArgumentException("比较指令截断或寄存器数量越界");
        }
        int word = Short.toUnsignedInt(words[pc]);
        int op = word & 0xff;
        if (!supports(op)) {
            throw new IllegalArgumentException("不支持的比较操作码: " + op);
        }
        int dest = word >>> 8;
        int sources = Short.toUnsignedInt(words[pc + 1]);
        int left = sources & 0xff;
        int right = sources >>> 8;
        String input = op == 0x31 ? "J" : op <= 0x2e ? "F" : "D";
        // 目标可以覆盖源, 但两个宽源必须完整且不能只重叠一槽.
        int width = DexTypedRegisters.width(input);
        if (dest >= registers || Math.max(left, right) > registers - width
                || width == 2 && Math.abs(left - right) == 1) {
            throw new IllegalArgumentException("比较寄存器区间非法: " + pc);
        }
        return new DexCompare(dest, left, right, input, op == 0x2e || op == 0x30);
    }

    // 先读取两个源操作数, 再由调用方将三值比较结果写回目标槽.
    String expression(DexTypedRegisters slots) {
        // 长整数共用有符号三值判断, 避免减法溢出和限定名被字段遮蔽.
        // 浮点正负零由相等分支返回 0, NaN 使两次判断都为假, 由末支体现 cmpg 和 cmpl 的差异.
        String a = operand(slots.read(left, input));
        String b = operand(slots.read(right, input));
        return greaterOnNaN
                ? "(" + a + " < " + b + " ? -1 : " + a + " == " + b + " ? 0 : 1)"
                : "(" + a + " > " + b + " ? 1 : " + a + " == " + b + " ? 0 : -1)";
    }

    // 三元表达式可能重复求值, 限定为参数名, 已绑定的局部变量或同类型字面量.
    private String operand(String value) {
        boolean literal = input.equals("J") ? value.matches("-?[0-9]+L")
                : value.endsWith(input) && LITERAL.matcher(value).matches();
        if (DexTypes.validName(value) || literal) {
            return value;
        }
        throw new IllegalArgumentException("比较操作数不能安全地重复求值");
    }
}
