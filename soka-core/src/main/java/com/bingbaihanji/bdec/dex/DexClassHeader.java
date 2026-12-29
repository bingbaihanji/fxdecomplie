package com.bingbaihanji.bdec.dex;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 类级声明证据. 声明方法不经过指令生成器, 也不产生虚假的首行映射. */
record DexClassHeader(String signature, List<String> members, DexMemberClass member) {
    static final DexClassHeader EMPTY = new DexClassHeader("", List.of(), null);

    // 外围成员表和内部声明会再次交叉核对, 不依赖类名中的分隔符判断静态性.
    boolean capturesOuter() {
        return member != null && !Modifier.isStatic(member.accessFlags());
    }

    /** 已校验的类变量和方法声明使用同一作用域. */
    record Declaration(String source, DexClassVariables scope, Map<String, String> bridges) {}

    // 使用已验证的类形参和上界, 不把参数化父边降级为原始类型.
    Declaration declaration(String owner, DexWorkspace workspace, DexClassLayout layout) {
        if (DexInterfaceDeclaration.annotation(layout.flags())) {
            return DexInterfaceDeclaration.annotationHeader(owner, layout);
        }
        boolean iface = Modifier.isInterface(layout.flags());
        boolean derived = !layout.parent().equals("java/lang/Object");
        var parent = derived ? DexClassParent.verify(owner, workspace, layout) : null;
        var edge = parent == null ? null : parent.projection();
        Map<String, String> bridges = parent == null ? Map.of() : parent.bridges();
        if (!layout.contracts().isEmpty()) {
            if (DexParcelableCreator.matches(layout.contracts(), this)) {
                var creator = DexParcelableCreator.verify(workspace, owner, layout);
                edge = new DexClassProjection(List.of(), creator.type());
                bridges = creator.bridges();
            } else if (signature.isEmpty()) {
                DexClassContracts.verify(owner, workspace, layout, parent == null ? Map.of() : parent.inherited());
            } else {
                edge = DexClassProjection.interfaces(owner, workspace, layout);
            }
        }
        var scope = edge == null ? DexClassVariables.parse(signature) : DexClassVariables.unbounded(edge.variables());
        var text = new StringBuilder();
        int split = owner.lastIndexOf('/');
        if (split >= 0 && member == null) {
            text.append("package ").append(owner.substring(0, split).replace('/', '.')).append(";\n\n");
        }
        int flags = member == null ? layout.flags() : member.accessFlags();
        if (iface) {
            flags &= ~(Modifier.INTERFACE | Modifier.ABSTRACT);
        }
        if (flags != 0) {
            text.append(Modifier.toString(flags)).append(' ');
        }
        text.append(iface ? "interface " : "class ");
        text.append(member == null ? owner.substring(split + 1) : member.simpleName());
        text.append(scope.prefix());
        if (derived) {
            text.append(" extends ").append(edge == null ? workspace.type("L" + layout.parent() + ";", owner) : edge.source());
        }
        if (!layout.contracts().isEmpty()) {
            text.append(iface ? " extends " : " implements ");
            // 私有兄弟接口的可见性和限定名必须从已核验的外围链取得, 不直接替换二进制名中的分隔符.
            text.append(edge == null ? String.join(", ", layout.contracts().stream()
                    .map(name -> workspace.type("L" + name + ";", owner)).toList()) : edge.source());
        }
        return new Declaration(text.append(" {\n").toString(), scope, bridges);
    }

    // 完整正文才包含静态访问, 字段和成员方法使用的全部限定名. 只作否决检查, 不猜测替代名称.
    void verifyScope(StringBuilder source, List<String> variables) {
        if (members.isEmpty() && variables.isEmpty()) {
            return;
        }
        var names = new HashSet<>(variables);
        for (String nested : members) {
            names.add(nested.substring(nested.lastIndexOf('$') + 1));
        }
        int start = source.indexOf("package ") == 0 ? source.indexOf("\n") + 1 : 0;
        char quote = 0;
        for (int i = start; i < source.length(); i++) {
            char ch = source.charAt(i);
            if (quote != 0) {
                if (ch == '\\') {
                    i++;
                } else if (ch == quote) {
                    quote = 0;
                    start = i + 1;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
            }
            // T... 是可变参数声明, 第一个点不是限定名分隔符.
            if (ch == '.' && start < i && (start == 0 || source.charAt(start - 1) != '.')
                    && i + 1 < source.length() && Character.isJavaIdentifierStart(source.charAt(i + 1))) {
                require(!names.contains(source.substring(start, i)));
            }
            if (!Character.isJavaIdentifierPart(ch)) {
                start = i + 1;
            }
        }
    }

    // 无代码项没有调试参数名. 方法签名必须能逐项擦除回原始原型, 否则拒绝整个声明.
    static String abstractMethod(String owner, DexWorkspace workspace, DexClassLayout.Method method,
                                 DexClassVariables scope) {
        var variables = scope.names();
        DexClassLayout.Method.inheritedKey(method.key());
        var proto = method.proto();
        String raw = method.annotations().signature();
        var signature = raw.isEmpty() ? null : new DexGenericBindings(workspace, owner).parse(raw, proto, scope);
        String name = method.key().substring(0, method.key().indexOf('('));
        DexMethodFlags.validateVarargs(method.flags(), proto);
        String modifiers = Modifier.toString(method.flags() & Modifier.methodModifiers());
        var text = new StringBuilder(modifiers).append(' ');
        if (signature != null && !signature.prefix().isEmpty()) {
            text.append(signature.prefix()).append(' ');
        }
        String result = signature == null ? type(proto.returnType().descriptorString(), owner, workspace, variables)
                : signature.result();
        text.append(result).append(' ').append(name).append('(');
        var params = new ArrayList<String>();
        for (int i = 0; i < proto.parameterCount(); i++) {
            String type = signature == null ? type(proto.parameterType(i).descriptorString(), owner, workspace, variables)
                    : signature.parameters().get(i);
            params.add(DexMethodFlags.parameterType(method.flags(), proto, i, type) + " p" + i);
        }
        text.append(String.join(", ", params)).append(')');
        var exceptions = new ArrayList<String>();
        for (String exception : method.annotations().exceptions()) {
            require(workspace.accepts("L" + exception + ";", "Ljava/lang/Throwable;"));
            exceptions.add(type("L" + exception + ";", owner, workspace, variables));
        }
        if (!exceptions.isEmpty()) {
            text.append(" throws ").append(String.join(", ", exceptions));
        }
        return text.toString();
    }

    // 即使没有方法签名注解, 类变量也不能遮蔽返回类型或形参的限定名.
    private static String type(String descriptor, String owner, DexWorkspace workspace, List<String> variables) {
        String source = workspace.type(descriptor, owner);
        require(!variables.contains(source.split("[.\\[]", 2)[0]));
        return source;
    }
}
