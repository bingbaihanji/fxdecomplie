package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;
import static com.bingbaihanji.bdec.dex.DexTables.MAX_FIELD_DECLARATIONS;
import static com.bingbaihanji.bdec.dex.DexTables.MAX_MEMBER_NAME;
import static com.bingbaihanji.bdec.dex.DexTables.uleb;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 读取当前文件的声明注解与外围关系. 单方法按需取证, 整类必须验证全部声明. */
final class DexAnnotationReader {
    private final ByteBuffer dex;
    private final DexTables tables;

    // 共享已校验的数据区和索引表, 每项变长注解使用独立游标.
    DexAnnotationReader(ByteBuffer dex, DexTables tables) {
        this.dex = dex;
        this.tables = tables;
    }

    /** 只解释可以完整还原到方法声明中的系统注解. */
    record Annotations(List<String> exceptions, String signature, boolean bridgeParameter) {
        Annotations(List<String> exceptions, String signature) {
            this(exceptions, signature, false);
        }

        static final Annotations EMPTY = new Annotations(List.of(), "");
    }

    /** 具名成员与方法内匿名类的外围证据互斥, 恰有一项非空. */
    record Enclosure(DexMemberClass member, DexCode.Method method) {}

    // 只在当前 class_def 的类注解集合中取证, 不从字段或方法注解补全缺失项.
    Optional<Enclosure> enclosure(int entry, String owner) {
        if (!tables.classOwner(dex.getInt(entry)).equals(owner)) {
            return Optional.empty();
        }
        int directory = dex.getInt(entry + 20);
        if (directory == 0) {
            return Optional.empty();
        }
        tables.checkData(directory, 16);
        require(directory % 4 == 0);
        int set = dex.getInt(directory);
        if (set == 0) {
            return Optional.empty();
        }
        tables.checkData(set, 4);
        int size = dex.getInt(set);
        require(set % 4 == 0 && size >= 2 && size <= 256);
        tables.checkData(set + 4, size * 4);
        int previous = -1;
        String enclosing = null;
        DexCode.Method method = null;
        String simpleName = null;
        int flags = -1;
        for (int i = 0; i < size; i++) {
            int offset = dex.getInt(set + 4 + i * 4);
            tables.checkData(offset, 3);
            var cursor = dex.duplicate().position(offset);
            int visibility = Byte.toUnsignedInt(cursor.get());
            int type = uleb(cursor);
            require(visibility <= 2 && type > previous);
            previous = type;
            switch (tables.classOwner(type)) {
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
                    require(flags >= 0 && tables.stringMatches(uleb(cursor), "name"));
                    var name = DexEncodedValue.read(cursor, tables::stringLiteral, tables::typeText);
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
        require(tables.stringMatches(uleb(cursor), "value"));
        int header = Byte.toUnsignedInt(cursor.get());
        int width = (header >>> 5) + 1;
        require((header & 0x1f) == 0x1a && width <= Integer.BYTES);
        int index = 0;
        for (int i = 0; i < width; i++) {
            index |= Byte.toUnsignedInt(cursor.get()) << (i * Byte.SIZE);
        }
        int entry = tables.methods.at(index);
        String owner = tables.classOwner(dex.getChar(entry));
        String name = tables.memberText(dex.getInt(entry + 4), MAX_MEMBER_NAME);
        String descriptor = tables.referenceDescriptor(dex.getChar(entry + 2));
        require(DexTypes.validName(name) || name.equals("<init>") && descriptor.endsWith(")V"));
        return new DexCode.Method(owner, name, descriptor, -1);
    }

    // encoded_annotation 的元素按名称索引排序, 不接受同宽异型值.
    private DexEncodedValue memberElement(ByteBuffer cursor, String key, String descriptor) {
        require(tables.stringMatches(uleb(cursor), key));
        var value = DexEncodedValue.read(cursor, tables::stringLiteral, tables::typeText);
        require(descriptor.equals(value.valueType()));
        return value;
    }

    // 只读取类注解集合. D8 可省略目录或写入空集合, 两者都不代表声明了类型变量.
    String classSignature(int entry) {
        int directory = dex.getInt(entry + 20);
        if (directory == 0) {
            return "";
        }
        tables.checkData(directory, 16);
        require(directory % 4 == 0);
        int set = dex.getInt(directory);
        if (set == 0) {
            return "";
        }
        tables.checkData(set, 4);
        var declaration = readAnnotations(set, false);
        require(declaration.exceptions().isEmpty());
        return declaration.signature();
    }

    // 字段注解使用 field_id, 与方法注解是两张独立的有序表.
    Map<Integer, String> fieldSignatures(int directory, int fieldCount, boolean strict) {
        var result = new HashMap<Integer, String>();
        if (directory == 0) {
            return result;
        }
        tables.checkData(directory, 16);
        int count = dex.getInt(directory + 4);
        require(directory % 4 == 0 && count >= 0 && count <= Math.min(fieldCount, MAX_FIELD_DECLARATIONS));
        if (count == 0) {
            return result;
        }
        tables.checkData(directory + 16, count * 8);
        int previous = -1;
        int budget = 65_536;
        for (int i = 0; i < count; i++) {
            int entry = directory + 16 + i * 8;
            int field = dex.getInt(entry);
            int set = dex.getInt(entry + 4);
            require(field > previous && field < tables.fields.size());
            tables.checkData(set, 4);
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

    // 整类不能忽略声明注解. 仅接受已消费的签名, 直接成员列表及成对的外围声明.
    DexClassHeader classHeader(int entry) {
        int directory = dex.getInt(entry + 20);
        if (directory == 0) {
            return DexClassHeader.EMPTY;
        }
        tables.checkData(directory, 16);
        int set = dex.getInt(directory);
        if (set == 0) {
            return DexClassHeader.EMPTY;
        }
        tables.checkData(set, 4);
        int size = dex.getInt(set);
        require(set % 4 == 0 && size >= 0 && size <= 4);
        tables.checkData(set, 4 + 4 * size);
        int previous = -1;
        String signature = "";
        List<String> members = List.of();
        boolean inner = false;
        boolean enclosing = false;
        // 同一成员既可被外层声明, 也可拥有自己的成员. 每种系统注解必须完整且唯一.
        for (int i = 0; i < size; i++) {
            int offset = dex.getInt(set + 4 + 4 * i);
            tables.checkData(offset, 3);
            var cursor = dex.duplicate().position(offset);
            require(cursor.get() == 2);
            int type = uleb(cursor);
            require(type > previous);
            previous = type;
            switch (tables.classOwner(type)) {
                case "dalvik/annotation/Signature" -> {
                    require(signature.isEmpty());
                    signature = readSignature(cursor);
                }
                case "dalvik/annotation/MemberClasses" -> {
                    require(members.isEmpty());
                    members = annotationTypes(cursor);
                }
                case "dalvik/annotation/EnclosingClass" -> enclosing = true;
                case "dalvik/annotation/InnerClass" -> inner = true;
                default -> throw new IllegalArgumentException();
            }
        }
        require(inner == enclosing);
        var member = inner ? enclosure(entry, tables.classOwner(dex.getInt(entry))).map(Enclosure::member)
                .orElseThrow(IllegalArgumentException::new) : null;
        return new DexClassHeader(signature, members, member);
    }

    // 整类模式拒绝不属于本类的方法, 类级注解由 classHeader 单独核准.
    Map<Integer, Annotations> declaredAnnotations(int directory, int methodCount, DexClassHeader header) {
        var result = new HashMap<Integer, Annotations>();
        if (directory == 0) {
            return result;
        }
        tables.checkData(directory, 16);
        int fieldCount = dex.getInt(directory + 4);
        require(directory % 4 == 0 && fieldCount >= 0 && fieldCount <= 128 && dex.getInt(directory + 12) == 0);
        int count = dex.getInt(directory + 8);
        require(count >= 0 && count <= methodCount && (fieldCount + count > 0 || !header.equals(DexClassHeader.EMPTY)));
        directory += fieldCount * 8;
        if (count == 0) {
            return result;
        }
        tables.checkData(directory + 16, count * 8);
        int previous = -1;
        for (int i = 0; i < count; i++) {
            int entry = directory + 16 + i * 8;
            int method = dex.getInt(entry);
            require(method > previous);
            int set = dex.getInt(entry + 4);
            tables.checkData(set, 4);
            require(dex.getInt(set) > 0 && dex.getInt(set) <= 2);
            result.put(method, readAnnotations(set, true, method, header.member()));
            previous = method;
        }
        return result;
    }

    // 只读取目标方法的系统注解. 不能从调用名称猜测受检异常或静默丢失损坏的声明.
    Annotations methodAnnotations(int directory, int methodId) {
        if (directory == 0) {
            return Annotations.EMPTY;
        }
        tables.checkData(directory, 16);
        int fieldsCount = dex.getInt(directory + 4);
        int methodsCount = dex.getInt(directory + 8);
        require(directory % 4 == 0 && fieldsCount >= 0 && methodsCount >= 0 && methodsCount <= tables.methods.size());
        require((long) fieldsCount + methodsCount <= (dex.limit() - directory - 16) / 8);
        int set = 0;
        for (int i = 0; i < methodsCount; i++) {
            int position = directory + 16 + (fieldsCount + i) * 8;
            if (dex.getInt(position) == methodId) {
                require(set == 0);
                set = dex.getInt(position + 4);
                tables.checkData(set, 4);
            }
        }
        if (set == 0) {
            return Annotations.EMPTY;
        }
        return readAnnotations(set, false);
    }

    // 预览只取方法签名和异常表. 整类模式不得静默丢失其他注解.
    private Annotations readAnnotations(int set, boolean strict) {
        return readAnnotations(set, strict, -1, null);
    }

    // 只有严格类模式可验证并消除编译器声明的隐式形参, 不影响单方法宽松预览.
    private Annotations readAnnotations(int set, boolean strict, int method, DexMemberClass member) {
        boolean parameters = false;
        boolean bridgeParameter = false;
        int size = dex.getInt(set);
        require(set % 4 == 0 && size >= 0 && size <= 256);
        tables.checkData(set + 4, size * 4);
        String signature = "";
        var names = new LinkedHashSet<String>();
        for (int i = 0; i < size; i++) {
            int offset = dex.getInt(set + 4 + i * 4);
            tables.checkData(offset, 3);
            var cursor = dex.duplicate().position(offset);
            int visibility = Byte.toUnsignedInt(cursor.get());
            int type = uleb(cursor);
            if (tables.typeMatches(type, "Ldalvik/annotation/Signature;")) {
                require(signature.isEmpty() && visibility == 2);
                signature = readSignature(cursor);
                continue;
            }
            if (member != null && tables.typeMatches(type, "Ldalvik/annotation/MethodParameters;")) {
                require(!parameters && visibility == 2);
                bridgeParameter = DexImplicitParameters.verify(dex, tables, cursor, method, member, size);
                parameters = true;
                continue;
            }
            if (!tables.typeMatches(type, "Ldalvik/annotation/Throws;")) {
                require(!strict);
                continue;
            }
            require(names.isEmpty() && visibility == 2);
            names.addAll(annotationTypes(cursor));
        }
        return new Annotations(List.copyOf(names), signature, bridgeParameter);
    }

    // Throws 和 MemberClasses 都是非空且元素唯一的类型数组.
    private List<String> annotationTypes(ByteBuffer cursor) {
        var names = new LinkedHashSet<String>();
        require(uleb(cursor) == 1);
        require(tables.stringMatches(uleb(cursor), "value") && cursor.get() == 0x1c);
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
            require(names.add(tables.classOwner(id)));
        }
        return List.copyOf(names);
    }

    // Signature.value 是按顺序拼接的 VALUE_STRING 数组, 不是原型描述符索引.
    private String readSignature(ByteBuffer cursor) {
        require(uleb(cursor) == 1 && tables.stringMatches(uleb(cursor), "value") && cursor.get() == 0x1c);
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
            String piece = tables.memberText(id, 4096 - result.length());
            require(!piece.isEmpty());
            result.append(piece);
        }
        return result.toString();
    }
}
