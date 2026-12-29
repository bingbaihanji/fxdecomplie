package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.constant.MethodTypeDesc;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** 校验单个 DEX 的布局, 按索引读取字符串, 类型和方法原型. */
final class DexTables {
    // 限制同名检查和每个引用的字符串复制量, 不信任文件中的长度和参数个数.
    static final int MAX_FIELD_DECLARATIONS = 4_096;
    static final int MAX_MEMBER_NAME = 256;
    // DEX 035 到 040 使用固定长度的文件头.
    static final int HEADER_SIZE = 0x70;
    // 限制单个类型和完整描述符的长度, 以及方法参数占用的字数.
    private static final int MAX_TYPE_LENGTH = 512;
    private static final int MAX_DESCRIPTOR_LENGTH = 4_096;
    static final int MAX_ARGUMENT_WORDS = 255;

    // 与代码读取器共享受数据区末尾限制的小端缓冲区.
    private final ByteBuffer dex;
    // 可变长度数据区的起点, 终点由缓冲区的 limit 限定.
    private final int dataStart;
    // 原型表只在这里解码, 其余表还供声明和代码引用按索引访问.
    private final Table protos;
    final Table strings, types, fields, methods, classes;

    // 接收从文件开头包装的完整小端缓冲区, 校验文件头并收紧共享读取范围.
    DexTables(ByteBuffer dex) {
        this.dex = dex;
        byte[] bytes = dex.array();
        require(dex.getInt(0) == 0x0a786564 && bytes[4] == '0' && bytes[7] == 0);
        require(bytes[5] == '3' && (bytes[6] == '5' || bytes[6] >= '7' && bytes[6] <= '9')
                || bytes[5] == '4' && bytes[6] == '0');
        require(dex.getInt(32) == bytes.length && dex.getInt(36) == HEADER_SIZE && dex.getInt(40) == 0x12345678);
        int dataSize = dex.getInt(104);
        dataStart = dex.getInt(108);
        require(dataStart >= HEADER_SIZE && dataStart % 4 == 0 && dataSize > 0 && dataSize <= bytes.length - dataStart);
        dex.limit(dataStart + dataSize);

        strings = table(56, 4, HEADER_SIZE);
        types = table(64, 4, strings.end());
        protos = table(72, 12, types.end());
        fields = table(80, 8, protos.end());
        methods = table(88, 8, fields.end());
        classes = table(96, 32, methods.end());
        require(types.size <= 65_535 && protos.size <= 65_535 && classes.size <= types.size);
    }

    // 在乘法前按剩余空间限制表项数量, 空表不改变后续表的最小起点.
    private Table table(int header, int width, int start) {
        int size = dex.getInt(header);
        int offset = dex.getInt(header + 4);
        if (size == 0) {
            require(offset == 0);
            return new Table(start, 0, width);
        }
        require(size > 0 && offset >= start && offset % 4 == 0 && size <= (dataStart - offset) / width);
        return new Table(offset, size, width);
    }

    /** 保存已经检查过整体范围的定长索引表. */
    record Table(int offset, int size, int width) {
        // 将合法索引转换为文件偏移.
        int at(int index) {
            require(index >= 0 && index < size);
            return offset + index * width;
        }

        // 每组首项使用绝对索引, 后续差值必须为正且累加不能溢出.
        int nextIndex(ByteBuffer cursor, int previous, boolean first) {
            int delta = uleb(cursor);
            int base = first ? 0 : previous;
            require((first || delta > 0) && delta < size - base);
            return base + delta;
        }

        // 返回表尾之后的首个字节位置.
        private int end() {
            return offset + size * width;
        }
    }

    // 限定可变长度项完全落在数据区内.
    void checkData(int offset, int length) {
        require(offset >= dataStart && length <= dex.limit() - offset);
    }

    // 仅读取可用非负 int 表示的 ULEB128, 拒绝截断, 超长和高位溢出.
    static int uleb(ByteBuffer cursor) {
        int value = 0;
        for (int shift = 0; shift <= 28; shift += 7) {
            int b = Byte.toUnsignedInt(cursor.get());
            require(shift != 28 || b <= 7);
            value |= (b & 0x7f) << shift;
            if (b < 0x80) {
                return value;
            }
        }
        throw new IllegalArgumentException();
    }

    // 定位字符串内容并校验 UTF-16 长度所需的最小空间, 包含末尾终止符.
    private int positionString(ByteBuffer cursor, int index) {
        int offset = dex.getInt(strings.at(index));
        checkData(offset, 1);
        cursor.position(offset);
        int length = uleb(cursor);
        require(length < cursor.remaining());
        return length;
    }

    // ASCII 字符在 MUTF-8 中占一个字节, 同时比对 UTF-16 长度和终止符.
    boolean stringMatches(int index, String expected) {
        int length = positionString(dex, index);
        if (length != expected.length()) {
            return false;
        }
        for (int i = 0; i < length; i++) {
            if (dex.get() != expected.charAt(i)) {
                return false;
            }
        }
        return dex.get() == 0;
    }

    // 排除控制字符和需要多字节编码的签名.
    static boolean ascii(String value) {
        return value.chars().allMatch(c -> c >= 0x20 && c < 0x7f);
    }

