package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;
import static com.bingbaihanji.bdec.dex.DexTables.MAX_FIELD_DECLARATIONS;
import static com.bingbaihanji.bdec.dex.DexTables.MAX_MEMBER_NAME;
import static com.bingbaihanji.bdec.dex.DexMemberFlags.VISIBILITY;
import static com.bingbaihanji.bdec.dex.DexTables.uleb;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 从单个类的字段声明读取层次元数据或源码字段, 保留两种用途各自的校验边界. */
final class DexFieldReader {
    // 合成字段参与同名冲突检查, 但不能直接当作 Java 声明.
    private static final int FIELD_FLAGS = VISIBILITY | AccessFlags.ACC_STATIC | AccessFlags.ACC_FINAL
            | AccessFlags.ACC_VOLATILE | AccessFlags.ACC_TRANSIENT;

    private final ByteBuffer dex;
    private final DexTables tables;
    private final DexAnnotationReader annotations;
    private final int classEntry;
    private final int ownerId;
    private final int classFlags;

    // 字段初值和签名必须取自同一个 class_def, 不能沿用引用方的声明目录.
    DexFieldReader(ByteBuffer dex, DexTables tables, DexAnnotationReader annotations, int classEntry) {
        this.dex = dex;
        this.tables = tables;
        this.annotations = annotations;
        this.classEntry = classEntry;
        ownerId = dex.getInt(classEntry);
        classFlags = dex.getInt(classEntry + 4);
    }

    // 层次查询保留原始访问标志, 不消耗编码初值和源码签名.
    DexHierarchy.Member member(ByteBuffer cursor, int id, String owner, boolean isStatic) {
        int ref = tables.fields.at(id);
        int access = uleb(cursor);
        require(dex.getChar(ref) == ownerId);
        String name = tables.memberText(dex.getInt(ref + 4), MAX_MEMBER_NAME);
        String descriptor = tables.typeText(dex.getChar(ref + 2));
        require(!name.isEmpty() && DexTypes.validType(descriptor));
        // 枚举常量的专属标志只在本类同型的公开静态常量上有效.
        boolean constant = isStatic && (classFlags & AccessFlags.ACC_ENUM) != 0
                && descriptor.equals("L" + owner + ";") && access == (AccessFlags.ACC_ENUM
                | AccessFlags.ACC_PUBLIC | AccessFlags.ACC_STATIC | AccessFlags.ACC_FINAL);
        require(constant || validFieldFlags(access & ~AccessFlags.ACC_SYNTHETIC, isStatic));
        return new DexHierarchy.Member(owner, name, descriptor, access);
    }

    // 编码初值只覆盖静态声明的有序前缀. 不按全局 field_id 或过滤后的列表编号取值.
    private List<DexEncodedValue> staticInitializers(int offset, int statics) {
        if (offset == 0) {
            return List.of();
        }
        tables.checkData(offset, 1);
        var cursor = dex.duplicate().position(offset);
        int count = uleb(cursor);
        require(count <= statics && count <= cursor.remaining() && count <= MAX_FIELD_DECLARATIONS);
        var values = new ArrayList<DexEncodedValue>(count);
        int budget = 1_048_576;
        for (int i = 0; i < count; i++) {
            var value = DexEncodedValue.read(cursor, tables::stringLiteral, tables::typeText);
            if (value.text() != null) {
                budget -= value.text().length();
                require(budget >= 0);
            }
            values.add(value);
        }
        return values;
    }

    /** 指令按 field_id 查找字段, 整类源码则保留声明顺序. */
    record Declarations(Map<Integer, DexCode.Field> byId, List<DexClassLayout.Field> members) {}

