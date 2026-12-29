package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static com.bingbaihanji.bdec.dex.DexChecks.require;
import static com.bingbaihanji.bdec.dex.DexTypeVisibility.BOXED_NUMBERS;

/** 请求内按需解析类声明. 只有输入集合中唯一的定义才能为类型转换或成员访问提供证明. */
final class DexWorkspace {
    // 即使没有平台类路径, 也不能把 Object 的同名重载或覆盖当作唯一泛型候选.
    private static final Set<String> OBJECT_METHOD_NAMES = Set.of("getClass", "hashCode", "equals", "clone",
            "toString", "notify", "notifyAll", "wait", "finalize");
    // 当前请求的声明来源. 类型、限定名和调用核验共用同一个本地索引与只读库路径.
    private final DexClassPath libraries;
    private final DexDefinitionIndex localTypes;
    private final DexTypeVisibility visibility;
    private final DexStaticQualifier qualifiers;
    private final DexExternalCalls calls;
    // 委托链证明和捕获作用域都限定在单次工作区请求内.
    private final Map<String, DexClassAnalysis> analyses = new HashMap<>();
    private final DexCaptureScope captures;
    // 仅直接请求匿名方法时携带目标, 子方法不向上层泄漏其他预览或寄存器状态.
    private final DexCallbackReplay replay;

    // SSA 和发射会多次查询同一分配. 仅记住当前工作区核准的唯一匿名声明, 不复用创建点或捕获绑定.
    private final Set<String> verifiedCallbacks = new HashSet<>();

    // 嵌套回调共享只读输入, 不共享方法级解析状态.
    DexWorkspace(DexWorkspace parent, Map<DexCode.FieldRef, DexCaptureScope.Binding> bindings) {
        this(new DexDefinitionIndex(parent.localTypes), parent.libraries, parent.captures, bindings, parent.replay);
    }

    // 回放复用已经查重的根定义, 不在输入索引中重新选择外围类.
    DexWorkspace(DexWorkspace root, DexCallbackReplay replay) {
        this(root.localTypes, root.libraries, null, Map.of(), replay);
    }

    void recordCallback(String owner, String key, DexCode code, DexFrontend.Preview preview) {
        if (replay != null) {
            replay.record(owner, key, code, preview);
        }
    }

    // 不论输入来自文件列表还是宿主索引, 所有核验均使用当前请求的声明来源.
    private DexWorkspace(DexDefinitionIndex localTypes, DexClassPath libraries, DexCaptureScope parent,
                         Map<DexCode.FieldRef, DexCaptureScope.Binding> bindings, DexCallbackReplay replay) {
        this.replay = replay;
        this.localTypes = localTypes;
        this.libraries = libraries;
        visibility = new DexTypeVisibility(localTypes, libraries);
        qualifiers = new DexStaticQualifier(visibility);
        calls = new DexExternalCalls(visibility, qualifiers);
        captures = parent == null ? new DexCaptureScope(this) : new DexCaptureScope(this, parent, bindings);
    }

    // 当前方法是否位于已经核准的匿名创建点内.
    boolean inCallback() {
        return captures.inCallback();
    }

    // 跨层传递的局部值必须由上层捕获.
    boolean capturedLocal(String value, String type) {
        return captures.capturedLocal(value, type);
    }

    // 已绑定字段不走普通的成员解析路径.
    String captured(DexCode.FieldRef ref) {
        return captures.captured(ref);
    }

    // 捕获字段读取和创建点共用类型证据.
    String capturedType(DexCode.FieldRef ref) {
        return captures.generic(ref);
    }

    // 空输入仅供已解码的单方法验证使用.
    DexWorkspace(List<byte[]> files) {
        this(files, DexClassPath.empty());
    }

    // 文件列表只在本次解码期间持有.
    DexWorkspace(List<byte[]> files, DexClassPath libraries) {
        this(new DexDefinitionIndex(files), libraries, null, Map.of(), null);
    }

    // 整类发布复用入口的唯一定义, 其余跨类依赖继续按需查重.
    DexWorkspace(List<byte[]> files, DexClassPath libraries, String owner, DexCodeReader.Definition definition) {
        this(files, libraries);
        localTypes.remember(owner, definition);
    }

