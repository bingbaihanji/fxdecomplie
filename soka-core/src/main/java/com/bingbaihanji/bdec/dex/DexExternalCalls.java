package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 调用点的分派和异常核验. 根据实际声明解析方法, 按当前指令地址验证受检异常. */
final class DexExternalCalls {
    private final DexTypeVisibility visibility;
    private final DexStaticQualifier qualifiers;
    private final DexHierarchy declared;

    // 分派与限定名检查使用同一份声明来源.
    DexExternalCalls(DexTypeVisibility visibility, DexStaticQualifier qualifiers) {
        this.visibility = visibility;
        this.qualifiers = qualifiers;
        declared = new DexHierarchy(visibility::declaredNode);
    }

    // 简单捕获任务没有可消费异常的处理器, 本地分派与外部声明都要核验.
    void verifyAction(DexCode run, String owner, int kind) {
        for (var call : run.methods().values()) {
            verifyCall(call, owner, kind, run, -1);
            verifyExternalCall(run, owner, call, kind, -1);
        }
    }

    // 发布前只检查已解码的指令地址. 整数和类型化路径都要核准本类的静态限定名.
    void verifyExternal(DexCode code, String caller, Set<Integer> addresses) {
        boolean calls = visibility.libraries != DexClassPath.empty() && !code.methods().isEmpty();
        boolean qualifier = visibility.localTypes.linked && !code.fields().isEmpty();
        if (code.methods().isEmpty() && !qualifier) {
            return;
        }
        short[] words = code.units();
        for (int pc : addresses) {
            int op = words[pc] & 255;
            if (qualifier && op >= 0x60 && op <= 0x6d && code.fields().containsKey(Short.toUnsignedInt(words[pc + 1]))) {
                qualifiers.verifyStaticQualifier(caller, caller);
                qualifier = false;
            }
            if (DexInvokeDecoder.isSuper(op) || calls && DexInvokeDecoder.width(op) == 3) {
                var target = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
                require(target != null);
                verifyExternalCall(code, caller, target, op, pc);
            }
        }
    }

    // 外部方法的实际声明可能在父类中. 检查分派种类和可见性后再使用声明的异常表.
    private void verifyExternalCall(DexCode code, String caller, DexCode.Method target, int op, int pc) {
        if (DexInvokeDecoder.isSuper(op)) {
            require(!Modifier.isStatic(code.accessFlags()));
            for (String thrown : superExceptions(target, caller)) {
                require(handled(code, pc, thrown));
            }
            return;
        }
        String owner = target.owner();
        // 首次初始化 this 并非 new, 允许抽象父类和受保护构造器. 其余分配仍走常规检查.
        if (target.name().equals("<init>") && (code.accessFlags() & DexMemberFlags.ACC_CONSTRUCTOR) != 0
                && !Modifier.isStatic(code.accessFlags()) && pc == DexConstructorPairs.firstCall(code.units())) {
            // 调用和受检异常已经由构造调用校验核准.
            return;
        }
        if (target.accessFlags() != -1 || !visibility.libraries.contains(owner) || visibility.definition(owner).isPresent()) {
            return;
        }
        boolean stat = op == 0x71 || op == 0x77;
        var type = visibility.node(owner).orElseThrow(IllegalArgumentException::new);
        if (target.name().equals("<init>")) {
            require((op == 0x70 || op == 0x76) && !Modifier.isAbstract(type.flags()));
        } else {
            require(op != 0x70 && op != 0x76);
            require(stat || Modifier.isInterface(type.flags()) == (op == 0x72 || op == 0x78));
        }
        var method = visibility.hierarchy.method(owner, target.name(), target.descriptor(), caller, stat)
                .orElseThrow(IllegalArgumentException::new);
        require(visibility.libraries.contains(method.owner()) && visibility.definition(method.owner()).isEmpty());
        verifyLibraryExceptions(method, code, pc);
    }