    // 两组字段分别累加编号. 整类必须消费所有字段签名, 单方法只保留可以证明的声明.
    Declarations read(ByteBuffer cursor, int statics, int instances, boolean strict,
                      DexFieldSignature.Resolver resolver) {
        var members = new ArrayList<DexClassLayout.Field>();
        var encoded = staticInitializers(dex.getInt(classEntry + 28), statics);
        int count = statics + instances;
        var signatures = annotations.fieldSignatures(dex.getInt(classEntry + 20), count, strict);
        boolean collect = (classFlags & AccessFlags.ACC_INTERFACE) == 0 && count <= MAX_FIELD_DECLARATIONS;
        DexClassVariables scope = null;
        var firstIds = new HashMap<String, Integer>();
        var declared = new HashMap<Integer, DexCode.Field>();
        int index = 0;
        for (int i = 0; i < count; i++) {
            index = tables.fields.nextIndex(cursor, index, i == 0 || i == statics);
            int entry = tables.fields.at(index);
            require(dex.getChar(entry) == ownerId);
            int flags = uleb(cursor);
            if (!collect) {
                continue;
            }

            // 按名称而非 string_id 判重. 两组字段共用名称空间, 不支持的声明也参与判重.
            String name = tables.memberText(dex.getInt(entry + 4), MAX_MEMBER_NAME);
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
            if (index > 0xffff || type >= tables.types.size() || !validFieldFlags(flags, isStatic)) {
                continue;
            }
            String descriptor = tables.typeText(type);
            // 实例字段由类型化路径按完整维数发射, 静态字段仍沿用原有编码初值边界.
            if (!DexTypes.validType(descriptor) || isStatic && descriptor.startsWith("[[")) {
                continue;
            }
            var value = i < encoded.size() ? encoded.get(i) : null;
            boolean initialized = value != null && !value.isDefault(descriptor);
            String signature = signatures.remove(index);
            if (signature != null && !isStatic && scope == null) {
                scope = classVariables();
            }
            String source = sourceType(signature, descriptor, isStatic ? DexClassVariables.EMPTY : scope,
                    strict, resolver);
            var field = new DexCode.Field(name, descriptor, (flags & AccessFlags.ACC_FINAL) != 0,
                    isStatic, initialized, source, (flags & AccessFlags.ACC_VOLATILE) != 0);
            declared.put(index, field);
            if (strict) {
                members.add(declaration(field, flags, value));
            }
        }
        require(!strict || signatures.isEmpty());
        return new Declarations(Map.copyOf(declared), List.copyOf(members));
    }

    // 静态字段不共享类变量. 仅按需解析, 不让无关的类注解阻断普通字段读取.
    private DexClassVariables classVariables() {
        try {
            return DexClassVariables.parse(annotations.classSignature(classEntry));
        } catch (IllegalArgumentException unsupported) {
            return DexClassVariables.EMPTY;
        }
    }

    // 单方法不使用未证实的泛型推断, 整类不能悄悄擦除原签名.
    private static String sourceType(String signature, String descriptor, DexClassVariables scope,
                                     boolean strict, DexFieldSignature.Resolver resolver) {
        if (signature == null) {
            return "";
        }
        try {
            return resolver.parse(signature, descriptor, scope);
        } catch (IllegalArgumentException unsupported) {
            if (strict) {
                throw unsupported;
            }
            return "";
        }
    }

    // 整类模式还须核对源码字面量, 不对单方法预览施加额外限制.
    private static DexClassLayout.Field declaration(DexCode.Field field, int flags, DexEncodedValue value) {
        String descriptor = field.descriptor();
        String literal = value == null ? "" : value.literal(descriptor);
        if (field.encoded() && !field.sourceType().isEmpty()) {
            // Class<T> 的擦除不能证明 T 与 type_idx 相同.
            require(descriptor.equals("Ljava/lang/Class;")
                    && field.sourceType().equals("java.lang.Class<" + DexTypedMethod.type(value.text()) + ">"));
        }
        // DEX 省略尾部默认值. 先记下默认字面量, 若 <clinit> 有唯一赋值则改为空白声明.
        if (value == null && field.isStatic() && field.isFinal() && descriptor.length() == 1) {
            literal = DexTypedMethod.literal(descriptor, 0);
        }
        return new DexClassLayout.Field(field.name(), descriptor, flags, field.sourceType(), literal, field.encoded());
    }

    // static 必须与声明分组一致, 访问级别互斥, final 与 volatile 也不能同时声明.
    private static boolean validFieldFlags(int flags, boolean isStatic) {
        return ((flags & AccessFlags.ACC_STATIC) != 0) == isStatic
                && (flags & ~FIELD_FLAGS) == 0 && Integer.bitCount(flags & VISIBILITY) <= 1
                && ((flags & AccessFlags.ACC_FINAL) == 0 || (flags & AccessFlags.ACC_VOLATILE) == 0);
    }
}
