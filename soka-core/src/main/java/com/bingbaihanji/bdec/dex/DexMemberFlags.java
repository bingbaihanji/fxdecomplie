package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

/** DEX 声明表和指令引用共用的成员标志. 源码修饰符及同步语义另由 DexMethodFlags 校验. */
final class DexMemberFlags {
    static final int VISIBILITY = AccessFlags.ACC_PUBLIC | AccessFlags.ACC_PRIVATE
            | AccessFlags.ACC_PROTECTED;
    // DEX 特有的构造器和同步声明标记.
    static final int ACC_CONSTRUCTOR = 0x10000;
    static final int ACC_DECLARED_SYNCHRONIZED = 0x20000;
    static final int DIRECT_FLAGS = AccessFlags.ACC_STATIC | AccessFlags.ACC_PRIVATE | ACC_CONSTRUCTOR;
    static final int NO_CODE = AccessFlags.ACC_NATIVE | AccessFlags.ACC_ABSTRACT;
    // 普通方法不包含构造器标记.
    private static final int METHOD_FLAGS = VISIBILITY | AccessFlags.ACC_STATIC | AccessFlags.ACC_FINAL
            | AccessFlags.ACC_SYNCHRONIZED | AccessFlags.ACC_BRIDGE | AccessFlags.ACC_VARARGS | NO_CODE
            | AccessFlags.ACC_STRICT | AccessFlags.ACC_SYNTHETIC | ACC_DECLARED_SYNCHRONIZED;

    // 声明检查不需要持有读取器或工作区.
    private DexMemberFlags() {
        throw new AssertionError();
    }

    // 普通声明不能混用访问级别, 抽象方法不能带实现或直接分派标记.
    static boolean validMethodFlags(int flags) {
        int incompatible = DIRECT_FLAGS | AccessFlags.ACC_NATIVE | AccessFlags.ACC_FINAL | AccessFlags.ACC_STRICT
                | AccessFlags.ACC_SYNCHRONIZED | ACC_DECLARED_SYNCHRONIZED;
        return (flags & ~METHOD_FLAGS) == 0 && Integer.bitCount(flags & VISIBILITY) <= 1
                && ((flags & AccessFlags.ACC_ABSTRACT) == 0 || (flags & incompatible) == 0);
    }

    // 本类普通方法的调用方式由声明唯一确定, private static 仍然使用 invoke-static.
    static int dispatch(int flags, boolean isInterface) {
        if ((flags & AccessFlags.ACC_STATIC) != 0) {
            return 0x71;
        }
        if ((flags & AccessFlags.ACC_PRIVATE) != 0) {
            return 0x70;
        }
        return isInterface ? 0x72 : 0x6e;
    }
}
