package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_BRIDGE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_SYNTHETIC;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_VARARGS;
import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;

/** 校验 DEX 方法标志, 仅将有指令证据的同步声明转换为 Java 方法修饰符. */
final class DexMethodFlags {
    // 互斥的可见性位.
    private static final int VISIBILITY = Modifier.PUBLIC | Modifier.PRIVATE | Modifier.PROTECTED;
    // 有代码的普通方法不接受仅用于原生方法的同步位.
    private static final int SUPPORTED = VISIBILITY | Modifier.STATIC | Modifier.FINAL | ACC_VARARGS
            | DexMemberFlags.ACC_DECLARED_SYNCHRONIZED;

    // 禁止实例化.
    private DexMethodFlags() {
        throw new AssertionError();
    }

    // 已经证明的嵌套访问器由前端单独处理, 其余桥接和合成方法不能冒充普通声明.
    static void validate(int flags, String name, String descriptor) {
        require((flags & (ACC_BRIDGE | ACC_SYNTHETIC)) == 0 && Integer.bitCount(flags & VISIBILITY) <= 1);
        if (name.equals("<clinit>")) {
            require(flags == (DexMemberFlags.ACC_CONSTRUCTOR | Modifier.STATIC) && descriptor.equals("()V"));
        } else if (name.equals("<init>")) {
            require(DexConstructorPairs.validFlags(flags) && descriptor.endsWith(")V"));
        } else {
            require((flags & ~SUPPORTED) == 0);
        }
        if ((flags & ACC_VARARGS) != 0) {
            validateVarargs(flags, MethodTypeDesc.ofDescriptor(descriptor));
        }
    }

    // 零参数和非数组末参数均不能标记为可变参数.
    static void validateVarargs(int flags, MethodTypeDesc proto) {
        if ((flags & ACC_VARARGS) != 0) {
            require(proto.parameterCount() > 0 && proto.parameterType(proto.parameterCount() - 1).isArray());
        }
    }

    // 只处理最后一个形参的最外层维度, 不改变泛型实参或寄存器描述符.
    static String parameterType(int flags, MethodTypeDesc proto, int index, String type) {
        if ((flags & ACC_VARARGS) == 0 || index != proto.parameterCount() - 1) {
            return type;
        }
        require(proto.parameterType(index).isArray() && type.endsWith("[]"));
        return type.substring(0, type.length() - 2) + "...";
    }

    // 不从普通同步块反推声明位.
    static boolean declaredSynchronized(int flags) {
        return (flags & DexMemberFlags.ACC_DECLARED_SYNCHRONIZED) != 0;
    }

    // 声明位只允许尝试还原, 锁身份和两类出口仍由原始指令图证明.
    static DexSynchronizedBody synchronizedBody(DexMethodAnalysis original, String owner, String descriptor,
                                                DexWorkspace workspace) {
        require(declaredSynchronized(original.code.accessFlags()));
        return DexSynchronizedBody.read(original, owner, descriptor, workspace);
    }
}
