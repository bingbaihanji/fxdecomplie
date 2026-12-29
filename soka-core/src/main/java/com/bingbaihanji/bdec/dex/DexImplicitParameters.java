package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;

import static com.bingbaihanji.bdec.dex.DexChecks.require;
import static com.bingbaihanji.bdec.dex.DexTables.uleb;

/** 核准编译器生成的隐式形参. 不将用户提供的参数名称或修饰符当成可丢弃的元数据. */
final class DexImplicitParameters {
    // MethodParameters 的隐式参数标志, 与类访问标志区分.
    private static final int MANDATED = 0x8000;

    // 只校验当前方法的注解, 不保留读取游标.
    private DexImplicitParameters() {
        throw new AssertionError();
    }

    // 非静态成员构造器首参为外围实例. 枚举构造器有名称和序号, valueOf 有一个隐式名称.
    static boolean verify(ByteBuffer dex, DexTables tables, ByteBuffer cursor, int id, DexMemberClass member, int size) {
        int method = tables.methods.at(id);
        boolean init = tables.stringMatches(dex.getInt(method + 4), "<init>");
        String descriptor = tables.referenceDescriptor(dex.getChar(method + 2));
        int count = MethodTypeDesc.ofDescriptor(descriptor).parameterCount();
        boolean enumeration = (member.accessFlags() & AccessFlags.ACC_ENUM) != 0;
        // 静态成员的单参数转发桥只记录匿名合成参数. 声明标志和实际转发体由类布局另行核准.
        boolean bridge = !enumeration && !init && Modifier.isStatic(member.accessFlags());
        if (bridge) {
            require(size == 1 && count == 1);
        } else if (enumeration) {
            if (init) {
                // 用户形参由枚举声明层逐一对照字段和调用点. 此处只校验固定的隐式前缀.
                require(descriptor.startsWith("(Ljava/lang/String;I") && descriptor.endsWith(")V"));
            } else {
                require(tables.stringMatches(dex.getInt(method + 4), "valueOf")
                        && descriptor.equals("(Ljava/lang/String;)L" + tables.classOwner(dex.getChar(method)) + ";"));
            }
        } else {
            require(size == 1 && init && !Modifier.isStatic(member.accessFlags())
                    && descriptor.startsWith("(L" + member.enclosing() + ";"));
        }
        require(uleb(cursor) == 2 && tables.stringMatches(uleb(cursor), "accessFlags"));
        require(cursor.get() == 0x1c && uleb(cursor) == count);
        // 私有成员类的外围参数由编译器合成, 其他具名成员类的外围参数由语言规定.
        int outer = Modifier.isPrivate(member.accessFlags()) ? AccessFlags.ACC_SYNTHETIC : MANDATED;
        for (int i = 0; i < count; i++) {
            var flag = DexEncodedValue.read(cursor, tables::stringLiteral, tables::typeText);
            int expected = bridge ? AccessFlags.ACC_SYNTHETIC : i == 0 ? outer | Modifier.FINAL : 0;
            if (enumeration) {
                expected = !init ? MANDATED : i < 2 ? AccessFlags.ACC_SYNTHETIC : 0;
            }
            require("I".equals(flag.valueType()) && flag.bits() == expected);
        }
        require(tables.stringMatches(uleb(cursor), "names") && cursor.get() == 0x1c && uleb(cursor) == count);
        for (int i = 0; i < count; i++) {
            require(cursor.get() == 0x1e);
        }
        return bridge;
    }
}
