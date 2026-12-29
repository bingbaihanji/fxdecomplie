package com.bingbaihanji.bdec.dex;

import java.lang.constant.ClassDesc;

/** 将受控的 DEX 泛型字段签名还原为全限定 Java 声明类型. */
final class DexFieldSignature {
    // 字段解析不共享可变状态.
    private DexFieldSignature() {
        throw new AssertionError();
    }

    /** 签名不受支持或擦除与字段描述符不符时抛出 IllegalArgumentException. */
    static String parse(String signature, String descriptor) {
        return parse(signature, descriptor, DexClassVariables.EMPTY);
    }

    /** 只有实例字段能引用类变量, 静态字段继续使用无作用域入口. */
    static String parse(String signature, String descriptor, DexClassVariables scope) {
        if (descriptor == null || !descriptor.startsWith("L") && !descriptor.startsWith("[L")) {
            throw new IllegalArgumentException();
        }
        return DexGenericSignature.field(signature, ClassDesc.ofDescriptor(descriptor), scope);
    }
}
