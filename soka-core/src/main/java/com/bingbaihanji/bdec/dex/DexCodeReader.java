package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** 从单个标准小端 DEX 中定位方法, 读取代码单元, 本类字段和调用引用. */
final class DexCodeReader {
    // DEX 035 到 040 使用固定长度的文件头.
    private static final int HEADER_SIZE = 0x70;
    // 限制单次读取的代码单元数, 不按文件声明直接分配内存.
    private static final int MAX_UNITS = 16_384;
    // 限制同名检查和每个引用的字符串复制量, 不信任文件中的长度和参数个数.
    private static final int MAX_FIELD_DECLARATIONS = 4_096;
    private static final int MAX_MEMBER_NAME = 256;
    private static final int MAX_TYPE_LENGTH = 512;
    private static final int MAX_DESCRIPTOR_LENGTH = 4_096;
    private static final int MAX_ARGUMENT_WORDS = 255;
    // 字段不允许枚举常量标记或方法专用标记.
    private static final int VISIBILITY = AccessFlags.ACC_PUBLIC | AccessFlags.ACC_PRIVATE
            | AccessFlags.ACC_PROTECTED;
    private static final int FIELD_FLAGS = VISIBILITY | AccessFlags.ACC_STATIC | AccessFlags.ACC_FINAL
            | AccessFlags.ACC_VOLATILE | AccessFlags.ACC_TRANSIENT | AccessFlags.ACC_SYNTHETIC;
    // DEX 特有的构造器和同步声明标记.
    private static final int ACC_CONSTRUCTOR = 0x10000;
    private static final int ACC_DECLARED_SYNCHRONIZED = 0x20000;
    private static final int DIRECT_FLAGS = AccessFlags.ACC_STATIC | AccessFlags.ACC_PRIVATE | ACC_CONSTRUCTOR;
    private static final int NO_CODE = AccessFlags.ACC_NATIVE | AccessFlags.ACC_ABSTRACT;
    // 普通方法不包含构造器标记.
    private static final int METHOD_FLAGS = VISIBILITY | AccessFlags.ACC_STATIC | AccessFlags.ACC_FINAL
            | AccessFlags.ACC_SYNCHRONIZED | AccessFlags.ACC_BRIDGE | AccessFlags.ACC_VARARGS | NO_CODE
            | AccessFlags.ACC_STRICT | AccessFlags.ACC_SYNTHETIC | ACC_DECLARED_SYNCHRONIZED;

    // 绝对偏移读取索引表, 相对读取字符串时不影响类数据游标.
    private final ByteBuffer dex;
    // 可变长度数据区的起点, 终点由缓冲区的 limit 限定.
    private final int dataStart;
    // 按文件头顺序排列的定长索引表.
    private final Table strings, types, protos, fields, methods, classes;

    /** 按内部类名和方法名加完整描述符查找, 未命中, 格式错误或暂不支持时返回空. */
    static Optional<DexCode> read(byte[] dex, String owner, String key) {
        if (dex == null || dex.length < HEADER_SIZE || owner == null || key == null
                || owner.isEmpty() || owner.length() > 65533 || key.length() > 65535
                || !ascii(owner) || !ascii(key)) {
            return Optional.empty();
        }
        int split = key.indexOf('(');
        if (split <= 0 || !DexTypes.validOwner(owner) || !DexTypes.validName(key.substring(0, split))) {
            return Optional.empty();
        }
        try {
            // 先验证调用方的描述符, 再逐项比对文件中的类型, 不拼接不可信的长签名.
            String type = ClassDesc.ofInternalName(owner).descriptorString();
            MethodTypeDesc proto = MethodTypeDesc.ofDescriptor(key.substring(split));
            return new DexCodeReader(dex).find(type, key.substring(0, split), proto);
        } catch (IllegalArgumentException | IndexOutOfBoundsException | BufferUnderflowException invalid) {
            return Optional.empty();
        }
    }

