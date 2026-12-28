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

    // 泛型接口只接受逐个转发形参的单父边, 不允许通过实参特化把两个重载变成同一签名.
    private DexGenericSignature.Parent projection(String owner, DexWorkspace workspace, DexClassLayout layout) {
        require(Modifier.isInterface(layout.flags()) && layout.contracts().size() == 1 && layout.methods().isEmpty());
        String contract = layout.contracts().getFirst();
        require(!owner.equals(contract));
        workspace.verifyPackageRoot(contract, owner);
        var base = workspace.definition(contract).orElseThrow(IllegalArgumentException::new).layout();
        require(Modifier.isInterface(base.flags()) && base.contracts().isEmpty() && base.header().member() == null
                && DexHierarchy.visibleType(contract, owner, base.flags()));
        var names = DexGenericSignature.classVariables(base.header().signature());
        var parent = DexGenericSignature.parent(signature, contract, name -> name.equals(contract) ? names.size() : -1,
                name -> workspace.verifySignatureType(name, owner), true);
        require(parent.source().equals(DexTypes.sourceName(contract) + "<" + String.join(", ", parent.variables()) + ">"));
        for (var method : base.methods()) {
            abstractMethod(contract, workspace, method, names);
        }
        return parent;
    }

    // 已校验的类变量和方法声明使用同一作用域.
    record Declaration(String source, List<String> variables) {}

    // 类型变量只接受解析器已证明的无界形参, 不把参数化父边降级为原始类型.
    Declaration declaration(String owner, DexWorkspace workspace, DexClassLayout layout) {
        boolean iface = Modifier.isInterface(layout.flags());
        boolean derived = !layout.parent().equals("java/lang/Object");
        require(!derived || signature.isEmpty());
        var edge = !signature.isEmpty() && !layout.contracts().isEmpty() ? projection(owner, workspace, layout) : null;
        var variables = edge == null ? DexGenericSignature.classVariables(signature) : edge.variables();
        Map<String, DexClassLayout.Method> inherited = derived ? DexClassParent.verify(owner, workspace, layout) : Map.of();
        if (edge == null && !layout.contracts().isEmpty()) {
            DexClassContracts.verify(owner, workspace, layout, inherited);
        }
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
        if (!variables.isEmpty()) {
            text.append('<').append(String.join(", ", variables)).append('>');
        }
        if (derived) {
            text.append(" extends ").append(DexTypes.sourceName(layout.parent()));
        }
        if (!layout.contracts().isEmpty()) {
            text.append(iface ? " extends " : " implements ");
            text.append(edge == null ? String.join(", ", layout.contracts().stream().map(DexTypes::sourceName).toList())
                    : edge.source());
        }
        return new Declaration(text.append(" {\n").toString(), variables);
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
            if (ch == '.' && start < i && (start == 0 || source.charAt(start - 1) != '.')) {
                require(!names.contains(source.substring(start, i)));
            }
            if (!Character.isJavaIdentifierPart(ch)) {
                start = i + 1;
            }
        }
    }

    // 无代码项没有调试参数名. 方法签名必须能逐项擦除回原始原型, 否则拒绝整个声明.
    static String abstractMethod(String owner, DexWorkspace workspace, DexClassLayout.Method method, List<String> variables) {
        DexClassLayout.Method.inheritedKey(method.key());
        var proto = method.proto();
        String raw = method.annotations().signature();
        var signature = raw.isEmpty() ? null : new DexGenericBindings(workspace, owner).parse(raw, proto, variables);
        String name = method.key().substring(0, method.key().indexOf('('));
        var text = new StringBuilder(Modifier.toString(method.flags())).append(' ');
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
            params.add(type + " p" + i);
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
