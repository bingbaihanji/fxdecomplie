package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.constant.ClassDesc;
import java.util.HashMap;
import java.util.function.ToIntFunction;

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
        return parse(signature, descriptor, scope, owner -> -1);
    }

    // 与单方法入口共享擦除和语法校验, 只扩展实参的元数证据.
    static String parse(String signature, String descriptor, DexClassVariables scope,
                        ToIntFunction<String> customArity) {
        if (descriptor == null || !descriptor.startsWith("L") && !descriptor.startsWith("[L")) {
            throw new IllegalArgumentException();
        }
        return DexGenericSignature.field(signature, ClassDesc.ofDescriptor(descriptor), scope, customArity);
    }

    /** 解析策略随声明所在的工作区传入. 无工作区时不能猜测成员类型的源码名. */
    @FunctionalInterface
    interface Resolver {
        String parse(String signature, String descriptor, DexClassVariables scope);
    }

    static Resolver forClass(DexWorkspace workspace, String owner) {
        var arities = localArguments(workspace, owner);
        return (signature, descriptor, scope) -> DexParcelableCreator.DESCRIPTOR.equals(descriptor)
                ? DexParcelableCreator.field(workspace, owner, signature)
                : parse(signature, descriptor, scope, arities);
    }

    // 缓存仅属于当前声明类, 不能跨包复用可见性结论.
    static ToIntFunction<String> localArguments(DexWorkspace workspace, String caller) {
        var arities = new HashMap<String, Integer>();
        return owner -> arities.computeIfAbsent(owner, name -> localArity(workspace, caller, name));
    }

    // 只认工作区唯一的顶层定义. 类签名非空时只接受直接继承 Object 的无界声明.
    private static int localArity(DexWorkspace workspace, String caller, String owner) {
        require(!workspace.libraryContains(owner));
        var type = workspace.metadata(owner).node();
        require(DexMemberClass.validClassFlags(type.flags()) && type.parent() != null && !owner.equals(type.parent()));
        workspace.verifySignatureType(owner, caller);
        workspace.verifyPackageRoot(owner, caller);
        String signature = workspace.classSignature(owner);
        require(signature.isEmpty() || workspace.genericParent(owner).equals("java/lang/Object"));
        return DexGenericSignature.classVariables(signature).size();
    }

    // 两个参数化字段之间的直接赋值必须保留相同实参, 不能只比较擦除描述符.
    static String assignment(DexWorkspace workspace, String owner, DexCode.Field field, DexTypedRegisters slots,
                             int slot, boolean constructor, boolean classInitializer) {
        String source = slots.generic(slot);
        // 对变量字段不能把擦除类型的任意值写回 T, 即使上界恰为 Object.
        if (!field.sourceType().isEmpty() && (constructor || !field.sourceType().contains("."))) {
            require(field.sourceType().equals(source));
        }
        require(source.isEmpty() || field.sourceType().isEmpty() || field.sourceType().equals(source));
        if (!field.sourceType().isEmpty() && field.descriptor().equals(DexParcelableCreator.DESCRIPTOR)) {
            require(classInitializer && field.isStatic() && field.isFinal() && source.isEmpty());
            String actual = slots.descriptor(slot);
            DexParcelableCreator.verifyAssignment(workspace, owner, actual);
            return slots.read(slot, actual);
        }
        return workspace.argument(slots, slot, field.descriptor(), owner);
    }
}