    // 验证魔数, 版本, 小端标记和各区段的范围.
    private DexCodeReader(byte[] bytes) {
        dex = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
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

    // 先按类定义定位 class_data_item, 不把其他类的方法引用当成实现.
    private Optional<DexCode> find(String owner, String name, MethodTypeDesc proto) {
        int match = -1;
        for (int i = 0; i < classes.size; i++) {
            int entry = classes.at(i);
            int ownerId = dex.getInt(entry);
            if (!typeMatches(ownerId, owner)) {
                continue;
            }
            require(match == -1);
            match = entry;
        }
        if (match == -1) {
            return Optional.empty();
        }
        return findMethod(match, name, proto);
    }

    // 只从唯一匹配类的声明方法中选择实现, 不接受静态标记与方法分组冲突的定义.
    private Optional<DexCode> findMethod(int classEntry, String name, MethodTypeDesc proto) {
        int ownerId = dex.getInt(classEntry);
        int offset = dex.getInt(classEntry + 24);
        if (offset == 0) {
            return Optional.empty();
        }
        checkData(offset, 4);
        ByteBuffer cursor = dex.duplicate().position(offset);
        int statics = uleb(cursor);
        int instances = uleb(cursor);
        int direct = uleb(cursor);
        int virtual = uleb(cursor);
        require(statics <= fields.size - instances && direct <= methods.size - virtual);
        require(2L * (statics + instances) + 3L * (direct + virtual) <= cursor.remaining());
        boolean isInterface = (dex.getInt(classEntry + 4) & AccessFlags.ACC_INTERFACE) != 0;
        var declared = readFields(cursor, statics, instances, ownerId, isInterface);

        // 两组方法各自从索引 0 开始累加差值, 不能沿用上一组的末尾索引.
        int index = 0;
        int selectedCode = 0;
        int selectedFlags = 0;
        // 复用定位入口必经的 class_data 遍历, 只记录 16 位调用索引能引用的本类声明.
        var declarations = new HashMap<Integer, Integer>();
        for (int j = 0; j < direct + virtual; j++) {
            index = nextIndex(cursor, index, j == 0 || j == direct, methods.size);
            int flags = uleb(cursor);
            int code = uleb(cursor);
            int method = methods.at(index);
            require(dex.getChar(method) == ownerId && (code == 0) == ((flags & NO_CODE) != 0));
            require((j < direct) == ((flags & DIRECT_FLAGS) != 0));
            if (index <= 0xffff) {
                require(declarations.put(index, flags) == null);
            }
            if (code != 0) {
                checkData(code, 16);
                require(code % 4 == 0);
            }
            if (stringMatches(dex.getInt(method + 4), name) && protoMatches(dex.getChar(method + 2), proto)) {
                require(selectedCode == 0 && code != 0 && validMethodFlags(flags));
                selectedCode = code;
                selectedFlags = flags;
            }
        }
        // 被调方法可能排在入口之后, 必须等本类声明完整后再解析调用.
        if (selectedCode == 0) {
            return Optional.empty();
        }
        return Optional.of(readCode(selectedCode, selectedFlags, proto, declared, classEntry, declarations));
    }

    // 两组字段分别累加编号. 无法完整检查同名冲突时只校验结构, 不返回部分字段表.
    private Map<Integer, DexCode.Field> readFields(ByteBuffer cursor, int statics, int instances,
                                                  int ownerId, boolean isInterface) {
        int count = statics + instances;
        boolean collect = !isInterface && count <= MAX_FIELD_DECLARATIONS;
        var firstIds = new HashMap<String, Integer>();
        var declared = new HashMap<Integer, DexCode.Field>();
        int index = 0;
        for (int i = 0; i < count; i++) {
            index = nextIndex(cursor, index, i == 0 || i == statics, fields.size);
            int entry = fields.at(index);
            require(dex.getChar(entry) == ownerId);
            int flags = uleb(cursor);
            if (!collect) {
                continue;
            }

            // 按名称而非 string_id 判重. 两组字段共用名称空间, 不支持的声明也参与判重.
            String name = memberText(dex.getInt(entry + 4), MAX_MEMBER_NAME);
            if (!DexTypes.validName(name)) {
                continue;
            }
            Integer first = firstIds.putIfAbsent(name, index);
            if (first != null) {
                declared.remove(first);
                continue;
            }
            int type = dex.getChar(entry + 2);
            boolean isStatic = i < statics;
            if (index > 0xffff || type >= types.size || !validFieldFlags(flags, isStatic)) {
                continue;
            }
            String descriptor = typeText(type);
            boolean array = descriptor.startsWith("[") && !descriptor.startsWith("[[");
            boolean scalar = !isStatic && (descriptor.equals("I") || descriptor.startsWith("L"));
            if ((array || scalar) && DexTypes.validType(descriptor)) {
                boolean isFinal = (flags & AccessFlags.ACC_FINAL) != 0;
                declared.put(index, new DexCode.Field(name, descriptor, isFinal, isStatic));
            }
        }
        return declared;
    }

    // static 必须与声明分组一致, 访问级别互斥, final 与 volatile 也不能同时声明.
    private static boolean validFieldFlags(int flags, boolean isStatic) {
        return ((flags & AccessFlags.ACC_STATIC) != 0) == isStatic
                && (flags & ~FIELD_FLAGS) == 0 && Integer.bitCount(flags & VISIBILITY) <= 1
                && ((flags & AccessFlags.ACC_FINAL) == 0 || (flags & AccessFlags.ACC_VOLATILE) == 0);
    }

    // 只复制长度受限且完整终止的 ASCII 字符串. 无效成员元数据不影响独立的整数方法.
    private String memberText(int index, int limit) {
        try {
            int length = positionString(index);
            if (length == 0 || length > limit || dex.get(dex.position() + length) != 0) {
                return "";
            }
            String text = new String(dex.array(), dex.position(), length, StandardCharsets.US_ASCII);
            return ascii(text) ? text : "";
        } catch (IllegalArgumentException | BufferUnderflowException invalid) {
            return "";
        }
    }

    // 限制单个类型字符串的读取长度.
    private String typeText(int index) {
        return memberText(dex.getInt(types.at(index)), MAX_TYPE_LENGTH);
    }

    // 每组首项使用绝对索引, 后续差值必须为正且累加不能溢出.
    private static int nextIndex(ByteBuffer cursor, int previous, boolean first, int size) {
        int delta = uleb(cursor);
        int base = first ? 0 : previous;
        require((first || delta > 0) && delta < size - base);
        return base + delta;
    }

    // 匹配完整返回类型和参数列表, 不使用无法区分引用类型的 shorty.
    private boolean protoMatches(int index, MethodTypeDesc proto) {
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

    // 校验入参字数和代码范围, 保留每个代码单元的全部位.
    private DexCode readCode(int code, int flags, MethodTypeDesc proto, Map<Integer, DexCode.Field> declared,
                             int classEntry, Map<Integer, Integer> declarations) {
        int registers = dex.getChar(code);
        int inputs = dex.getChar(code + 2);
        int outputs = dex.getChar(code + 4);
        int tries = dex.getChar(code + 6);
        int debug = dex.getInt(code + 8);
        int count = dex.getInt(code + 12);
        require(inputs <= registers && count > 0 && count <= MAX_UNITS);
        checkData(code + 16, 2 * count);
        if (debug != 0) {
            checkData(debug, 1);
        }
        int expected = (flags & AccessFlags.ACC_STATIC) == 0 ? 1 : 0;
        for (ClassDesc parameter : proto.parameterList()) {
            // 仅 long 和 double 本身占两个字, 数组始终是单字引用.
            expected += switch (parameter.descriptorString()) {
                case "J", "D" -> 2;
                default -> 1;
            };
        }
        require(inputs == expected);
        short[] units = new short[count];
        dex.position(code + 16).asShortBuffer().get(units);
        var allocations = new HashMap<Integer, String>();
        var references = readReferences(units, classEntry, declarations, allocations);
        var handlers = DexTryTable.read(dex, code + 16 + 2 * count, count, tries, this::classOwner);
        return new DexCode(flags, registers, inputs, units, declared, references, outputs, handlers, allocations);
    }

    // 异常类型和 new-instance 均要求非数组类引用.
    private String classOwner(int id) {
        String type = typeText(id);
        require(type.startsWith("L") && DexTypes.validType(type));
        return type.substring(1, type.length() - 1);
    }

    // 只收集当前代码中完整的调用和分配指令, 同一 method_id 只解析一次.
    private Map<Integer, DexCode.Method> readReferences(short[] units, int classEntry,
                                                        Map<Integer, Integer> declarations,
                                                        Map<Integer, String> allocations) {
        var calls = new HashMap<Integer, Integer>();
        for (int pc = 0; pc < units.length;) {
            int op = units[pc] & 0xff;
            int invokeWidth = DexInvokeDecoder.width(op);
            int width = invokeWidth != 0 ? invokeWidth : nonInvokeWidth(units[pc]);
            if (width == 0 || width > units.length - pc) {
                break;
            }
            if (op == 0x22) {
                allocations.computeIfAbsent(Short.toUnsignedInt(units[pc + 1]), this::classOwner);
            } else if (invokeWidth != 0) {
                // 3rc 与 35c 分派顺序相同. 同一目标的分派互相冲突时不提供引用.
                int kind = op >= 0x74 ? op - 6 : op;
                calls.merge(Short.toUnsignedInt(units[pc + 1]), kind, (a, b) -> a.equals(b) ? a : -1);
            }
            pc += width;
        }
        var references = new HashMap<Integer, DexCode.Method>();
        for (var call : calls.entrySet()) {
            int id = call.getKey();
            int kind = call.getValue();
            if (kind < 0 || id >= methods.size) {
                continue;
            }
            try {
                int entry = methods.at(id);
                int ownerId = dex.getChar(entry);
                String type = typeText(ownerId);
                String name = memberText(dex.getInt(entry + 4), MAX_MEMBER_NAME);
                boolean constructor = name.equals("<init>") && kind == 0x70;
                require(type.startsWith("L") && DexTypes.validType(type) && (constructor || DexTypes.validName(name)));
                int flags = -1;
                int current = dex.getInt(classEntry);
                if (ownerId == current) {
                    flags = declarations.getOrDefault(id, -1);
                    boolean isInterface = (dex.getInt(classEntry + 4) & AccessFlags.ACC_INTERFACE) != 0;
                    if (constructor) {
                        require(!isInterface && DexConstructorPairs.validFlags(flags));
                    } else {
                        require(validMethodFlags(flags) && kind == dispatch(flags, isInterface));
                    }
                } else {
                    // 重复的 type_id 不能把未声明的本类方法伪装成外部引用.
                    require(!typeMatches(current, type));
                }
                String descriptor = referenceDescriptor(dex.getChar(entry + 2));
                require(!constructor || descriptor.endsWith(")V"));
                references.put(id, new DexCode.Method(type.substring(1, type.length() - 1), name, descriptor, flags));
            } catch (IllegalArgumentException | BufferUnderflowException invalid) {
                // 不返回残缺引用, 由调用解码器拒绝缺少元数据的指令.
                continue;
            }
        }
        return references;
    }

    // 仅跨过已知宽度的非调用指令. 只有全零才是 nop, 遇到载荷或未知指令停止扫描.
    private static int nonInvokeWidth(short word) {
        int op = word & 0xff;
        if (DexCondition.supports(op)) {
            return 2;
        }
        return switch (op) {
            case 0 -> word == 0 ? 1 : 0;
            case 7, 8, 9 -> op - 6; // move-object*
            case 0x0d, 0x1d, 0x1e, 0x27 -> 1; // move-exception, monitor-*, throw
            case 0x22 -> 2; // new-instance
            case 0x0a, 0x0b, 0x0c, 0x0e, 0x0f, 0x10, 0x11 -> 1; // move-result*, return*
            case 0x28, 0x29, 0x2a -> op - 0x28 + 1; // goto*
            case 0x2b, 0x2c -> 3; // switch
            default -> Math.max(DexMemberDecoder.width(op),
                    Math.max(DexIntDecoder.width(op), DexWideDecoder.width(op)));
        };
    }

    // 普通声明不能混用访问级别, 抽象方法不能带实现或直接分派标记.
    private static boolean validMethodFlags(int flags) {
        int incompatible = DIRECT_FLAGS | AccessFlags.ACC_NATIVE | AccessFlags.ACC_FINAL | AccessFlags.ACC_STRICT
                | AccessFlags.ACC_SYNCHRONIZED | ACC_DECLARED_SYNCHRONIZED;
        return (flags & ~METHOD_FLAGS) == 0 && Integer.bitCount(flags & VISIBILITY) <= 1
                && ((flags & AccessFlags.ACC_ABSTRACT) == 0 || (flags & incompatible) == 0);
    }

    // 本类普通方法的调用方式由声明唯一确定, private static 仍然使用 invoke-static.
    private static int dispatch(int flags, boolean isInterface) {
        if ((flags & AccessFlags.ACC_STATIC) != 0) {
            return 0x71;
        }
        if ((flags & AccessFlags.ACC_PRIVATE) != 0) {
            return 0x70;
        }
        return isInterface ? 0x72 : 0x6e;
    }

    // 按 proto_id 还原受限签名, 参数表和 shorty 必须与实际类型逐项一致.
    private String referenceDescriptor(int index) {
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
            require(DexTypes.validType(parameter) && shorty.charAt(i + 1) == shortType(parameter));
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

    // 空偏移表示无参数, 非空列表必须对齐且所有 type_idx 都在数据区内.
    private int parameterCount(int list) {
        if (list == 0) {
            return 0;
        }
        checkData(list, 4);
        int count = dex.getInt(list);
        require(list % 4 == 0 && count >= 0 && count <= (dex.limit() - list - 4) / 2);
        return count;
    }

    // 经 type_ids 间接查找描述符字符串.
    private boolean typeMatches(int index, String descriptor) {
        return stringMatches(dex.getInt(types.at(index)), descriptor);
    }

    // 定位字符串内容并校验 UTF-16 长度所需的最小空间, 包含末尾终止符.
    private int positionString(int index) {
        int offset = dex.getInt(strings.at(index));
        checkData(offset, 1);
        dex.position(offset);
        int length = uleb(dex);
        require(length < dex.remaining());
        return length;
    }

    // ASCII 字符在 MUTF-8 中占一个字节, 同时比对 UTF-16 长度和终止符.
    private boolean stringMatches(int index, String expected) {
        int length = positionString(index);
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
    private static boolean ascii(String value) {
        return value.chars().allMatch(c -> c >= 0x20 && c < 0x7f);
    }

    // 仅读取可用非负 int 表示的 ULEB128, 拒绝截断, 超长和高位溢出.
    private static int uleb(ByteBuffer cursor) {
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
    private record Table(int offset, int size, int width) {
        // 将合法索引转换为文件偏移.
        int at(int index) {
            require(index >= 0 && index < size);
            return offset + index * width;
        }

        // 返回表尾之后的首个字节位置.
        int end() {
            return offset + size * width;
        }
    }

    // 限定可变长度项完全落在数据区内.
    private void checkData(int offset, int length) {
        require(offset >= dataStart && length <= dex.limit() - offset);
    }

    // 将损坏的结构统一交给入口处理.
    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException();
        }
    }
}
