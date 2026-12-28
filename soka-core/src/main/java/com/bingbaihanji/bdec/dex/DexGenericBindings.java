package com.bingbaihanji.bdec.dex;

import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 依据工作区声明求解泛型调用. 每次调用独立绑定类型变量, 不跨方法共享同名变量. */
final class DexGenericBindings {
    private final DexWorkspace workspace;
    private final String caller;
    private final Map<String, List<String>> classes = new HashMap<>();
    private final Map<String, DexGenericSignature.Parent> parents = new HashMap<>();
    private final HashSet<String> resolving = new HashSet<>();
    private int budget = 65_536;

    // 生命周期限制为一次方法预览, 不缓存工作区之外的推测类型.
    DexGenericBindings(DexWorkspace workspace, String caller) {
        this.workspace = workspace;
        this.caller = caller;
    }

    // 只在实际出现自定义参数化类时解析其声明. 平台类继续由已核准的签名表处理.
    DexGenericSignature parse(String signature, MethodTypeDesc proto, List<String> variables) {
        return DexGenericSignature.parse(signature, proto, variables, name -> variables(name).size(),
                name -> workspace.verifySignatureType(name, caller));
    }

    // 类变量按声明顺序对应接收者实参. 未提供声明的类没有可推断的泛型元数.
    List<String> variables(String owner) {
        var known = classes.get(owner);
        if (known != null) {
            return known;
        }
        require(resolving.size() < 16 && resolving.add(owner));
        try {
            String signature = workspace.classSignature(owner);
            require((budget -= signature.length() + 1) >= 0);
            List<String> names;
            if (signature.isEmpty() || workspace.genericParent(owner).equals("java/lang/Object")) {
                names = DexGenericSignature.classVariables(signature);
            } else {
                var parent = DexGenericSignature.parent(signature, workspace.genericParent(owner),
                        name -> variables(name).size(), name -> workspace.verifySignatureType(name, caller),
                        workspace.genericInterface(owner));
                parents.put(owner, parent);
                names = parent.variables();
            }
            classes.put(owner, names);
            return names;
        } finally {
            resolving.remove(owner);
        }
    }

    // 每条继承边都重新绑定形参, 子类和父类即使使用同名变量也不共享作用域.
    private List<String> project(String receiver, String owner, String declaring) {
        var actual = DexGenericCalls.parameters(receiver, 0);
        for (int depth = 0; depth < 16; depth++) {
            var names = variables(owner);
            require(names.size() == actual.size());
            if (owner.equals(declaring)) {
                return actual;
            }
            var edge = parents.get(owner);
            require(edge != null);
            var local = new HashMap<String, String>();
            for (int i = 0; i < names.size(); i++) {
                local.put(names.get(i), actual.get(i));
            }
            var next = new ArrayList<String>();
            for (String argument : DexGenericCalls.parameters(edge.source(), 0)) {
                // 未知捕获只允许整项转发, 不把 List<CAP> 擅自改成 List<? extends ...>.
                String value = substitute(local, argument, 0);
                require(!value.contains("?") || local.containsKey(argument));
                require((budget -= value.length()) >= 0);
                next.add(value);
            }
            actual = next;
            owner = workspace.genericParent(owner);
        }
        throw new IllegalArgumentException();
    }

    // DEX 的 invoke-kind 和访问权限先由声明解析器核准. 不能利用返回上下文猜测未绑定的实参.
    String infer(DexCode.Method target, int op, String receiver, List<String> arguments) {
        require((receiver == null) == (op == 0x71 || op == 0x77));
        require(receiver == null || !receiver.endsWith("[]"));
        String owner = receiver == null ? null : receiver.split("<", 2)[0].replace('.', '/');
        var resolved = workspace.genericTarget(target, caller, op, owner, arguments);
        List<String> variables = receiver == null ? List.of() : variables(resolved.owner());
        var declaration = parse(resolved.signature(), MethodTypeDesc.ofDescriptor(target.descriptor()), variables);
        require(declaration.parameters().size() == arguments.size() && !declaration.prefix().contains(" & "));
        var bindings = new HashMap<String, String>();
        if (receiver != null) {
            var actual = project(receiver, owner, resolved.owner());
            for (int i = 0; i < actual.size(); i++) {
                String argument = actual.get(i);
                if (argument.startsWith("?")) {
                    // 捕获仅可投影为直接读取的上界, 不能把未知捕获作为可写类型或嵌套实参.
                    require(arguments.isEmpty() && declaration.result().equals(variables.get(i)));
                    argument = DexGenericCalls.readable(argument);
                }
                bindings.put(variables.get(i), argument);
            }
        }
        for (int i = 0; i < arguments.size(); i++) {
            match(declaration, declaration.parameters().get(i), arguments.get(i), bindings, 0);
        }
        for (var bound : declaration.bounds().entrySet()) {
            String actual = bindings.get(bound.getKey());
            require(actual != null);
            if (!bound.getValue().equals("Ljava/lang/Object;")) {
                // 仅接受已证明的具体 Number 子类型, 不用类型变量的拼写猜测其上界.
                require(bound.getValue().equals("Ljava/lang/Number;") && actual.contains(".")
                        && workspace.accepts("L" + actual.replace('.', '/') + ";", bound.getValue()));
            }
        }
        return substitute(bindings, declaration.result(), 0);
    }

    // 不变参数精确匹配. 例如 List<T> 对应 List<String>, 但绝不把 List<Object> 当作 List<String>.
    private void match(DexGenericSignature declaration, String formal, String actual,
                       Map<String, String> bindings, int depth) {
        require(depth <= 16 && --budget >= 0 && !actual.contains("?") && !formal.contains("?"));
        if (declaration.bounds().containsKey(formal)) {
            DexGenericCalls.parameters(actual, 0);
            String prior = bindings.putIfAbsent(formal, actual);
            require(prior == null || prior.equals(actual));
            return;
        }
        if (formal.endsWith("[]")) {
            require(actual.endsWith("[]"));
            match(declaration, formal.substring(0, formal.length() - 2), actual.substring(0, actual.length() - 2),
                    bindings, depth + 1);
            return;
        }
        int open = formal.indexOf('<');
        if (open < 0) {
            require(formal.equals(actual));
            return;
        }
        require(actual.startsWith(formal.substring(0, open + 1)) && actual.endsWith(">"));
        var expected = DexGenericCalls.parameters(formal, 0);
        var provided = DexGenericCalls.parameters(actual, 0);
        require(expected.size() == provided.size());
        for (int i = 0; i < expected.size(); i++) {
            match(declaration, expected.get(i), provided.get(i), bindings, depth + 1);
        }
    }

    // 只替换完整类型节点, 不在类名或包名中按字符替换变量. 每层限制实际展开量.
    private String substitute(Map<String, String> bindings, String type, int depth) {
        require(depth <= 16 && --budget >= 0 && !type.contains("?"));
        if (bindings.containsKey(type)) {
            return bindings.get(type);
        }
        if (type.endsWith("[]")) {
            return substitute(bindings, type.substring(0, type.length() - 2), depth + 1) + "[]";
        }
        int open = type.indexOf('<');
        if (open < 0) {
            return type;
        }
        var source = new StringBuilder(type.substring(0, open + 1));
        for (String child : DexGenericCalls.parameters(type, 0)) {
            if (source.length() > open + 1) {
                source.append(", ");
            }
            source.append(substitute(bindings, child, depth + 1));
            require(source.length() < 8192);
        }
        return source.append('>').toString();
    }
}