    // 自定义受检异常必须有真实的异常父链和被保护调用的显式抛出声明.
    boolean declaresCatch(DexCode.Method target, String caller, String exception) {
        if (exception.contains("$") || visibility.definition(exception).isEmpty() || visibility.definition(target.owner()).isEmpty()) {
            return false;
        }
        var type = visibility.node(exception).orElseThrow(IllegalArgumentException::new);
        require(DexHierarchy.visibleType(exception, caller, type.flags())
                && visibility.accepts("L" + exception + ";", "Ljava/lang/Exception;"));
        var resolved = visibility.hierarchy.method(target.owner(), target.name(), target.descriptor(), caller, false);
        if (resolved.isEmpty()) {
            return false;
        }
        var method = resolved.get();
        var def = visibility.definition(method.owner()).orElseThrow(IllegalArgumentException::new);
        var metadata = visibility.localTypes.metadata(method.owner());
        var declared = def.reader().methodAnnotations(def.entry(), metadata, method).exceptions();
        // 同时声明的非受检异常可直接传播, 不能因此漏掉另一个需要处理的受检异常.
        return declared.contains(exception) && declared.stream().allMatch(t -> t.equals(exception)
                || visibility.hierarchy.assignable("L" + t + ";", "Ljava/lang/RuntimeException;")
                || visibility.hierarchy.assignable("L" + t + ";", "Ljava/lang/Error;"));
    }

    // 使用解析后的声明而非符号引用的类名. 同一方法在不同地址的受保护范围可能不同.
    private void verifyLibraryExceptions(DexCode.Method method, DexCode code, int pc) {
        for (String thrown : visibility.libraries.exceptions(method.owner(), method.name() + method.descriptor())) {
            require(handled(code, pc, thrown));
        }
    }

    // catch-all 可能只是 finally 的清理和重抛, 不能视为消费了受检异常.
    private boolean handled(DexCode code, int pc, String thrown) {
        String actual = "L" + thrown + ";";
        if (visibility.hierarchy.assignable(actual, "Ljava/lang/RuntimeException;")
                || visibility.hierarchy.assignable(actual, "Ljava/lang/Error;")) {
            return true;
        }
        return code.exceptions().stream().anyMatch(t -> visibility.hierarchy.assignable(actual, "L" + t + ";"))
                || code.handlers().stream().anyMatch(h -> h.start() <= pc && pc < h.end() && h.type() != null
                && visibility.hierarchy.assignable(actual, "L" + h.type() + ";"));
    }

    // 已有声明时必须核对分派, 不允许把缺失或私有方法当成外部 API.
    void verifyCall(DexCode.Method target, String caller, int op, DexCode code, int pc) {
        if (target.accessFlags() != -1 || visibility.definition(target.owner()).isEmpty()) {
            return;
        }
        boolean stat = op == 0x71 || op == 0x77;
        var type = visibility.node(target.owner()).orElseThrow(IllegalArgumentException::new);
        require(stat || Modifier.isInterface(type.flags()) == (op == 0x72 || op == 0x78));
        var method = visibility.hierarchy.method(target.owner(), target.name(), target.descriptor(), caller, stat)
                .orElseThrow(IllegalArgumentException::new);
        require((method.accessFlags() & (AccessFlags.ACC_SYNTHETIC | AccessFlags.ACC_BRIDGE)) == 0);
        if (visibility.libraries.contains(method.owner()) && visibility.definition(method.owner()).isEmpty()) {
            verifyLibraryExceptions(method, code, pc);
        }
    }

    // 接收者的 this 身份由解码器证明. 此处仅验证 super 的直接父边和实际实现.
    void verifySuperCall(DexCode.Method target, String caller) {
        superExceptions(target, caller);
    }

    // 发布阶段必须沿用同一分派结果, 不能读取符号所有者上不存在的异常表.
    private List<String> superExceptions(DexCode.Method target, String caller) {
        require(visibility.definition(caller).isPresent());
        var method = declared.superMethod(target, caller)
                .orElseThrow(IllegalArgumentException::new);
        if (DexSavedStateParent.BASE.equals(target.owner())) {
            DexSavedStateParent.verifySdk(visibility.libraries, name -> visibility.definition(name).isPresent());
        }
        String owner = method.owner();
        String key = method.name() + method.descriptor();
        var def = visibility.definition(owner);
        if (def.isPresent()) {
            var body = def.get().read(owner, key).orElseThrow(IllegalArgumentException::new);
            require(body.accessFlags() == method.accessFlags() && body.signature().isEmpty());
            return body.exceptions();
        }
        // super 的返回值可能内联为构造实参. 与本地声明一样, 不能让目标类型重新推断泛型并改变重载.
        require(visibility.libraries.contains(owner) && !visibility.libraries.genericMethod(owner, key));
        return visibility.libraries.exceptions(owner, key);
    }