    // DEX MUTF-8 按 UTF-16 单元计数, 仅 U+0000 允许使用双字节超长编码.
    String stringLiteral(int index) {
        var cursor = dex.duplicate();
        int size = positionString(cursor, index);
        require(size <= 4096);
        var text = new StringBuilder(size);
        for (int i = 0; i < size; i++) {
            int first = Byte.toUnsignedInt(cursor.get());
            require(first != 0 && first < 0xf0);
            int value = first;
            if (first >= 0x80) {
                require(first >= 0xc0);
                int second = continuation(cursor);
                if (first < 0xe0) {
                    value = (first & 31) << 6 | second;
                    require(value == 0 || value >= 0x80);
                } else {
                    value = (first & 15) << 12 | second << 6 | continuation(cursor);
                    require(value >= 0x800);
                }
            }
            text.append((char) value);
        }
        require(cursor.get() == 0);
        return text.toString();
    }

    // 续字节不能代替字符串终止符或下一字符的前导字节.
    private static int continuation(ByteBuffer cursor) {
        int value = Byte.toUnsignedInt(cursor.get());
        require((value & 0xc0) == 0x80);
        return value & 63;
    }

    // 只复制长度受限且完整终止的 ASCII 字符串. 无效成员元数据不影响独立的整数方法.
    String memberText(int index, int limit) {
        return memberText(dex, index, limit);
    }

    // 在指定游标上读取字符串, 让可选调试信息复用相同的长度和编码检查.
    String memberText(ByteBuffer cursor, int index, int limit) {
        try {
            int length = positionString(cursor, index);
            if (length == 0 || length > limit || cursor.get(cursor.position() + length) != 0) {
                return "";
            }
            String text = new String(cursor.array(), cursor.position(), length, StandardCharsets.US_ASCII);
            return ascii(text) ? text : "";
        } catch (IllegalArgumentException | BufferUnderflowException invalid) {
            return "";
        }
    }

    // 限制单个类型字符串的读取长度.
    String typeText(int index) {
        return memberText(dex.getInt(types.at(index)), MAX_TYPE_LENGTH);
    }

    // 经 type_ids 间接查找描述符字符串.
    boolean typeMatches(int index, String descriptor) {
        return stringMatches(dex.getInt(types.at(index)), descriptor);
    }

    // 异常类型和 new-instance 均要求非数组类引用.
    String classOwner(int id) {
        String type = typeText(id);
        require(type.startsWith("L") && DexTypes.validType(type));
        return type.substring(1, type.length() - 1);
    }

    // 空偏移表示无参数, 非空列表必须对齐且所有 type_idx 都在数据区内.
    int parameterCount(int list) {
        if (list == 0) {
            return 0;
        }
        checkData(list, 4);
        int count = dex.getInt(list);
        require(list % 4 == 0 && count >= 0 && count <= (dex.limit() - list - 4) / 2);
        return count;
    }

    // 匹配完整返回类型和参数列表, 不使用无法区分引用类型的 shorty.
    boolean protoMatches(int index, MethodTypeDesc proto) {
        int entry = protos.at(index);
        if (!typeMatches(dex.getInt(entry + 4), proto.returnType().descriptorString())) {
            return false;
        }
        int list = dex.getInt(entry + 8);
        int count = parameterCount(list);
        if (count != proto.parameterCount()) {
            return false;
        }
        var shorty = new StringBuilder(count + 1).append(shortType(proto.returnType().descriptorString()));
        for (int i = 0; i < count; i++) {
            int type = dex.getChar(list + 4 + 2 * i);
            String parameter = proto.parameterType(i).descriptorString();
            if (!typeMatches(type, parameter)) {
                return false;
            }
            shorty.append(shortType(parameter));
        }
        return stringMatches(dex.getInt(entry), shorty.toString());
    }

    // 按 proto_id 还原受限签名, 参数表和 shorty 必须与实际类型逐项一致.
    String referenceDescriptor(int index) {
        return referenceDescriptor(index, false);
    }

    // 合成构造器末尾的 D8 标记仅保留在原始元数据中, 不作为可发射的源码类型.
    String referenceDescriptor(int index, boolean syntheticInit) {
        int entry = protos.at(index);
        String result = typeText(dex.getInt(entry + 4));
        require(result.equals("V") || DexTypes.validType(result));
        int list = dex.getInt(entry + 8);
        int count = parameterCount(list);
        require(count <= MAX_ARGUMENT_WORDS);
        String shorty = memberText(dex.getInt(entry), count + 1);
        require(shorty.length() == count + 1 && shorty.charAt(0) == shortType(result));
        var descriptor = new StringBuilder("(");
        int words = 0;
        for (int i = 0; i < count; i++) {
            String parameter = typeText(dex.getChar(list + 4 + 2 * i));
            boolean marker = syntheticInit && i == count - 1 && result.equals("V") && parameter.startsWith("L")
                    && parameter.endsWith("-IA;")
                    && DexTypes.validOwner(parameter.substring(1, parameter.length() - 4));
            require((marker || DexTypes.validType(parameter)) && shorty.charAt(i + 1) == shortType(parameter));
            words += parameter.equals("J") || parameter.equals("D") ? 2 : 1;
            require(words <= MAX_ARGUMENT_WORDS && descriptor.length() + parameter.length() + 1
                    + result.length() <= MAX_DESCRIPTOR_LENGTH);
            descriptor.append(parameter);
        }
        return descriptor.append(')').append(result).toString();
    }

    // shorty 对对象和任意维数组统一使用 L.
    private static char shortType(String descriptor) {
        return descriptor.charAt(0) == '[' ? 'L' : descriptor.charAt(0);
    }
}