    // 宿主有完整且无重复的工作区索引时仅加载命中条目, 仍由本库检查真实类定义.
    DexWorkspace(Function<String, Optional<byte[]>> index, DexClassPath libraries) {
        this(new DexDefinitionIndex(index), libraries, null, Map.of(), null);
    }

    Optional<DexCodeReader.Definition> definition(String owner) {
        return localTypes.definition(owner);
    }

    // 使用当前请求的完整输入检查跨文件访问, 不以按名查询的命中集合代替工作区.
    List<byte[]> completeFiles(String owner) {
        return localTypes.completeFiles(owner);
    }

    // 父类验证复用工作区已索引的只读库声明, 不重新扫描外部归档.
    DexClassPath libraries() {
        return libraries;
    }

    // 父类验证使用本地唯一声明及其原始方法索引, 与当前工作区共用解析额度.
    DexCodeReader.Metadata metadata(String owner) {
        return localTypes.metadata(owner);
    }

    Optional<DexHierarchy.Node> node(String owner) {
        return visibility.node(owner);
    }

    String accessorName(String owner, String name, String descriptor, int flags) {
        require(definition(owner).isPresent());
        var declarations = node(owner).orElseThrow(IllegalArgumentException::new);
        return DexNestAccessor.alias(owner, name, descriptor, flags, declarations.methods());
    }

    // 只接受有外围声明和成员注解的静态嵌套类, 不从二进制名称猜测局部类名称.
    String constructorName(String owner) {
        return constructorName(owner, false);
    }

    String constructorName(String owner, boolean capturesOuter) {
        return visibility.constructorName(owner, capturesOuter);
    }

    // 首个形参必须恰好写入本类唯一的合成外围字段, 不把普通用户字段折叠成隐式捕获.
    void verifyOuterCapture(String owner, DexCode code, String descriptor) {
        var member = definition(owner).flatMap(d -> d.memberClass(owner)).orElseThrow(IllegalArgumentException::new);
        require(!Modifier.isStatic(member.accessFlags()) && descriptor.equals("L" + member.enclosing() + ";"));
        captures.captureField(owner, code, descriptor);
    }

    // 每个类只绑定当前工作区的唯一布局, 分析数量受本地定义索引的额度限制.
    DexClassAnalysis analysis(String owner) {
        return analyses.computeIfAbsent(owner, name -> new DexClassAnalysis(this, name));
    }

    // 只有在捕获证据完整时才将合成字段还原成外围实例.
    String outerReceiver(DexCode.FieldRef ref) {
        return captures.outerReceiver(ref);
    }

    // 同名库类型不能作为本地类的补充证据.
    boolean libraryContains(String owner) {
        return libraries.contains(owner);
    }

    // 枚举代码只交给隐式声明校验器, 不进入普通方法发布链路.
    String enumSource(String owner, DexMemberClass member) {
        require(definition("java/lang/Enum").isEmpty());
        var def = definition(owner).orElseThrow(IllegalArgumentException::new);
        var metadata = localTypes.metadata(owner);
        return DexEnumDeclaration.render(owner, member, metadata.node(), def.reader().enumBodies(def.entry(), metadata));
    }

    // 整类保留访问器的可编译别名与原始行表. 即使没有已知调用点, 也必须验证声明与真实转发目标.
    void verifyAccessorDeclaration(String owner, DexClassLayout.Method method, DexCode code) {
        var def = definition(owner).orElseThrow(IllegalArgumentException::new);
        String name = method.key().substring(0, method.key().indexOf('('));
        var target = new DexCode.Method(owner, name, method.proto().descriptorString(), method.flags());
        require(!libraries.contains(owner) && method.annotations().equals(DexAnnotationReader.Annotations.EMPTY));
        if (DexNestAccessor.staticMethod(name)) {
            qualifiers.verifyStaticQualifier(owner, owner);
        }
        DexNestAccessor.verifyBody(code, target);
        DexNestAccessor.verifyMember(code, def, localTypes.metadata(owner));
    }