    // 构造器不继承, 直接在唯一父类中核准完整原型, 访问权限和异常声明.
    void verifySuperConstructor(DexCode.Method target, String caller, DexCode code, int pc) {
        require(target != null && target.name().equals("<init>") && target.descriptor().endsWith(")V")
                && target.accessFlags() == -1 && !target.owner().equals(caller));
        String parent = target.owner();
        // 整类读取直接解码 code_item, 即使目标是 Object 也必须先核对调用方的直接父边.
        if (visibility.localTypes.linked) {
            require(visibility.definition(caller).isPresent()
                    && parent.equals(visibility.declaredNode(caller).orElseThrow(IllegalArgumentException::new).parent()));
        }
        if (parent.equals("java/lang/Object")) {
            require(target.descriptor().equals("()V"));
            return;
        }
        boolean savedState = parent.equals(DexSavedStateParent.BASE);
        require(savedState || !parent.contains("$"));
        var type = visibility.declaredNode(parent).orElseThrow(IllegalArgumentException::new);
        require(!Modifier.isInterface(type.flags()) && !Modifier.isFinal(type.flags())
                && DexHierarchy.visibleType(parent, caller, type.flags()));
        var matches = type.methods().stream().filter(m -> m.name().equals("<init>")
                && m.descriptor().equals(target.descriptor())).toList();
        require(matches.size() == 1);
        int flags = matches.getFirst().accessFlags();
        if (savedState) {
            DexSavedStateParent.verifySdk(visibility.libraries, name -> visibility.definition(name).isPresent());
            DexSavedStateParent.verifyConstructor(target.descriptor(), flags);
        }
        // 单方法验证没有调用方的层级信息, 只沿用公开无参构造器的受限入口.
        require(visibility.localTypes.linked || target.descriptor().equals("()V") && Modifier.isPublic(flags));
        require(DexConstructorPairs.validFlags(flags) && (flags & AccessFlags.ACC_SYNTHETIC) == 0
                && (Modifier.isProtected(flags) || DexHierarchy.visibleType(parent, caller, flags)));
        String key = "<init>" + target.descriptor();
        var def = visibility.definition(parent);
        List<String> exceptions;
        if (def.isPresent()) {
            var body = def.get().read(parent, key).orElseThrow(IllegalArgumentException::new);
            require(body.accessFlags() == flags && body.signature().isEmpty());
            exceptions = body.exceptions();
        } else {
            require(!visibility.libraries.genericMethod(parent, key));
            exceptions = visibility.libraries.exceptions(parent, key);
        }
        for (String thrown : exceptions) {
            require(handled(code, pc, thrown));
        }
    }

    // 仅在同一已证明的外围类中消除桥接, 不把非法标记名传入普通 Java 类型解析.
    void verifyBridge(DexCode.Method target, String caller, DexCode code, int pc) {
        String owner = target.owner();
        var def = visibility.definition(owner).orElseThrow(IllegalArgumentException::new);
        var member = def.memberClass(owner).orElseThrow(IllegalArgumentException::new);
        require((member.accessFlags() & AccessFlags.ACC_ENUM) == 0);
        require(Modifier.isStatic(member.accessFlags()) && (member.enclosing().equals(caller)
                || visibility.definition(caller).flatMap(d -> d.memberClass(caller)).filter(m -> m.enclosing().equals(owner)).isPresent()));
        var method = bridgeDelegate(def, target);
        var body = def.read(owner, "<init>" + method.descriptor()).orElseThrow(IllegalArgumentException::new);
        require(body.signature().isEmpty() && body.accessFlags() == method.accessFlags());
        for (String thrown : body.exceptions()) {
            require(handled(code, pc, thrown));
        }
    }

    // 只有空标记类型和逐字转发均获验证, 才能将两个入口视为同一个构造器.
    DexCode.Method bridgeDelegate(DexCodeReader.Definition def, DexCode.Method target) {
        String owner = target.owner();
        String marker = DexConstructorBridge.marker(target);
        visibility.localTypes.verifyMarker(marker);
        var bridge = def.read(owner, "<init>" + target.descriptor()).orElseThrow(IllegalArgumentException::new);
        return DexConstructorBridge.delegate(bridge, target);
    }

    // 构造器不能继承. 调用方和声明类不同的情况下只接受可访问的直接构造器.
    void verifyConstructor(DexCode.Method target, String caller) {
        if (visibility.definition(target.owner()).isEmpty()) {
            return;
        }
        var type = visibility.node(target.owner()).orElseThrow(IllegalArgumentException::new);
        require((type.flags() & (Modifier.ABSTRACT | Modifier.INTERFACE | AccessFlags.ACC_ENUM)) == 0);
        require(visibility.hierarchy.method(target.owner(), "<init>", target.descriptor(), caller, false).isPresent());
    }
}
