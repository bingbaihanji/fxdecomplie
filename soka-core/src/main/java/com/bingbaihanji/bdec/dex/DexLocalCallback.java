package com.bingbaihanji.bdec.dex;

import java.lang.reflect.Modifier;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 本地匿名回调的声明证明. 不从匿名类的公开方法反推缺失的接口或泛型实参. */
final class DexLocalCallback {
    private DexLocalCallback() {
        throw new AssertionError();
    }

    // DEX 先列直接方法, 再列虚方法. 唯一实现必须与接口的完整原型吻合, 不接受擦除桥或辅助方法.
    static void verify(DexWorkspace workspace, DexDefinitionIndex definitions, String caller,
                       String contract, DexHierarchy.Node implementation) {
        require(implementation.methods().size() == 2 && !workspace.libraryContains(contract)
                && !workspace.libraryContains(caller)
                && !contract.startsWith("java/") && !contract.startsWith("android/")
                && definitions.definition("java/lang/Object").isEmpty());
        var init = implementation.methods().getFirst();
        var override = implementation.methods().getLast();
        require(init.accessFlags() == DexMemberFlags.ACC_CONSTRUCTOR && init.name().equals("<init>")
                && override.accessFlags() == Modifier.PUBLIC);
        String key = override.name() + override.descriptor();
        verifyContract(workspace, caller, contract, key);
        var def = definitions.definition(init.owner()).orElseThrow(IllegalArgumentException::new);
        require(def.reader().classSignature(def.entry()).isEmpty());
        verifyEnclosing(definitions, caller, def, init.owner());
        verifyCaptures(workspace, caller, def, init, implementation.fields().size());
        var body = def.read(override.owner(), key).orElseThrow(IllegalArgumentException::new);
        require(body.signature().isEmpty() && body.exceptions().isEmpty());
        verifyCalls(workspace, definitions, override.owner(), body);
    }

    // 外围声明必须唯一, 泛型方法的捕获不能只按擦除类型还原.
    private static void verifyEnclosing(DexDefinitionIndex definitions, String caller,
                                        DexCodeReader.Definition def, String owner) {
        var enclosing = def.enclosingMethod(owner).orElseThrow(IllegalArgumentException::new);
        require(caller.equals(enclosing.owner()));
        var parent = definitions.definition(caller).orElseThrow(IllegalArgumentException::new);
        var metadata = definitions.metadata(caller);
        var matches = metadata.node().methods().stream().filter(m -> m.name().equals(enclosing.name())
                && m.descriptor().equals(enclosing.descriptor())).toList();
        require(matches.size() == 1 && parent.reader().methodAnnotations(parent.entry(), metadata,
                matches.getFirst()).signature().isEmpty());
    }

    private static void verifyCaptures(DexWorkspace workspace, String caller, DexCodeReader.Definition def,
                                       DexCode.Method init, int count) {
        // 捕获顺序、槽位、实际外围实例和构造器指令仍在每个创建点由 DexAnonymous 验证.
        require(count > 0 && count < 16);
        var constructor = def.read(init.owner(), init.name() + init.descriptor())
                .orElseThrow(IllegalArgumentException::new);
        require(constructor.fieldRefs().size() == count);
        for (int index : constructor.fieldRefs().keySet()) {
            require(!def.hasFieldSignature(index, count));
            var field = constructor.fieldRefs().get(index);
            if (field.name().startsWith("val$")) {
                verifyReference(workspace, caller, field.descriptor());
            }
        }
    }

    // 接口必须直接声明唯一的无异常契约, 不合并父接口、默认方法或 Object 方法.
    private static void verifyContract(DexWorkspace workspace, String caller, String contract, String key) {
        var api = workspace.analysis(contract).layout;
        var header = api.header();
        require((api.flags() & ~Modifier.PUBLIC) == (Modifier.INTERFACE | Modifier.ABSTRACT)
                && api.contracts().isEmpty() && api.methods().size() == 1
                && header.signature().isEmpty() && header.members().isEmpty()
                && DexHierarchy.visibleType(contract, caller, api.flags()));
        var member = header.member();
        require(member == null ? !contract.contains("$") : member.matches(contract, api.flags())
                && member.accessFlags() == (api.flags() | Modifier.STATIC));
        workspace.verifyPackageRoot(contract, caller);
        workspace.type("L" + contract + ";", caller);
        var method = api.methods().getFirst();
        require(method.flags() == (Modifier.PUBLIC | Modifier.ABSTRACT) && method.offset() == 0
                && method.annotations().equals(DexAnnotationReader.Annotations.EMPTY)
                && method.key().equals(key) && (key.endsWith(")Z") || key.endsWith(")V")));
        DexClassLayout.Method.inheritedKey(key);
        for (var parameter : method.proto().parameterList()) {
            verifyReference(workspace, caller, parameter.descriptorString());
        }
    }

    // 重写形参和捕获局部量都须在创建点可写出. 不从擦除的本地泛型类猜测类型实参.
    private static void verifyReference(DexWorkspace workspace, String caller, String descriptor) {
        int start = descriptor.lastIndexOf('[') + 1;
        if (descriptor.charAt(start) != 'L') {
            return;
        }
        String name = descriptor.substring(start + 1, descriptor.length() - 1);
        workspace.verifyPackageRoot(name, caller);
        workspace.verifySignatureType(name, caller);
        workspace.type(descriptor, caller);
        workspace.definition(name).ifPresent(def -> require(!workspace.libraryContains(name)
                && !def.reader().classSignature(def.entry()).startsWith("<")));
    }

    // 本地调用按实际声明查异常表, 不把缺少 throws 的回调当作调用安全的证据.
    // 按调用指令选择静态或实例分派, 库异常和访问器的私有目标仍由回调体独立解码验证.
    private static void verifyCalls(DexWorkspace workspace, DexDefinitionIndex definitions, String owner, DexCode body) {
        var hierarchy = new DexHierarchy(workspace::node);
        short[] words = body.units();
        for (var node : DexExceptionGraph.readForPreview(body).nodes()) {
            int op = words[node.pc()] & 255;
            if (DexInvokeDecoder.typedWidth(op) == 0) {
                continue;
            }
            var target = body.methods().get(Short.toUnsignedInt(words[node.pc() + 1]));
            require(target != null);
            if (DexNestAccessor.matches(target.name())) {
                continue;
            }
            if (definitions.definition(target.owner()).isEmpty()) {
                require(workspace.libraryContains(target.owner()));
                continue;
            }
            boolean stat = op == 0x71 || op == 0x77;
            var method = hierarchy.method(target.owner(), target.name(), target.descriptor(), owner, stat)
                    .orElseThrow(IllegalArgumentException::new);
            var local = definitions.definition(method.owner());
            if (local.isPresent()) {
                var def = local.get();
                var metadata = definitions.metadata(method.owner());
                require(def.reader().methodAnnotations(def.entry(), metadata, method).exceptions().isEmpty());
            } else {
                require(workspace.libraryContains(method.owner()));
            }
        }
    }
}