    // 先核准桥接体, 再按真实声明检查私有性与异常. 不能只根据访问器名称拼接源码.
    String expandAccessor(String caller, DexCode.Method target, String receiver, List<String> args) {
        String outer = target.owner();
        require(target.accessFlags() == -1 && !outer.equals(caller) && !libraries.contains(outer));
        var local = definition(caller).orElseThrow(IllegalArgumentException::new);
        String qualifier = type("L" + outer + ";", outer);
        if (receiver == null) {
            require(local.memberClass(caller).filter(m -> m.enclosing().equals(outer)).isPresent()
                    || inCallback() && local.enclosingMethod(caller).filter(m -> m.owner().equals(outer)).isPresent());
            qualifiers.verifyAccessor(outer, caller, qualifier);
            receiver = qualifier;
        } else {
            require(receiver.equals(qualifier + ".this"));
            // 接收者值已由逐级读取证明, 此处仍需检查每一层的词法外围关系.
            String scope = caller;
            for (int depth = 0; !scope.equals(outer); depth++) {
                require(depth < 16);
                var def = definition(scope).orElseThrow(IllegalArgumentException::new);
                scope = def.enclosingOwner(scope).orElseThrow(IllegalArgumentException::new);
            }
        }
        var def = definition(outer).orElseThrow(IllegalArgumentException::new);
        var accessor = def.read(outer, target.name() + target.descriptor()).orElseThrow(IllegalArgumentException::new);
        accessorName(outer, target.name(), target.descriptor(), accessor.accessFlags());
        String expression = DexNestAccessor.expand(accessor, target, receiver, args);
        var declarations = localTypes.metadata(outer);
        require(declarations != null && DexMemberClass.validClassFlags(declarations.node().flags()));
        DexNestAccessor.verifyMember(accessor, def, declarations);
        return expression;
    }

    void verifySignatureType(String owner, String caller) {
        visibility.verifySignatureType(owner, caller);
    }

    /** 签名中的类变量属于真实声明类, 不一定属于调用指令中的符号所有者. */
    record GenericTarget(String owner, String signature) {}

    // 只沿唯一父类或单一父接口投影, 不猜测多接口继承的类型绑定.
    private DexHierarchy.Node genericClass(String owner) {
        require(definition(owner).isPresent());
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        if (Modifier.isInterface(type.flags())) {
            require((type.flags() & ~(Modifier.PUBLIC | Modifier.INTERFACE | Modifier.ABSTRACT)) == 0
                    && Modifier.isAbstract(type.flags()) && type.interfaces().size() <= 1
                    && "java/lang/Object".equals(type.parent()));
        } else {
            require((type.flags() & ~(Modifier.PUBLIC | Modifier.FINAL)) == 0 && type.interfaces().isEmpty()
                    && type.parent() != null && !owner.equals(type.parent()));
        }
        return type;
    }

