package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_ABSTRACT;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_ENUM;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_FINAL;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_INTERFACE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PRIVATE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PROTECTED;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PUBLIC;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_STATIC;

/** 仅证明当前成员到直接外围类的一条边, 不从外围二进制名猜测更远的声明. */
record DexMemberClass(int accessFlags, String simpleName, String enclosing) {
    private static final int VISIBILITY = ACC_PUBLIC | ACC_PRIVATE | ACC_PROTECTED;

    // class_def 不携带成员的 static, private 和 protected. protected 在类定义上表现为 public.
    boolean matches(String owner, int classFlags) {
        int expected = accessFlags & ~(ACC_STATIC | ACC_PRIVATE | ACC_PROTECTED);
        if ((accessFlags & ACC_PROTECTED) != 0) {
            expected |= ACC_PUBLIC;
        }
        int split = Math.max(enclosing.lastIndexOf('/'), enclosing.lastIndexOf('$'));
        // 仅开放隐式静态且无常量专属子类的成员枚举, 不扩大整类发布范围.
        boolean memberEnum = (accessFlags & ACC_STATIC) != 0 && (classFlags & ~ACC_PUBLIC) == (ACC_ENUM | ACC_FINAL);
        return (validClassFlags(classFlags) || memberEnum) && classFlags == expected
                && Integer.bitCount(accessFlags & VISIBILITY) <= 1
                && ((classFlags & ACC_INTERFACE) == 0 || (accessFlags & ACC_STATIC) != 0)
                && DexTypes.validOwner(enclosing) && !simpleName.contains("$")
                && !simpleName.equals(enclosing.substring(split + 1))
                && DexTypes.validName(simpleName) && DexTypes.validOwner(simpleName)
                && owner.equals(enclosing + "$" + simpleName);
    }

    // 普通类与抽象接口均可作为外围声明, 不接受合成类或矛盾的修饰符.
    static boolean validClassFlags(int flags) {
        return (flags & ~(ACC_PUBLIC | ACC_FINAL | ACC_ABSTRACT | ACC_INTERFACE)) == 0
                && ((flags & ACC_INTERFACE) == 0 || (flags & ACC_ABSTRACT) != 0)
                && (flags & (ACC_FINAL | ACC_ABSTRACT)) != (ACC_FINAL | ACC_ABSTRACT);
    }
}
