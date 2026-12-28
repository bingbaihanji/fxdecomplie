package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_ABSTRACT;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_FINAL;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_INTERFACE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PUBLIC;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_STATIC;

import java.util.Optional;

/** 当前类的 InnerClass 声明. 仅在 EnclosingClass 与二进制名相互印证时使用源码限定名. */
record DexMemberClass(int accessFlags, String simpleName) {
    // static 仅出现在成员注解中. 成员接口必须同时具有接口和抽象标志.
    Optional<String> sourceName(String owner, int classFlags, String enclosing) {
        if ((classFlags & ACC_PUBLIC) == 0 || (classFlags & ~(ACC_PUBLIC | ACC_FINAL | ACC_ABSTRACT | ACC_INTERFACE)) != 0
                || (classFlags & ACC_INTERFACE) != 0 && (classFlags & ACC_ABSTRACT) == 0
                || (classFlags & (ACC_FINAL | ACC_ABSTRACT)) == (ACC_FINAL | ACC_ABSTRACT)
                || accessFlags != (classFlags | ACC_STATIC)) {
            return Optional.empty();
        }
        String outerName = enclosing.substring(enclosing.lastIndexOf('/') + 1);
        if (!DexTypes.validOwner(enclosing) || enclosing.contains("$") || simpleName.contains("$") || simpleName.equals(outerName)
                || !DexTypes.validName(simpleName) || !DexTypes.validOwner(simpleName)
                || !owner.equals(enclosing + "$" + simpleName)) {
            return Optional.empty();
        }
        return Optional.of(enclosing.replace('/', '.') + "." + simpleName);
    }
}
