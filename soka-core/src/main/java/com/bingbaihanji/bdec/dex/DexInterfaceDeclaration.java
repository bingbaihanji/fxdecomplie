package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_ANNOTATION;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_VARARGS;
import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;

/** 接口实现与注解元素采用不同的声明规则, 不把普通抽象接口推断为注解. */
final class DexInterfaceDeclaration {
    // 不保存跨类状态.
    private DexInterfaceDeclaration() {
        throw new AssertionError();
    }

    // 含默认方法的多父接口还需要独立证明分派冲突, 暂不进行推断.
    static void verifyBody(int access, List<String> contracts) {
        require(contracts.isEmpty() && Modifier.isPublic(access));
        require((access & ~(Modifier.PUBLIC | Modifier.STATIC | ACC_VARARGS)) == 0);
    }

    // 除可见性外, 声明位须与注解接口完全一致.
    static boolean annotation(int flags) {
        return (flags & ~Modifier.PUBLIC) == (Modifier.INTERFACE | Modifier.ABSTRACT | ACC_ANNOTATION);
    }

    // 只发布无额外元注解及默认值的顶层注解, 避免丢失保留策略和使用范围.
    static DexClassHeader.Declaration annotationHeader(String owner, DexClassLayout layout) {
        require(DexClassHeader.EMPTY.equals(layout.header()) && layout.fields().isEmpty());
        require(layout.contracts().equals(List.of("java/lang/annotation/Annotation")));
        for (var method : layout.methods()) {
            require(method.offset() == 0 && method.flags() == (Modifier.PUBLIC | Modifier.ABSTRACT));
            require(method.proto().parameterCount() == 0 && method.annotations().signature().isEmpty()
                    && method.annotations().exceptions().isEmpty() && !method.key().startsWith("annotationType("));
            String type = method.proto().returnType().descriptorString();
            String element = type.startsWith("[") ? type.substring(1) : type;
            require(element.equals("Ljava/lang/String;") || element.length() == 1 && "ZBSCIJFD".contains(element));
        }
        int split = owner.lastIndexOf('/');
        String pkg = split < 0 ? "" : "package " + owner.substring(0, split).replace('/', '.') + ";\n\n";
        String access = Modifier.isPublic(layout.flags()) ? "public " : "";
        String text = pkg + access + "@interface " + owner.substring(split + 1) + " {\n";
        return new DexClassHeader.Declaration(text, DexClassVariables.EMPTY, Map.of());
    }
}