    // 校验 class_def 的直接父边, 由调用方将该边与类签名中的父类型逐层对照.
    String genericParent(String owner) {
        try {
            var type = genericClass(owner);
            String parent = type.interfaces().isEmpty() ? type.parent() : type.interfaces().getFirst();
            if (!"java/lang/Object".equals(parent)) {
                int flags = genericClass(parent).flags();
                require(!Modifier.isFinal(flags) && Modifier.isInterface(flags) == Modifier.isInterface(type.flags())
                        && DexHierarchy.visibleType(parent, owner, flags));
            }
            return parent;
        } catch (IndexOutOfBoundsException | java.nio.BufferUnderflowException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    // 接口签名在父接口之前必须有显式 Object 超类.
    boolean genericInterface(String owner) {
        return Modifier.isInterface(genericClass(owner).flags());
    }

    // 无类签名时沿用非泛型读取路径, 仅对实际存在的 Signature 核准类种类.
    String classSignature(String owner) {
        try {
            var def = definition(owner).orElseThrow(IllegalArgumentException::new);
            String signature = def.reader().classSignature(def.entry());
            if (!signature.isEmpty()) {
                genericClass(owner);
            }
            return signature;
        } catch (IndexOutOfBoundsException | java.nio.BufferUnderflowException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    // 符号引用和实际接收者必须解析到同一可访问声明, 不允许子类覆盖改变源码分派.
    GenericTarget genericTarget(DexCode.Method target, String caller, int op, String receiverOwner) {
        return genericTarget(target, caller, op, receiverOwner, List.of());
    }

    // 携带已验证的源码实参, 用于排除不可能适用的同元数候选.
    GenericTarget genericTarget(DexCode.Method target, String caller, int op, String receiverOwner,
                                List<String> arguments) {
        boolean stat = op == 0x71 || op == 0x77;
        require(stat == (receiverOwner == null) && DexInvokeDecoder.validTarget(target, caller, stat,
                op == 0x70 || op == 0x76) && !OBJECT_METHOD_NAMES.contains(target.name()));
        try {
            var hierarchy = visibility.hierarchy;
            var declaration = hierarchy.method(target.owner(), target.name(), target.descriptor(), caller, stat)
                    .orElseThrow(IllegalArgumentException::new);
            require(target.accessFlags() == -1 || target.equals(declaration));
            String start = stat ? target.owner() : receiverOwner;
            if (!start.equals(target.owner())) {
                require(hierarchy.method(start, target.name(), target.descriptor(), caller, false)
                        .filter(declaration::equals).isPresent());
            }
            verifyGenericPath(start, target.owner(), declaration, arguments);
            String owner = declaration.owner();
            var def = definition(owner).orElseThrow(IllegalArgumentException::new);
            String signature = def.reader().methodSignature(def.entry(), localTypes.metadata(owner), declaration, op);
            return new GenericTarget(owner, signature);
        } catch (IndexOutOfBoundsException | java.nio.BufferUnderflowException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    // 层级解析已排除环. 必须先经过符号所有者再到声明类, 更远祖先也不能引入同元数候选.
    private void verifyGenericPath(String start, String symbolic, DexCode.Method declaration, List<String> arguments) {
        int arity = MethodTypeDesc.ofDescriptor(declaration.descriptor()).parameterCount();
        boolean passedOwner = false;
        boolean found = false;
        for (String owner = start; !"java/lang/Object".equals(owner); owner = genericParent(owner)) {
            passedOwner |= owner.equals(symbolic);
            for (var method : genericClass(owner).methods()) {
                if (!method.name().equals(declaration.name())) {
                    continue;
                }
                // 可变参数会跨元数竞争, 桥接和合成方法也不能作为普通 Java 重载忽略.
                require((method.accessFlags() & (AccessFlags.ACC_VARARGS | AccessFlags.ACC_BRIDGE
                        | AccessFlags.ACC_SYNTHETIC)) == 0);
                if (MethodTypeDesc.ofDescriptor(method.descriptor()).parameterCount() == arity) {
                    if (method.equals(declaration)) {
                        require(passedOwner && !found);
                        found = true;
                    } else {
                        require(excludedOverload(arguments, method));
                    }
                }
            }
        }
        require(found);
    }

    // 两个不同的最终包装类型或 String 间没有引用转换. 原始类型, 变量和装箱候选仍保守拒绝.
    private static boolean excludedOverload(List<String> arguments, DexCode.Method method) {
        var parameters = MethodTypeDesc.ofDescriptor(method.descriptor()).parameterList();
        if (arguments.size() != parameters.size()) {
            return false;
        }
        for (int i = 0; i < arguments.size(); i++) {
            String actual = "L" + arguments.get(i).replace('.', '/') + ";";
            String other = parameters.get(i).descriptorString();
            if (!actual.equals(other) && (BOXED_NUMBERS.contains(actual) || actual.equals("Ljava/lang/String;"))
                    && (BOXED_NUMBERS.contains(other) || other.equals("Ljava/lang/String;"))) {
                return true;
            }
        }
        return false;
    }

    static Optional<DexHierarchy.Node> platformType(String owner) {
        return DexTypeVisibility.platformType(owner);
    }

    // 只有实际声明能证明成员类名称, 不从匿名类编号或任意美元符号推测嵌套关系.
    String type(String descriptor) {
        return type(descriptor, null);
    }

    String type(String descriptor, String caller) {
        return visibility.type(descriptor, caller);
    }

    void verifyExternal(DexCode code, String caller, Set<Integer> addresses) {
        calls.verifyExternal(code, caller, addresses);
    }

    boolean declaresCatch(DexCode.Method target, String caller, String exception) {
        return calls.declaresCatch(target, caller, exception);
    }

    boolean accepts(String actual, String expected) {
        return visibility.accepts(actual, expected);
    }

    String joinReferences(Set<String> types, String expected, String caller) {
        return visibility.joinReferences(types, expected, caller);
    }

    // 显式向上转型固定 Java 重载选择, 禁止用向下强转掩盖未知类型.
    String argument(DexTypedRegisters slots, int slot, String expected) {
        return argument(slots, slot, expected, null);
    }

    // 空引用在每个使用点按实际原型定型, 防止无类型 null 选中另一重载.
    String argument(DexTypedRegisters slots, int slot, String expected, String caller) {
        return DexCallArguments.value(this, slots, slot, expected, caller);
    }

    DexCode.Field field(DexCode.FieldRef ref, String caller) {
        return visibility.field(ref, caller);
    }

    void verifyPackageRoot(String owner, String caller) {
        visibility.verifyPackageRoot(owner, caller);
    }

    DexCode.Field staticField(DexCode.FieldRef ref, String caller) {
        return qualifiers.staticField(ref, caller);
    }

    void verifyStaticMember(DexCode.Method method, String caller) {
        qualifiers.verifyStaticMember(method, caller);
    }

    void verifyReferenceFactory(DexCode.Method target, String caller) {
        qualifiers.verifyReferenceFactory(target, caller);
    }

    void verifyCall(DexCode.Method target, String caller, int op, DexCode code, int pc) {
        calls.verifyCall(target, caller, op, code, pc);
    }

    void verifySuperCall(DexCode.Method target, String caller) {
        calls.verifySuperCall(target, caller);
    }

    void verifySuperConstructor(DexCode.Method target, String caller, DexCode code, int pc) {
        calls.verifySuperConstructor(target, caller, code, pc);
    }

    // 非静态成员仅开放已核准的线程构造桥, 不放宽静态成员的访问规则.
    void verifyBridge(DexCode.Method target, String caller, DexCode code, int pc) {
        var member = innerMember(target.owner());
        if (member.isPresent()) {
            require(member.get().enclosing().equals(caller) && !Modifier.isStatic(code.accessFlags())
                    && code.signature().isEmpty() && !inCallback()
                    && !libraryContains(DexConstructorBridge.marker(target)));
            DexConstructorBridge.verifyThread(this, target, caller);
        } else {
            calls.verifyBridge(target, caller, code, pc);
        }
    }

    // 只用真实的具名成员注解区分非静态创建, 不从二进制名称猜测外围实例.
    Optional<DexMemberClass> innerMember(String owner) {
        return owner.contains("$") ? definition(owner).flatMap(d -> d.memberClass(owner))
                .filter(member -> !Modifier.isStatic(member.accessFlags())) : Optional.empty();
    }

    DexCode.Method bridgeDelegate(DexCodeReader.Definition def, DexCode.Method target) {
        return calls.bridgeDelegate(def, target);
    }

    void verifyConstructor(DexCode.Method target, String caller) {
        calls.verifyConstructor(target, caller);
    }

    // 直接构造必须唯一且可访问, 首参确实写入合成外围字段. 不以相同的参数类型推断捕获.
    void verifyMemberConstructor(DexCode.Method target, String caller) {
        String owner = target.owner();
        verifyConstructor(target, caller);
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        var constructors = type.methods().stream().filter(m -> m.name().equals("<init>")).toList();
        require(constructors.size() == 1 && constructors.getFirst().descriptor().equals(target.descriptor())
                && !"java/lang/Thread".equals(type.parent()));
        var def = definition(owner).orElseThrow(IllegalArgumentException::new);
        var init = def.read(owner, "<init>" + target.descriptor()).orElseThrow(IllegalArgumentException::new);
        require(init.accessFlags() == constructors.getFirst().accessFlags() && init.signature().isEmpty()
                && init.exceptions().isEmpty());
        verifyOuterCapture(owner, init, "L" + caller + ";");
        // 显式参数只能依序转交直接父构造器, 或在 Object 构造后写入各自的字段.
        DexNestAccessor.verifyCapture(init, target.descriptor(), true);
        DexConstructorPairs.checkPadding(init.units(), 2);
        verifySuperConstructor(DexTypedCall.read(init, init.units(), 2).method(), owner, init, 2);
    }

    // 编号只用于筛选候选, 不提供任何类型或捕获证明.
    static boolean anonymousCandidate(String owner, String caller) {
        return owner.startsWith(caller + "$") && owner.substring(caller.length() + 1).matches("[1-9][0-9]*");
    }

    // 匿名类不能直接用二进制名作为局部声明. 先确认接口, 发射前再验证捕获和回调实现.
    String allocationType(String owner, String caller) {
        if (!owner.contains("$")) {
            return "L" + owner + ";";
        }
        var member = definition(owner).flatMap(d -> d.memberClass(owner));
        if (member.isPresent()) {
            int flags = member.get().accessFlags();
            require((flags & (Modifier.ABSTRACT | Modifier.INTERFACE | AccessFlags.ACC_ENUM)) == 0);
            if (!Modifier.isStatic(flags)) {
                visibility.verifyMemberAllocation(owner, caller, member.get());
            }
            String descriptor = "L" + owner + ";";
            type(descriptor, caller);
            return descriptor;
        }
        require(anonymousCandidate(owner, caller));
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        require((type.flags() & ~Modifier.FINAL) == 0 && "java/lang/Object".equals(type.parent())
                && type.interfaces().size() == 1 && definition(owner).isPresent() && !libraries.contains(owner));
        String contract = type.interfaces().getFirst();
        if (definition(contract).isPresent()) {
            if (!verifiedCallbacks.contains(owner)) {
                DexLocalCallback.verify(this, localTypes, caller, contract, type);
                verifiedCallbacks.add(owner);
            }
        } else if (contract.equals("java/util/Iterator")) {
            require(type.methods().size() == 4);
        } else {
            require(type.methods().size() == 2);
            if (!contract.equals("java/lang/Runnable")) {
                // 仅平台单方法监听器, 不推测缺失的父接口或泛型方法.
                var api = libraries.node(contract).orElseThrow(IllegalArgumentException::new);
                require(contract.startsWith("android/") && Modifier.isInterface(api.flags())
                        && Modifier.isPublic(api.flags()) && api.interfaces().isEmpty() && api.methods().size() == 1);
                var method = api.methods().getFirst();
                require(method.accessFlags() == (Modifier.PUBLIC | Modifier.ABSTRACT) && method.descriptor().endsWith(")V")
                        && type.methods().stream().anyMatch(m -> m.name().equals(method.name())
                        && m.descriptor().equals(method.descriptor()) && m.accessFlags() == Modifier.PUBLIC));
            }
        }
        return "L" + contract + ";";
    }

    // 仅接受同一外部类下的匿名 Runnable, 无其他字段, 初始化逻辑或可覆盖方法.
    String action(DexCode.Method constructor, String caller, String methodKey, String descriptor, String expression) {
        String owner = constructor.owner();
        require(allocationType(owner, caller).equals("Ljava/lang/Runnable;"));
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        int id = localTypes.metadata(owner).singleField();
        require(id >= 0 && type.fields().size() == 1);
        var field = type.fields().getFirst();
        require(field.flags() == (Modifier.FINAL | AccessFlags.ACC_SYNTHETIC) && field.descriptor().equals(descriptor));
        var def = definition(owner).orElseThrow(IllegalArgumentException::new);
        var init = def.reader().callback(def.entry(), "<init>", constructor.descriptor());
        var run = def.reader().callback(def.entry(), "run", "()V");
        require(init.accessFlags() == DexMemberFlags.ACC_CONSTRUCTOR && run.accessFlags() == Modifier.PUBLIC);
        require(init.exceptions().isEmpty() && run.exceptions().isEmpty());
        require(descriptor.startsWith("L") && DexTypes.validType(descriptor));
        var enclosing = def.enclosingMethod(owner).orElseThrow(IllegalArgumentException::new);
        require(enclosing.owner().equals(caller) && methodKey.equals(enclosing.name() + enclosing.descriptor()));
        require(field.name().startsWith("val$") && DexTypes.validName(field.name().substring(4)));
        var declaration = visibility.declaredNode(descriptor.substring(1, descriptor.length() - 1));
        int kind = DexCapturedAction.dispatch(descriptor, declaration, run);
        calls.verifyAction(run, owner, kind);
        String action = DexCapturedAction.render(owner, init, run, id, descriptor, expression, kind);
        if (replay != null) {
            var ref = new DexCode.FieldRef(owner, field.name(), descriptor);
            replay.action(this, def, ref, expression);
        }
        return action;
    }
}
