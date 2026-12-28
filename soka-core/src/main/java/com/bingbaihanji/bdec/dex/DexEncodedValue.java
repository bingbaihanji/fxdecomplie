package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.util.HexFormat;
import java.util.function.IntFunction;

/**
 * static_values 中的单个初值. 保留原始位模式, 不把浮点负零当成默认值.
 *
 * @param valueType 对应的字段描述符, 仅空引用没有固定类型
 * @param bits 基本类型扩展后的位模式
 * @param text 字符串原文或类常量的目标描述符, 其他值为 null
 */
record DexEncodedValue(String valueType, long bits, String text) {
    // 字符串常量的字段描述符.
    private static final String STRING = "Ljava/lang/String;";
    // 类常量的字段描述符.
    private static final String CLASS = "Ljava/lang/Class;";

    // 只消费一项, 不读取外层数组长度或后续初值.
    static DexEncodedValue read(ByteBuffer cursor, IntFunction<String> strings, IntFunction<String> types) {
        require(cursor != null && cursor.hasRemaining());
        int header = Byte.toUnsignedInt(cursor.get());
        int arg = header >>> 5;
        int width = arg + 1;
        return switch (header & 0x1f) {
            case 0x00 -> new DexEncodedValue("B", signed(cursor, width, 1), null);
            case 0x02 -> new DexEncodedValue("S", signed(cursor, width, 2), null);
            case 0x03 -> new DexEncodedValue("C", payload(cursor, width, 2), null);
            case 0x04 -> new DexEncodedValue("I", signed(cursor, width, 4), null);
            case 0x06 -> new DexEncodedValue("J", signed(cursor, width, 8), null);
            // 浮点编码省略的是低位零字节, 与整数的扩展方向相反.
            case 0x10 -> new DexEncodedValue("F", payload(cursor, width, 4) << ((4 - width) * Byte.SIZE), null);
            case 0x11 -> new DexEncodedValue("D", payload(cursor, width, 8) << ((8 - width) * Byte.SIZE), null);
            case 0x17 -> new DexEncodedValue(STRING, 0, lookup(strings, payload(cursor, width, 4)));
            case 0x18 -> {
                long index = payload(cursor, width, 4);
                require(index < 65_535);
                String target = lookup(types, index);
                require(DexTypes.validType(target));
                yield new DexEncodedValue(CLASS, 0, target);
            }
            // 空引用和布尔值没有载荷, 参数位本身就是值.
            case 0x1e -> {
                require(arg == 0);
                yield new DexEncodedValue(null, 0, null);
            }
            case 0x1f -> {
                require(arg <= 1);
                yield new DexEncodedValue("Z", arg, null);
            }
            default -> throw new IllegalArgumentException();
        };
    }

    // 只有匹配声明的全零基本值或空引用可以省略.
    boolean isDefault(String descriptor) {
        return text == null && bits == 0 && matches(descriptor);
    }

    // 不做隐式拓宽或引用上转型, 仅输出已证明匹配的初值.
    String literal(String descriptor) {
        require(matches(descriptor));
        // 字段声明仍只接受有限浮点值, 不把方法体中的特殊浮点表达式带入编码初值.
        require(!descriptor.equals("F") || Float.isFinite(Float.intBitsToFloat((int) bits)));
        require(!descriptor.equals("D") || Double.isFinite(Double.longBitsToDouble(bits)));
        return switch (valueType) {
            case STRING -> quote(text);
            case CLASS -> DexTypedMethod.type(text) + ".class";
            case null, default -> DexTypedMethod.literal(descriptor, bits);
        };
    }

    // 空引用没有固定描述符, 但仍须排除基本类型和非法数组.
    private boolean matches(String descriptor) {
        return valueType != null ? valueType.equals(descriptor) : DexTypes.validType(descriptor)
                && (descriptor.startsWith("L") || descriptor.startsWith("["));
    }

    // 从实际载荷最高位扩展符号, 满八字节时移位距离为零.
    private static long signed(ByteBuffer cursor, int width, int maxWidth) {
        int shift = (Long.BYTES - width) * Byte.SIZE;
        return payload(cursor, width, maxWidth) << shift >> shift;
    }

    // 载荷固定为小端, 与外部缓冲区的字节序无关.
    private static long payload(ByteBuffer cursor, int width, int maxWidth) {
        require(width <= maxWidth && width <= cursor.remaining());
        long bits = 0;
        for (int i = 0; i < width; i++) {
            bits |= Byte.toUnsignedLong(cursor.get()) << (i * Byte.SIZE);
        }
        return bits;
    }

    // 在收窄索引前检查范围, 将池查询越界统一为格式错误.
    private static String lookup(IntFunction<String> pool, long index) {
        require(pool != null && index <= Integer.MAX_VALUE);
        try {
            String result = pool.apply((int) index);
            require(result != null);
            return result;
        } catch (IndexOutOfBoundsException | BufferUnderflowException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    // 输入已由读取器解码. 保留可见中文, 将控制字符和代理码元转义为可回读的 Java 源码.
    private static String quote(String value) {
        var result = new StringBuilder().append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\b' -> result.append("\\b");
                case '\t' -> result.append("\\t");
                case '\n' -> result.append("\\n");
                case '\f' -> result.append("\\f");
                case '\r' -> result.append("\\r");
                default -> {
                    if (Character.isISOControl(c) || Character.isSurrogate(c)
                            || Character.getType(c) == Character.FORMAT || c == '\u2028' || c == '\u2029') {
                        result.append("\\u").append(HexFormat.of().toHexDigits(c));
                    } else {
                        result.append(c);
                    }
                }
            }
        }
        return result.append('"').toString();
    }
}
