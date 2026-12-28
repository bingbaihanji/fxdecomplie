package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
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
    // 不把编译器生成的捕获槽等合成字段当作 Java 声明, 仍让它们参与同名冲突检查.
    private static final int VISIBILITY = AccessFlags.ACC_PUBLIC | AccessFlags.ACC_PRIVATE
            | AccessFlags.ACC_PROTECTED;
    private static final int FIELD_FLAGS = VISIBILITY | AccessFlags.ACC_STATIC | AccessFlags.ACC_FINAL
            | AccessFlags.ACC_VOLATILE | AccessFlags.ACC_TRANSIENT;
    // DEX 特有的构造器和同步声明标记.
    static final int ACC_CONSTRUCTOR = 0x10000;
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
        if (split <= 0 || !DexTypes.validOwner(owner) || !DexTypes.validName(key.substring(0, split))
                && !DexNestAccessor.matches(key.substring(0, split)) && !key.startsWith("<init>(") && !key.equals("<clinit>()V")) {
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
        int match = classEntry(owner);
        return match < 0 ? Optional.empty() : findMethod(match, name, proto);
    }

    private int classEntry(String owner) {
        int match = -1;
        for (int i = 0; i < classes.size; i++) {
            if ((i & 255) == 0) {
                require(!Thread.currentThread().isInterrupted());
            }
            int entry = classes.at(i);
            int ownerId = dex.getInt(entry);
            if (!typeMatches(ownerId, owner)) {
                continue;
            }
            require(match == -1);
            match = entry;
        }
        return match;
    }

    // 多 DEX 必须先确定唯一定义, 不允许第一个成功的预览掩盖后面的重复定义.
    record Definition(DexCodeReader reader, int entry) {
        // 复用已验证的类位置, 只在此 DEX 中读取方法体.
        Optional<DexCode> read(String owner, String key) {
            return read(owner, key, new DexDiagnostic.Progress());
        }

        Optional<DexCode> read(String owner, String key, DexDiagnostic.Progress progress) {
            int split = key.indexOf('(');
            if (split <= 0 || !ascii(owner) || !ascii(key) || !DexTypes.validName(key.substring(0, split))
                    && !DexNestAccessor.matches(key.substring(0, split)) && !key.startsWith("<init>(") && !key.equals("<clinit>()V")) {
                progress.stage = DexDiagnostic.Reason.METHOD_NAME;
                return Optional.empty();
            }
            return reader.findMethod(entry, key.substring(0, split), MethodTypeDesc.ofDescriptor(key.substring(split)), progress);
        }

        // 单个定义只能独立给出一级公开静态成员名, 更深层的名称必须由工作区逐级证明.
        Optional<String> memberClassName(String owner) {
            int required = AccessFlags.ACC_PUBLIC | AccessFlags.ACC_STATIC;
            return memberClass(owner).filter(m -> (m.accessFlags() & required) == required
                    && !m.enclosing().contains("$")).map(m -> m.enclosing().replace('/', '.') + "." + m.simpleName());
        }

        // 保留注解中的真实外围类和成员标志, 不能用 class_def 的可见性替代.
        Optional<DexMemberClass> memberClass(String owner) {
            return enclosure(owner).map(Enclosure::member);
        }

        // 仅返回直接外围类的内部名. 匿名类的外围方法是否静态由工作区核对声明.
        Optional<String> enclosingOwner(String owner) {
            return enclosure(owner).filter(e -> e.member() == null
                    || (e.member().accessFlags() & AccessFlags.ACC_STATIC) == 0)
                    .map(e -> e.member() == null ? e.method().owner() : e.member().enclosing());
        }

        // 原始 method_id 不携带方法修饰符, 不能据此认定存在外围实例.
        Optional<DexCode.Method> enclosingMethod(String owner) {
            return enclosure(owner).map(Enclosure::method);
        }

        // 单方法模式允许放弃不支持的字段签名. 消除访问器时不能把这种情况当作普通字段.
        boolean hasFieldSignature(int fieldId, int fieldCount) {
            return reader.fieldSignatures(reader.dex.getInt(entry + 20), fieldCount, false).containsKey(fieldId);
        }

        // 任一系统注解损坏都不能提供部分捕获证据.
        private Optional<Enclosure> enclosure(String owner) {
            try {
                return reader.enclosure(entry, owner);
            } catch (IllegalArgumentException | IndexOutOfBoundsException | BufferUnderflowException invalid) {
                return Optional.empty();
            }
        }

        // 只核验原始 class_def, 不把来源字符串或 synthetic 位单独当作 D8 空标记类的证明.
        boolean isEmptyD8Marker() {
            var dex = reader.dex;
            int flags = AccessFlags.ACC_PUBLIC | AccessFlags.ACC_FINAL | AccessFlags.ACC_SYNTHETIC;
            return dex.getInt(entry + 4) == flags
                    && reader.typeMatches(dex.getInt(entry + 8), "Ljava/lang/Object;")
                    && dex.getInt(entry + 12) == 0
                    && reader.stringMatches(dex.getInt(entry + 16), "D8$$SyntheticClass")
                    && dex.getInt(entry + 20) == 0 && dex.getInt(entry + 24) == 0 && dex.getInt(entry + 28) == 0;
        }

        DexClassLayout layout() {
            return reader.layout(entry);
        }
    }

    static Optional<Definition> locate(byte[] bytes, String owner) {
        require(bytes != null && bytes.length >= HEADER_SIZE);
        var reader = new DexCodeReader(bytes);
        int entry = reader.classEntry("L" + owner + ";");
        return entry < 0 ? Optional.empty() : Optional.of(new Definition(reader, entry));
    }

    /** 只为实际查到的类型解码声明, 不读取无关方法体或把局部索引暴露给其他 DEX. */
    record Metadata(DexHierarchy.Node node, int singleField, List<Integer> methodIds) {}

    // 父类型及接口使用内部名. class_data 的四组索引分别累加, 预算先于分配检查.
    Metadata metadata(int entry) {
        int ownerId = dex.getInt(entry);
        String owner = classOwner(ownerId);
        int flags = dex.getInt(entry + 4);
        int parentId = dex.getInt(entry + 8);
        String parent = parentId == -1 ? null : classOwner(parentId);
        int list = dex.getInt(entry + 12);
        int count = parameterCount(list);
        require(count <= 256);
        var interfaces = new LinkedHashSet<String>();
        for (int i = 0; i < count; i++) {
            require(interfaces.add(classOwner(dex.getChar(list + 4 + 2 * i))));
        }
        var members = new ArrayList<DexHierarchy.Member>();
        var calls = new ArrayList<DexCode.Method>();
        // 注解目录按本文件的 method_id 寻址, 不能用调用方 DEX 的索引或声明序号代替.
        var methodIds = new ArrayList<Integer>();
        int single = -1;
        int data = dex.getInt(entry + 24);
        if (data != 0) {
            checkData(data, 4);
            var cursor = dex.duplicate().position(data);
            int statics = uleb(cursor);
            int instances = uleb(cursor);
            int direct = uleb(cursor);
            int virtual = uleb(cursor);
            require(statics <= 4096 - instances && direct <= 4096 - virtual);
            int id = 0;
            int textBudget = 262144;
            for (int i = 0; i < statics + instances; i++) {
                id = nextIndex(cursor, id, i == 0 || i == statics, fields.size);
                int ref = fields.at(id);
                int access = uleb(cursor);
                require(dex.getChar(ref) == ownerId && validFieldFlags(access & ~AccessFlags.ACC_SYNTHETIC, i < statics));
                String name = memberText(dex.getInt(ref + 4), MAX_MEMBER_NAME);
                String descriptor = typeText(dex.getChar(ref + 2));
                require(!name.isEmpty() && DexTypes.validType(descriptor));
                textBudget -= name.length() + descriptor.length();
                require(textBudget >= 0);
                members.add(new DexHierarchy.Member(owner, name, descriptor, access));
            }
            single = statics == 0 && instances == 1 ? id : -1;
            for (int i = 0; i < direct + virtual; i++) {
                id = nextIndex(cursor, id, i == 0 || i == direct, methods.size);
                int ref = methods.at(id);
                int access = uleb(cursor);
                int code = uleb(cursor);
                require(dex.getChar(ref) == ownerId && (code == 0) == ((access & NO_CODE) != 0));
                require((i < direct) == ((access & DIRECT_FLAGS) != 0));
                String name = memberText(dex.getInt(ref + 4), MAX_MEMBER_NAME);
                boolean syntheticInit = name.equals("<init>") && DexConstructorPairs.validFlags(access)
                        && (access & AccessFlags.ACC_SYNTHETIC) != 0;
                String descriptor = referenceDescriptor(dex.getChar(ref + 2), syntheticInit);
                require(!name.isEmpty() && ((access & ACC_CONSTRUCTOR) != 0 || validMethodFlags(access)));
                textBudget -= name.length() + descriptor.length();
                require(textBudget >= 0);
                calls.add(new DexCode.Method(owner, name, descriptor, access));
                methodIds.add(id);
            }
        }
        var node = new DexHierarchy.Node(flags, parent, List.copyOf(interfaces), calls, members);
        return new Metadata(node, single, List.copyOf(methodIds));
    }

    /** 具名成员与方法内匿名类的外围证据互斥, 恰有一项非空. */
    private record Enclosure(DexMemberClass member, DexCode.Method method) {}

    // 只在当前 class_def 的类注解集合中取证, 不从字段或方法注解补全缺失项.
    private Optional<Enclosure> enclosure(int entry, String owner) {
        if (!classOwner(dex.getInt(entry)).equals(owner)) {
            return Optional.empty();
        }
        int directory = dex.getInt(entry + 20);
        if (directory == 0) {
            return Optional.empty();
        }
        checkData(directory, 16);
        require(directory % 4 == 0);
        int set = dex.getInt(directory);
        if (set == 0) {
            return Optional.empty();
        }
        checkData(set, 4);
        int size = dex.getInt(set);
        require(set % 4 == 0 && size >= 2 && size <= 256);
        checkData(set + 4, size * 4);
        int previous = -1;
        String enclosing = null;
        DexCode.Method method = null;
        String simpleName = null;
        int flags = -1;
        for (int i = 0; i < size; i++) {
            int offset = dex.getInt(set + 4 + i * 4);
            checkData(offset, 3);
            var cursor = dex.duplicate().position(offset);
            int visibility = Byte.toUnsignedInt(cursor.get());
            int type = uleb(cursor);
            require(visibility <= 2 && type > previous);
            previous = type;
            switch (classOwner(type)) {
                case "dalvik/annotation/EnclosingMethod" -> {
                    require(method == null && enclosing == null && visibility == 2 && uleb(cursor) == 1);
                    method = enclosingMethod(cursor);
                    require(!method.owner().equals(owner));
                }
                case "dalvik/annotation/EnclosingClass" -> {
                    require(enclosing == null && method == null && visibility == 2 && uleb(cursor) == 1);
                    var value = memberElement(cursor, "value", "Ljava/lang/Class;");
                    require(value.text().startsWith("L"));
                    enclosing = value.text().substring(1, value.text().length() - 1);
                }
                case "dalvik/annotation/InnerClass" -> {
                    require(flags == -1 && visibility == 2 && uleb(cursor) == 2);
                    flags = (int) memberElement(cursor, "accessFlags", "I").bits();
                    require(flags >= 0 && stringMatches(uleb(cursor), "name"));
                    var name = DexEncodedValue.read(cursor, this::stringLiteral, this::typeText);
                    require(name.valueType() == null || "Ljava/lang/String;".equals(name.valueType()));
                    simpleName = name.text();
                }
            }
        }
        int classFlags = dex.getInt(entry + 4);
        if (method != null) {
            // 匿名类必须显式携带 VALUE_NULL, 不能把缺失的 InnerClass 或具名局部类当成匿名类.
            require(simpleName == null && flags == classFlags && (flags & ~AccessFlags.ACC_FINAL) == 0);
            return Optional.of(new Enclosure(null, method));
        }
        if (simpleName == null || enclosing == null) {
            return Optional.empty();
        }
        var member = new DexMemberClass(flags, simpleName, enclosing);
        return member.matches(owner, classFlags) ? Optional.of(new Enclosure(member, null)) : Optional.empty();
    }

    // VALUE_METHOD 是 1 到 4 字节的小端无符号索引, 只接受可解析的类, 方法名和完整原型.
    private DexCode.Method enclosingMethod(ByteBuffer cursor) {
        require(stringMatches(uleb(cursor), "value"));
        int header = Byte.toUnsignedInt(cursor.get());
        int width = (header >>> 5) + 1;
        require((header & 0x1f) == 0x1a && width <= Integer.BYTES);
        int index = 0;
        for (int i = 0; i < width; i++) {
            index |= Byte.toUnsignedInt(cursor.get()) << (i * Byte.SIZE);
        }
        int entry = methods.at(index);
        String owner = classOwner(dex.getChar(entry));
        String name = memberText(dex.getInt(entry + 4), MAX_MEMBER_NAME);
        String descriptor = referenceDescriptor(dex.getChar(entry + 2));
        require(DexTypes.validName(name) || name.equals("<init>") && descriptor.endsWith(")V"));
        return new DexCode.Method(owner, name, descriptor, -1);
    }

    // encoded_annotation 的元素按名称索引排序, 不接受同宽异型值.
    private DexEncodedValue memberElement(ByteBuffer cursor, String key, String descriptor) {
        require(stringMatches(uleb(cursor), key));
        var value = DexEncodedValue.read(cursor, this::stringLiteral, this::typeText);
        require(descriptor.equals(value.valueType()));
        return value;
    }

    // 只读取类注解集合. D8 可省略目录或写入空集合, 两者都不代表声明了类型变量.
    String classSignature(int entry) {
        int directory = dex.getInt(entry + 20);
        if (directory == 0) {
            return "";
        }
        checkData(directory, 16);
        require(directory % 4 == 0);
        int set = dex.getInt(directory);
        if (set == 0) {
            return "";
        }
        checkData(set, 4);
        var declaration = readAnnotations(set, false);
        require(declaration.exceptions().isEmpty());
        return declaration.signature();
    }

    // 重载已按接收者路径核准. 用完整声明定位本 DEX 的 method_id, 不使用调用点索引或声明序号.
    String methodSignature(int entry, Metadata metadata, DexCode.Method method, int op) {
        boolean iface = (metadata.node().flags() & AccessFlags.ACC_INTERFACE) != 0;
        if (iface) {
            require((method.accessFlags() & VISIBILITY) == AccessFlags.ACC_PUBLIC);
        }
        int expected = dispatch(method.accessFlags(), iface);
        require(op == expected || op == expected + 6);
        var declaration = methodAnnotations(entry, metadata, method);
        String signature = declaration.signature();
        require(!signature.isEmpty() && declaration.exceptions().isEmpty() && signature.indexOf('^') < 0);
        return signature;
    }

    // 用实际声明所在文件的索引查找异常和签名, 不要求被调方法本身也能还原.
    Annotations methodAnnotations(int entry, Metadata metadata, DexCode.Method method) {
        int index = metadata.node().methods().indexOf(method);
        require(index >= 0);
        int selected = metadata.methodIds().get(index);
        return annotations(dex.getInt(entry + 20), selected);
    }

    // 仅在该类唯一定义所属的字节缓冲区中定位回调.
    DexCode callback(int entry, String name, String descriptor) {
        return findMethod(entry, name, MethodTypeDesc.ofDescriptor(descriptor)).orElseThrow(IllegalArgumentException::new);
    }

    // 仅接纳没有额外声明元数据的直接接口. 泛型, 注解和继承都需要更完整的覆盖关系证明.
    DexHierarchy.Node plainInterface(int entry) {
        require(dex.getInt(entry + 12) == 0 && dex.getInt(entry + 20) == 0 && dex.getInt(entry + 28) == 0);
        var node = metadata(entry).node();
        require((node.flags() & ~AccessFlags.ACC_PUBLIC) == (AccessFlags.ACC_INTERFACE | AccessFlags.ACC_ABSTRACT)
                && "java/lang/Object".equals(node.parent()) && node.fields().isEmpty());
        return node;
    }

    // 严格类模式: 依赖尚未完整表达的元数据时不构造残缺类壳. 只扫描一次声明表.
    private DexClassLayout layout(int entry) {
        int flags = dex.getInt(entry + 4);
        require((flags & ~(AccessFlags.ACC_PUBLIC | AccessFlags.ACC_FINAL)) == 0);
        require(typeMatches(dex.getInt(entry + 8), "Ljava/lang/Object;"));
        // 先保留唯一接口的实际声明名, 待组装时在完整工作区验证契约.
        int interfaces = dex.getInt(entry + 12);
        require(interfaces == 0 || parameterCount(interfaces) == 1);
        String contract = interfaces == 0 ? "" : classOwner(dex.getChar(interfaces + 4));
        int owner = dex.getInt(entry);
        int offset = dex.getInt(entry + 24);
        checkData(offset, 4);
        var cursor = dex.duplicate().position(offset);
        int statics = uleb(cursor);
        int instances = uleb(cursor);
        int direct = uleb(cursor);
        int virtual = uleb(cursor);
        require(statics <= 128 - instances && direct > 0 && direct <= 128 - virtual);
        var annotations = declaredAnnotations(dex.getInt(entry + 20), direct + virtual);
        var members = new ArrayList<DexClassLayout.Field>();
        var encoded = staticInitializers(dex.getInt(entry + 28), statics);
        var fieldTypes = fieldSignatures(dex.getInt(entry + 20), statics + instances, true);
        var declared = readFields(cursor, statics, instances, encoded, owner, false, members, fieldTypes);
        require(fieldTypes.isEmpty());
        require(declared.size() == statics + instances);
        var declarations = new HashMap<Integer, Integer>();
        var pending = new ArrayList<DexClassLayout.Method>();
        var signatures = new LinkedHashSet<String>();
        boolean constructor = false;
        int index = 0;
        int budget = 65536;
        for (int i = 0; i < direct + virtual; i++) {
            index = nextIndex(cursor, index, i == 0 || i == direct, methods.size);
            int method = methods.at(index);
            int access = uleb(cursor);
            int code = uleb(cursor);
            require(index <= 0xffff && declarations.put(index, access) == null && dex.getChar(method) == owner);
            require((i < direct) == ((access & DIRECT_FLAGS) != 0));
            checkData(code, 16);
            int size = dex.getInt(code + 12);
            require(code % 4 == 0 && size > 0 && size <= budget);
            budget -= size;
            String name = memberText(dex.getInt(method + 4), MAX_MEMBER_NAME);
            String descriptor = referenceDescriptor(dex.getChar(method + 2));
            if (name.equals("<init>")) {
                require(DexConstructorPairs.validFlags(access) && descriptor.endsWith(")V"));
                constructor = true;
            } else if (name.equals("<clinit>")) {
                require(access == (ACC_CONSTRUCTOR | AccessFlags.ACC_STATIC) && descriptor.equals("()V"));
            } else {
                require(DexTypes.validName(name) && validMethodFlags(access));
            }
            // Java 不允许仅靠返回类型重载, 也不能在生成时覆盖已有位置表.
            require(signatures.add(name + descriptor.substring(0, descriptor.indexOf(')') + 1)));
            var metadata = annotations.remove(index);
            require(metadata == null || !name.equals("<clinit>"));
            pending.add(new DexClassLayout.Method(name + descriptor, access, code,
                    MethodTypeDesc.ofDescriptor(descriptor), metadata == null ? Annotations.EMPTY : metadata));
        }
        require(constructor && annotations.isEmpty());
        return new DexClassLayout(flags, contract, List.copyOf(members), List.copyOf(pending),
                method -> readCode(method.offset(), method.flags(), method.proto(), declared, entry, declarations,
                        method.annotations()));
    }

    // 只从唯一匹配类的声明方法中选择实现, 不接受静态标记与方法分组冲突的定义.
    private Optional<DexCode> findMethod(int classEntry, String name, MethodTypeDesc proto) {
        return findMethod(classEntry, name, proto, new DexDiagnostic.Progress());
    }

    private Optional<DexCode> findMethod(int classEntry, String name, MethodTypeDesc proto, DexDiagnostic.Progress progress) {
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
        var encoded = staticInitializers(dex.getInt(classEntry + 28), statics);
        var declared = readFields(cursor, statics, instances, encoded, ownerId, isInterface, null,
                fieldSignatures(dex.getInt(classEntry + 20), statics + instances, false));

        // 两组方法各自从索引 0 开始累加差值, 不能沿用上一组的末尾索引.
        int index = 0;
        int selectedCode = 0;
        int selectedFlags = 0;
        int selectedId = -1;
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
                if (code == 0) {
                    progress.stage = DexDiagnostic.Reason.NO_CODE;
                    return Optional.empty();
                }
                require(selectedCode == 0);
                if (name.equals("<init>")) {
                    require(DexConstructorPairs.validFlags(flags) && proto.returnType().descriptorString().equals("V"));
                    require(!isInterface);
                } else if (name.equals("<clinit>")) {
                    require(flags == (ACC_CONSTRUCTOR | AccessFlags.ACC_STATIC));
                } else {
                    require(validMethodFlags(flags));
                }
                selectedId = index;
                selectedCode = code;
                selectedFlags = flags;
            }
        }
        // 被调方法可能排在入口之后, 必须等本类声明完整后再解析调用.
        if (selectedCode == 0) {
            return Optional.empty();
        }
        var result = readCode(selectedCode, selectedFlags, proto, declared, classEntry, declarations,
                annotations(dex.getInt(classEntry + 20), selectedId));
        if (name.equals("<init>") && !DexConstructorBridge.hasMarker(proto.descriptorString())) {
            // 合成委托的同类构造调用单独验证. 普通构造器不允许越过其他有副作用的指令搜索 super.
            progress.stage = DexDiagnostic.Reason.SUPER_CONSTRUCTOR;
            short[] words = result.units();
            String parent = classOwner(dex.getInt(classEntry + 8));
            int pc = DexConstructorPairs.firstCall(words);
            if (pc >= 0) {
                var target = result.methods().get(Short.toUnsignedInt(words[pc + 1]));
                require(target != null && target.owner().equals(parent));
            } else {
                // 匿名回调允许先保存捕获变量, 由 DexCapturedAction 另行核准完整构造序列.
                require(parent.equals("java/lang/Object"));
            }
        }
        return Optional.of(result);
    }

    // 编码初值只覆盖静态声明的有序前缀. 不按全局 field_id 或过滤后的列表编号取值.
    private List<DexEncodedValue> staticInitializers(int offset, int statics) {
        if (offset == 0) {
            return List.of();
        }
        checkData(offset, 1);
        var cursor = dex.duplicate().position(offset);
        int count = uleb(cursor);
        require(count <= statics && count <= cursor.remaining() && count <= MAX_FIELD_DECLARATIONS);
        var values = new ArrayList<DexEncodedValue>(count);
        int budget = 1_048_576;
        for (int i = 0; i < count; i++) {
            var value = DexEncodedValue.read(cursor, this::stringLiteral, this::typeText);
            if (value.text() != null) {
                budget -= value.text().length();
                require(budget >= 0);
            }
            values.add(value);
        }
        return values;
    }

    // DEX MUTF-8 按 UTF-16 单元计数, 仅 U+0000 允许使用双字节超长编码.
    private String stringLiteral(int index) {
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

    // 两组字段分别累加编号. 无法完整检查同名冲突时只校验结构, 不返回部分字段表.
    private Map<Integer, DexCode.Field> readFields(ByteBuffer cursor, int statics, int instances,
                                                   List<DexEncodedValue> encoded,
                                                   int ownerId, boolean isInterface, List<DexClassLayout.Field> members,
                                                   Map<Integer, String> signatures) {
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
            if (!descriptor.startsWith("[[") && DexTypes.validType(descriptor)) {
                boolean isFinal = (flags & AccessFlags.ACC_FINAL) != 0;
                var value = i < encoded.size() ? encoded.get(i) : null;
                boolean initialized = value != null && !value.isDefault(descriptor);
                String signature = signatures.remove(index);
                String source = "";
                if (signature != null) {
                    try {
                        source = DexFieldSignature.parse(signature, descriptor);
                    } catch (IllegalArgumentException unsupported) {
                        // 单方法不使用未证实的泛型推断, 整类不能悄悄擦除原签名.
                        if (members != null) {
                            throw unsupported;
                        }
                    }
                }
                declared.put(index, new DexCode.Field(name, descriptor, isFinal, isStatic, initialized, source,
                        (flags & AccessFlags.ACC_VOLATILE) != 0));
                if (members != null) {
                    String literal = value == null ? "" : value.literal(descriptor);
                    if (initialized && !source.isEmpty()) {
                        // Class<T> 的擦除不能证明 T 与 type_idx 相同.
                        require(descriptor.equals("Ljava/lang/Class;")
                                && source.equals("java.lang.Class<" + DexTypedMethod.type(value.text()) + ">"));
                    }
                    // DEX 省略尾部默认值. 先记下默认字面量, 若 <clinit> 有唯一赋值则改为空白声明.
                    if (value == null && isStatic && isFinal && descriptor.length() == 1) {
                        literal = DexTypedMethod.literal(descriptor, 0);
                    }
                    members.add(new DexClassLayout.Field(name, descriptor, flags, source, literal, initialized));
                }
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
        return memberText(dex, index, limit);
    }

    // 在指定游标上读取字符串, 让可选调试信息复用相同的长度和编码检查.
    private String memberText(ByteBuffer cursor, int index, int limit) {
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
                             int classEntry, Map<Integer, Integer> declarations, Annotations annotations) {
        int registers = dex.getChar(code);
        int inputs = dex.getChar(code + 2);
        int outputs = dex.getChar(code + 4);
        int tries = dex.getChar(code + 6);
        int debug = dex.getInt(code + 8);
        int count = dex.getInt(code + 12);
        require(inputs <= registers && count > 0 && count <= MAX_UNITS);
        checkData(code + 16, 2 * count);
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
        var literals = new HashMap<Integer, String>();
        var refs = new HashMap<Integer, DexCode.FieldRef>();
        var references = readReferences(units, classEntry, declarations, allocations, literals, refs);
        var handlers = DexTryTable.read(dex, code + 16 + 2 * count, count, tries, this::classOwner);
        return new DexCode(flags, registers, inputs, units, declared, references, outputs, handlers, allocations,
                readParameterNames(debug, proto.parameterCount()), literals, refs, annotations.exceptions(), annotations.signature());
    }

    /** 只解释可以完整还原到方法声明中的系统注解. */
    record Annotations(List<String> exceptions, String signature) {
        private static final Annotations EMPTY = new Annotations(List.of(), "");
    }

    // 字段注解使用 field_id, 与方法注解是两张独立的有序表.
    private Map<Integer, String> fieldSignatures(int directory, int fieldCount, boolean strict) {
        var result = new HashMap<Integer, String>();
        if (directory == 0) {
            return result;
        }
        checkData(directory, 16);
        int count = dex.getInt(directory + 4);
        require(directory % 4 == 0 && count >= 0 && count <= Math.min(fieldCount, MAX_FIELD_DECLARATIONS));
        if (count == 0) {
            return result;
        }
        checkData(directory + 16, count * 8);
        int previous = -1;
        int budget = 65_536;
        for (int i = 0; i < count; i++) {
            int entry = directory + 16 + i * 8;
            int field = dex.getInt(entry);
            int set = dex.getInt(entry + 4);
            require(field > previous && field < fields.size);
            checkData(set, 4);
            budget -= dex.getInt(set);
            require(budget >= 0);
            var annotation = readAnnotations(set, strict);
            budget -= annotation.signature().length();
            require(budget >= 0);
            require(annotation.exceptions().isEmpty() && (!strict || !annotation.signature().isEmpty()));
            if (!annotation.signature().isEmpty()) {
                result.put(field, annotation.signature());
            }
            previous = field;
        }
        return result;
    }

    // 整类模式拒绝其他注解以及不属于本类的方法.
    private Map<Integer, Annotations> declaredAnnotations(int directory, int methodCount) {
        var result = new HashMap<Integer, Annotations>();
        if (directory == 0) {
            return result;
        }
        checkData(directory, 16);
        int fieldCount = dex.getInt(directory + 4);
        require(directory % 4 == 0 && fieldCount >= 0 && fieldCount <= 128 && dex.getInt(directory + 12) == 0);
        // D8 也会为没有类注解的声明写入显式空集合.
        int classSet = dex.getInt(directory);
        if (classSet != 0) {
            checkData(classSet, 4);
            require(classSet % 4 == 0 && dex.getInt(classSet) == 0);
        }
        int count = dex.getInt(directory + 8);
        require(count >= 0 && count <= methodCount && fieldCount + count > 0);
        directory += fieldCount * 8;
        if (count == 0) {
            return result;
        }
        checkData(directory + 16, count * 8);
        int previous = -1;
        for (int i = 0; i < count; i++) {
            int entry = directory + 16 + i * 8;
            int method = dex.getInt(entry);
            require(method > previous);
            int set = dex.getInt(entry + 4);
            checkData(set, 4);
            require(dex.getInt(set) > 0 && dex.getInt(set) <= 2);
            result.put(method, readAnnotations(set, true));
            previous = method;
        }
        return result;
    }

    // 只读取目标方法的系统注解. 不能从调用名称猜测受检异常或静默丢失损坏的声明.
    private Annotations annotations(int directory, int methodId) {
        if (directory == 0) {
            return Annotations.EMPTY;
        }
        checkData(directory, 16);
        int fieldsCount = dex.getInt(directory + 4);
        int methodsCount = dex.getInt(directory + 8);
        require(directory % 4 == 0 && fieldsCount >= 0 && methodsCount >= 0 && methodsCount <= methods.size);
        require((long) fieldsCount + methodsCount <= (dex.limit() - directory - 16) / 8);
        int set = 0;
        for (int i = 0; i < methodsCount; i++) {
            int position = directory + 16 + (fieldsCount + i) * 8;
            if (dex.getInt(position) == methodId) {
                require(set == 0);
                set = dex.getInt(position + 4);
                checkData(set, 4);
            }
        }
        if (set == 0) {
            return Annotations.EMPTY;
        }
        return readAnnotations(set, false);
    }

    // 预览只取方法签名和异常表. 整类模式不得静默丢失其他注解.
    private Annotations readAnnotations(int set, boolean strict) {
        int size = dex.getInt(set);
        require(set % 4 == 0 && size >= 0 && size <= 256);
        checkData(set + 4, size * 4);
        String signature = "";
        var names = new LinkedHashSet<String>();
        for (int i = 0; i < size; i++) {
            int offset = dex.getInt(set + 4 + i * 4);
            checkData(offset, 3);
            var cursor = dex.duplicate().position(offset);
            int visibility = Byte.toUnsignedInt(cursor.get());
            int type = uleb(cursor);
            if (typeMatches(type, "Ldalvik/annotation/Signature;")) {
                require(signature.isEmpty() && visibility == 2);
                signature = readSignature(cursor);
                continue;
            }
            if (!typeMatches(type, "Ldalvik/annotation/Throws;")) {
                require(!strict);
                continue;
            }
            require(names.isEmpty() && visibility == 2 && uleb(cursor) == 1);
            require(stringMatches(uleb(cursor), "value") && cursor.get() == 0x1c);
            int count = uleb(cursor);
            require(count > 0 && count <= 64);
            for (int j = 0; j < count; j++) {
                // VALUE_TYPE 使用最小宽度的小端无符号 type_idx.
                int tag = Byte.toUnsignedInt(cursor.get());
                require(tag == 0x18 || tag == 0x38);
                int id = Byte.toUnsignedInt(cursor.get());
                if (tag == 0x38) {
                    id |= Byte.toUnsignedInt(cursor.get()) << 8;
                }
                require(names.add(classOwner(id)));
            }
        }
        return new Annotations(List.copyOf(names), signature);
    }

    // Signature.value 是按顺序拼接的 VALUE_STRING 数组, 不是原型描述符索引.
    private String readSignature(ByteBuffer cursor) {
        require(uleb(cursor) == 1 && stringMatches(uleb(cursor), "value") && cursor.get() == 0x1c);
        int count = uleb(cursor);
        require(count > 0 && count <= 256);
        var result = new StringBuilder();
        for (int i = 0; i < count; i++) {
            int tag = Byte.toUnsignedInt(cursor.get());
            require((tag & 31) == 0x17 && (tag >>> 5) <= 3);
            int id = 0;
            for (int j = 0; j <= (tag >>> 5); j++) {
                id |= Byte.toUnsignedInt(cursor.get()) << (8 * j);
            }
            String piece = memberText(id, 4096 - result.length());
            require(!piece.isEmpty());
            result.append(piece);
        }
        return result.toString();
    }

    // 仅读取 debug_info_item 参数头, 不解释后续调试指令. 参数数不含接收者, 宽参数只计一次.
    private List<String> readParameterNames(int debug, int count) {
        if (debug == 0 || count == 0 || count > MAX_ARGUMENT_WORDS) {
            return List.of();
        }
        try {
            checkData(debug, 2);
            ByteBuffer header = dex.duplicate().position(debug);
            uleb(header); // 跳过 line_start.
            if (uleb(header) != count || header.remaining() < count) {
                return List.of();
            }
            // 字符串查表使用独立游标, 不改变参数头或主缓冲区的位置.
            ByteBuffer text = dex.duplicate();
            var names = new LinkedHashSet<String>(count);
            for (int i = 0; i < count; i++) {
                int index = uleb(header) - 1; // uleb128p1 的零值表示缺名.
                if (index < 0 || index >= strings.size) {
                    return List.of();
                }
                String name = memberText(text, index, MAX_MEMBER_NAME);
                if (!DexTypes.validName(name) || !names.add(name)) {
                    return List.of();
                }
            }
            return List.copyOf(names);
        } catch (IllegalArgumentException | IndexOutOfBoundsException | BufferUnderflowException invalid) {
            // 可选调试数据损坏不影响已验证的代码和成员表.
            return List.of();
        }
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
                                                        Map<Integer, String> allocations,
                                                        Map<Integer, String> literals,
                                                        Map<Integer, DexCode.FieldRef> refs) {
        var calls = new HashMap<Integer, Integer>();
        for (int pc = 0; pc < units.length;) {
            int op = units[pc] & 0xff;
            int invokeWidth = DexInvokeDecoder.typedWidth(op);
            int width = invokeWidth != 0 ? invokeWidth : nonInvokeWidth(units[pc]);
            if (width == 0 || width > units.length - pc) {
                break;
            }
            if ((op == 0x1f || op == 0x20) && units.length <= 512) {
                int id = Short.toUnsignedInt(units[pc + 1]);
                String descriptor = typeText(id);
                require(DexTypes.validType(descriptor));
                allocations.put(id, descriptor.startsWith("[") ? descriptor : classOwner(id));
            } else if (op == 0x22) {
                allocations.computeIfAbsent(Short.toUnsignedInt(units[pc + 1]), this::classOwner);
            } else if ((op == 0x23 || DexFilledArray.supports(op)) && units.length <= 512) {
                int id = Short.toUnsignedInt(units[pc + 1]);
                String descriptor = typeText(id);
                require(descriptor.startsWith("[") && DexTypes.validType(descriptor));
                allocations.put(id, descriptor);
            } else if (op == 0x1a && units.length <= 512) {
                int index = Short.toUnsignedInt(units[pc + 1]);
                String value = memberText(index, 4096);
                if (!value.isEmpty() || stringMatches(index, "")) {
                    literals.put(index, value);
                }
            } else if (op >= 0x52 && op <= 0x6d && units.length <= 512) {
                int index = Short.toUnsignedInt(units[pc + 1]);
                int field = fields.at(index);
                String name = memberText(dex.getInt(field + 4), MAX_MEMBER_NAME);
                String descriptor = typeText(dex.getChar(field + 2));
                if (DexTypes.validName(name) && DexTypes.validType(descriptor)) {
                    refs.put(index, new DexCode.FieldRef(classOwner(dex.getChar(field)), name, descriptor));
                }
            } else if (invokeWidth != 0) {
                // 3rc 与 35c 分派顺序相同. 同一目标的分派互相冲突时不提供引用.
                int kind = op >= 0x74 ? op - 6 : op;
                calls.merge(Short.toUnsignedInt(units[pc + 1]), kind, (a, b) -> a.equals(b) ? a : -1);
            }
            pc += width;
        }
        var references = new HashMap<Integer, DexCode.Method>();
        HashSet<Long> declaredSignatures = null;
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
                if (type.startsWith("[")) {
                    var method = new DexCode.Method(type, name, referenceDescriptor(dex.getChar(entry + 2)), -1);
                    require(DexTypedCall.arrayClone(method, kind));
                    references.put(id, method);
                    continue;
                }
                int current = dex.getInt(classEntry);
                // 只保留跨类静态访问器的原名, 后续仍须按真实声明核准分派和源码别名.
                boolean accessor = ownerId != current && kind == 0x71 && DexNestAccessor.matches(name);
                require(type.startsWith("L") && DexTypes.validType(type)
                        && (constructor || DexTypes.validName(name) || accessor));
                int flags = -1;
                if (ownerId == current) {
                    flags = declarations.getOrDefault(id, -1);
                    boolean isInterface = (dex.getInt(classEntry + 4) & AccessFlags.ACC_INTERFACE) != 0;
                    if (constructor) {
                        require(!isInterface && DexConstructorPairs.validFlags(flags));
                    } else if (flags == -1 && kind == 0x6e && !isInterface) {
                        // 仅本类 virtual 允许延后解析继承声明. 重复 method_id 不能绕过已有声明的分派检查.
                        if (declaredSignatures == null) {
                            declaredSignatures = new HashSet<>(declarations.size());
                            for (int declared : declarations.keySet()) {
                                declaredSignatures.add(methodSignatureId(methods.at(declared)));
                            }
                        }
                        require(!declaredSignatures.contains(methodSignatureId(entry)));
                    } else {
                        require(validMethodFlags(flags) && kind == dispatch(flags, isInterface));
                    }
                } else {
                    // 重复的 type_id 不能把未声明的本类方法伪装成外部引用.
                    require(!typeMatches(current, type));
                }
                String descriptor = referenceDescriptor(dex.getChar(entry + 2), constructor && ownerId != current);
                require(!constructor || descriptor.endsWith(")V"));
                references.put(id, new DexCode.Method(type.substring(1, type.length() - 1), name, descriptor, flags));
            } catch (IllegalArgumentException | BufferUnderflowException invalid) {
                // 不返回残缺引用, 由调用解码器拒绝缺少元数据的指令.
                continue;
            }
        }
        return references;
    }

    // 同一声明类中用 name_idx 和 proto_idx 区分重载, 不重复解析字符串和参数表.
    private long methodSignatureId(int entry) {
        return (long) dex.getInt(entry + 4) << 16 | dex.getChar(entry + 2);
    }

    // 仅跨过已知宽度的非调用指令. 只有全零才是 nop, 遇到载荷或未知指令停止扫描.
    private static int nonInvokeWidth(short word) {
        int op = word & 0xff;
        if (DexNumeric.width(op) != 0) {
            return DexNumeric.width(op);
        }
        if (DexArrayOp.width(op) != 0) {
            return DexArrayOp.width(op);
        }
        // 实例字段为 22c, 静态字段为 21c, 宽值也只占两个代码单元.
        if (op >= 0x52 && op <= 0x6d || DexCondition.supports(op) || DexFloatCompare.supports(op)) {
            return 2;
        }
        return switch (op) {
            case 0 -> word == 0 ? 1 : 0;
            case 7, 8, 9 -> op - 6; // move-object*
            case 0x0d, 0x1d, 0x1e, 0x27 -> 1; // move-exception, monitor-*, throw
            case 0x1a, 0x1f, 0x20, 0x22 -> 2; // const-string, check-cast, instance-of, new-instance
            case 0x0a, 0x0b, 0x0c, 0x0e, 0x0f, 0x10, 0x11 -> 1; // move-result*, return*
            case 0x28, 0x29, 0x2a -> op - 0x28 + 1; // goto*
            case 0x24, 0x25, 0x26, 0x2b, 0x2c -> 3; // filled-new-array*, fill-array-data, switch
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
        return referenceDescriptor(index, false);
    }

    // 合成构造器末尾的 D8 标记仅保留在原始元数据中, 不作为可发射的源码类型.
    private String referenceDescriptor(int index, boolean syntheticInit) {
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
                    && parameter.endsWith("-IA;") && DexTypes.validOwner(parameter.substring(1, parameter.length() - 4));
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
    private int positionString(ByteBuffer cursor, int index) {
        int offset = dex.getInt(strings.at(index));
        checkData(offset, 1);
        cursor.position(offset);
        int length = uleb(cursor);
        require(length < cursor.remaining());
        return length;
    }

    // ASCII 字符在 MUTF-8 中占一个字节, 同时比对 UTF-16 长度和终止符.
    private boolean stringMatches(int index, String expected) {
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
