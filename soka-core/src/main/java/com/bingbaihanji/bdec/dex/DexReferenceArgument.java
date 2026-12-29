package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 分配后求值的引用表达式根. 只核验来源和构造原型, 寄存器消费与副作用顺序由调用方统一处理. */
record DexReferenceArgument(int width, int dest, String type, String source) {
    // 无参独立工厂由数值链处理. 这里仅选择后继仍有引用字段求值的入口.
    static boolean factoryWithField(short[] words, int pc, int end) {
        int op = words[pc] & 255;
        return (op == 0x71 || op == 0x77) && pc + 6 <= end && (words[pc + 3] & 255) == 0x0c
                && (words[pc + 4] & 255) == 0x54;
    }

    // 类字面量在 new 之后才解析. 仅接受已解析的类和直接使用 Class 或 Class<?> 的构造原型.
    private static DexReferenceArgument classLiteral(DexCode code, short[] words, int pc, int end,
                                                     DexTypedSsa ssa, DexWorkspace workspace, String owner) {
        require(pc + 5 <= end && ((words[pc + 2] & 255) == 0x70 || (words[pc + 2] & 255) == 0x76));
        String name = code.types().get(Short.toUnsignedInt(words[pc + 1]));
        require(DexTypes.validOwner(name) && !name.contains("$")
                && workspace.definition(name).isPresent() != workspace.libraryContains(name));
        workspace.verifySignatureType(name, owner);
        workspace.verifyPackageRoot(name, owner);
        var target = ssa.call(pc + 2).method();
        String key = target.name() + target.descriptor();
        var local = workspace.definition(target.owner());
        if (local.isPresent()) {
            require(!workspace.libraryContains(target.owner()) && local.get().read(target.owner(), key)
                    .orElseThrow(IllegalArgumentException::new).signature().isEmpty());
        } else {
            var library = workspace.libraries();
            require(library.contains(target.owner()));
            String generic = library.methodSignature(target.owner(), key);
            require(generic.isEmpty() || generic.equals(target.descriptor()
                    .replace("Ljava/lang/Class;", "Ljava/lang/Class<*>;")));
        }
        return new DexReferenceArgument(2, Short.toUnsignedInt(words[pc]) >>> 8, "Ljava/lang/Class;",
                workspace.type("L" + name + ";", owner) + ".class");
    }

    // 工厂和随后读取的字段必须按指令顺序消费. SDK 声明排除泛型重推断和隐式重载.
    static DexReferenceArgument read(DexCode code, short[] words, int pc, int end, DexTypedSsa ssa,
                                     DexWorkspace workspace, String owner, DexTypedRegisters slots) {
        if ((words[pc] & 255) == 0x1c) {
            return classLiteral(code, words, pc, end, ssa, workspace, owner);
        }
        require(factoryWithField(words, pc, end));
        DexConstructorPairs.checkPadding(words, pc);
        var call = ssa.call(pc);
        var method = call.method();
        require(call.result().startsWith("L") && ssa.sourceType(pc) == null && !owner.contains("$")
                && DexInvokeDecoder.validTarget(method, owner, true, false));
        DexSdkCall.verify(workspace, owner, method, true);
        String args = DexCallArguments.render(call, words[pc] & 255, slots, workspace, owner, false);
        String expression = workspace.type("L" + method.owner() + ";", owner) + "." + method.name() + "(" + args + ")";
        return new DexReferenceArgument(4, Short.toUnsignedInt(words[pc + 3]) >>> 8, call.result(), expression);
    }
}
