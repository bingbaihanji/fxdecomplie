package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_SYNTHETIC;
import static com.bingbaihanji.bdec.dex.DexChecks.require;

import com.bingbaihanji.bdec.dex.DexDiagnostic.Reason;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

/** 方法声明和输入槽绑定的结果. 参数命名与循环局部变量共用同一组保留名. */
record DexTypedHeader(String source, String result, DexGenericSignature signature, DexGenericBindings bindings,
                      DexLoopShape loop, Set<String> reserved, boolean capturesOuter) {
    // 按原型绑定接收者和参数, 隐藏外部实例槽但保留其在调试参数表中的位置.
    static DexTypedHeader bind(DexCode code, String owner, String name, MethodTypeDesc proto, short[] words,
                               DexWorkspace workspace, DexTypedRegisters slots, DexDiagnostic.Progress progress) {
        boolean init = name.equals("<init>");
        boolean clinit = name.equals("<clinit>");
        require(!clinit || proto.descriptorString().equals("()V") && Modifier.isStatic(code.accessFlags())
                && code.exceptions().isEmpty());
        int slot = code.registers() - code.inputs();
        int flags = code.accessFlags();
        DexMethodFlags.validateVarargs(flags, proto);
        if (!Modifier.isStatic(flags)) {
            slots.put(slot++, "L" + owner + ";", "this");
        }
        String result = proto.returnType().descriptorString();
        DexGenericSignature signature = null;
        var bindings = code.signature().isEmpty() ? null : new DexGenericBindings(workspace, owner);
        if (bindings != null) {
            var variables = Modifier.isStatic(flags) ? java.util.List.<String>of() : bindings.variables(owner);
            signature = bindings.parse(code.signature(), proto, variables);
        }
        require(signature == null || !clinit && code.handlers().isEmpty());
        if (init && signature != null) {
            // 泛型形参仅从声明类导入. 不混用构造器自有变量或被合成外围参数偏移的签名.
            require(signature.prefix().isEmpty() && (words[0] & 255) != 0x5b);
        }
        var params = new ArrayList<String>();
        // 调试名不能隐藏生成的临时变量或静态调用限定名, 有冲突时整组回退.
        var debug = code.parameterNames();
        var roots = new HashSet<String>();
        code.methods().values().forEach(m -> roots.add(m.owner().split("/", 2)[0]));
        code.fieldRefs().values().forEach(field -> roots.add(field.owner().split("/", 2)[0]));
        // 泛型形参也可能遮蔽静态调用的首段, 此时换用调试参数名无法消除歧义.
        require(signature == null || java.util.Collections.disjoint(roots, signature.bounds().keySet()));
        var loop = init || clinit || !code.handlers().isEmpty() ? DexLoopShape.NONE
                : DexLoopShape.detect(words, proto.descriptorString());
        roots.addAll(loop.reserved());
        if (!code.handlers().isEmpty()) {
            require(!clinit);
            roots.add("caught");
        }
        // 匿名体的静态限定名不在外围方法的引用表中. 内联时避免调试形参名遮蔽其包名.
        boolean anonymous = code.types().values().stream().anyMatch(t -> DexWorkspace.anonymousCandidate(t, owner));
        if (anonymous || workspace.inCallback()) {
            // 外围局部变量在回调内部仍然可见. 不能让生成的捕获名遮蔽静态访问的包名首段.
            require(roots.stream().noneMatch(DexCaptureScope::reserved));
        }
        if (workspace.inCallback()) {
            require(debug.stream().noneMatch(DexCaptureScope::reserved));
        }
        boolean named = !anonymous && debug.size() == proto.parameterCount() && debug.stream()
                .noneMatch(n -> n.matches("value[0-9]+") || roots.contains(n));
        boolean capturesOuter = init && (words[0] & 255) == 0x5b;
        if (capturesOuter) {
            require(proto.parameterCount() > 0);
            workspace.verifyOuterCapture(owner, code, proto.parameterType(0).descriptorString());
            slot++;
        }
        for (int i = capturesOuter ? 1 : 0; i < proto.parameterCount(); i++) {
            var arg = proto.parameterType(i);
            String descriptor = arg.descriptorString();
            String param = named ? debug.get(i) : "p" + params.size();
            String sourceType = signature == null ? workspace.type(descriptor, owner) : signature.parameters().get(i);
            roots.add(param);
            params.add(DexMethodFlags.parameterType(flags, proto, i, sourceType) + " " + param);
            slots.put(slot, descriptor, param, init && signature != null ? sourceType : "");
            slot += DexTypedRegisters.width(descriptor);
        }
        require(slot == code.registers());
        var text = new StringBuilder();
        String modifiers = Modifier.toString(flags & Modifier.methodModifiers());
        if (!modifiers.isEmpty()) {
            text.append(modifiers).append(' ');
        }
        if (!clinit) {
            if (init) {
                require(DexConstructorPairs.validFlags(flags) && (flags & ACC_SYNTHETIC) == 0);
                progress.stage = Reason.NESTED_CONSTRUCTOR;
                text.append(workspace.constructorName(owner, capturesOuter));
                progress.stage = Reason.SIGNATURE;
            } else {
                if (signature != null && !signature.prefix().isEmpty()) {
                    text.append(signature.prefix()).append(' ');
                }
                text.append(signature == null ? workspace.type(result, owner) : signature.result())
                        .append(' ').append(name);
            }
            text.append('(').append(String.join(", ", params)).append(") ");
            if (!code.exceptions().isEmpty()) {
                var exceptions = code.exceptions().stream().map(t -> workspace.type("L" + t + ";")).toList();
                text.append("throws ").append(String.join(", ", exceptions)).append(' ');
            }
        }
        text.append("{\n");
        return new DexTypedHeader(text.toString(), result, signature, bindings, loop, Set.copyOf(roots), capturesOuter);
    }
}
