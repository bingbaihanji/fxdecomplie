package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 请求内按需解析类声明. 只有输入集合中唯一的定义才能为类型转换或成员访问提供证明. */
final class DexWorkspace {
    // APK 不含启动类路径. 仅补充本地 Android 35 android.jar 核对过的直接父类边, 不虚构成员.
    private static final Map<String, String> PLATFORM_PARENTS = Map.of(
            "android/webkit/WebView", "android/widget/AbsoluteLayout",
            "android/widget/AbsoluteLayout", "android/view/ViewGroup",
            "android/view/ViewGroup", "android/view/View",
            "android/view/View", "java/lang/Object",
            "java/lang/RuntimeException", "java/lang/Exception",
            "java/lang/Exception", "java/lang/Throwable",
            "java/lang/Throwable", "java/lang/Object");
    // 仅用于精确的 Number 赋值校验, 不向层级图注入方法或公共父类型.
    private static final Set<String> BOXED_NUMBERS = Set.of("Ljava/lang/Integer;", "Ljava/lang/Long;",
            "Ljava/lang/Short;", "Ljava/lang/Byte;", "Ljava/lang/Double;", "Ljava/lang/Float;");
    // 即使没有平台类路径, 也不能把 Object 的同名重载或覆盖当作唯一泛型候选.
    private static final Set<String> OBJECT_METHOD_NAMES = Set.of("getClass", "hashCode", "equals", "clone",
            "toString", "notify", "notifyAll", "wait", "finalize");
    // 可跨请求共享的外部类声明, 独立于工作区字节和寄存器状态.
    private final DexClassPath libraries;
    private final DexDefinitionIndex localTypes;
    // 同一个回调多次读取外围实例时只验证一次创建点, 不跨工作区保存.
    private final Map<DexCode.FieldRef, String> captures = new HashMap<>();
    private final DexHierarchy hierarchy = new DexHierarchy(this::node);

    // 每个匿名方法独立持有其创建点的只读绑定, 不污染其他方法的解析缓存.
    private final Map<DexCode.FieldRef, String> bound;

    // 只继承只读输入, 防止递归预览改变外层解析状态.
    DexWorkspace(DexWorkspace parent, Map<DexCode.FieldRef, String> bindings) {
        require(!parent.bound.containsValue(""));
        libraries = parent.libraries;
        localTypes = new DexDefinitionIndex(parent.localTypes);
        var scope = new HashMap<>(parent.bound);
        scope.putAll(bindings);
        bound = Map.copyOf(scope);
    }

    // 只对通过创建点验证的匿名体开放一层嵌套.
    boolean inCallback() {
        return !bound.isEmpty();
    }

    // 跨层透传仅允许已经绑定且不可变的同型局部变量.
    boolean capturedLocal(String value, String type) {
        return value.startsWith("capture") && bound.entrySet().stream()
                .anyMatch(e -> e.getKey().descriptor().equals(type) && e.getValue().equals(value));
    }

    // 仅已核准的捕获字段可以绕过普通成员查找.
    String captured(DexCode.FieldRef ref) {
        return bound.get(ref);
    }

    // 空输入仅供已解码的单方法验证使用.
    DexWorkspace(List<byte[]> files) {
        this(files, DexClassPath.empty());
    }

    // 文件列表只在本次解码期间持有.
    DexWorkspace(List<byte[]> files, DexClassPath libraries) {
        this.libraries = libraries;
        bound = Map.of();
        localTypes = new DexDefinitionIndex(files);
    }

    // 宿主有完整且无重复的工作区索引时仅加载命中条目, 仍由本库检查真实类定义.
    DexWorkspace(Function<String, Optional<byte[]>> index, DexClassPath libraries) {
        this.libraries = libraries;
        bound = Map.of();
        localTypes = new DexDefinitionIndex(index);
    }

    // 调用方只依赖唯一性结论, 不感知文件列表和宿主索引的区别.
    Optional<DexCodeReader.Definition> definition(String owner) {
        return localTypes.definition(owner);
    }

    // 外部库可能不在 APK 中, 不能因缺失而捏造声明或未知的继承边.
    private Optional<DexHierarchy.Node> node(String owner) {
        return declaredNode(owner).or(() -> platformType(owner));
    }

    // 平台父边没有成员表, 不足以证明 super 不存在其他候选.
    private Optional<DexHierarchy.Node> declaredNode(String owner) {
        var def = definition(owner);
        if (def.isPresent()) {
            return Optional.of(localTypes.metadata(owner).node());
        }
        return libraries.node(owner);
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

    // 只有调用方已验证合成保存指令时才允许非静态成员构造器.
    String constructorName(String owner, boolean capturesOuter) {
        if (!owner.contains("$")) {
            require(!capturesOuter);
            return owner.substring(owner.lastIndexOf('/') + 1);
        }
        return localMemberName(owner, owner, true, capturesOuter);
    }

    // 首个形参必须恰好写入本类唯一的合成外围字段, 不把普通用户字段折叠成隐式捕获.
    void verifyOuterCapture(String owner, DexCode code, String descriptor) {
        var member = definition(owner).flatMap(d -> d.memberClass(owner)).orElseThrow(IllegalArgumentException::new);
        require(!Modifier.isStatic(member.accessFlags()) && descriptor.equals("L" + member.enclosing() + ";"));
        captureField(owner, code, descriptor);
    }

    // 构造器声明与回调中的外围读取必须使用同一个字段.
    private DexCode.FieldRef captureField(String owner, DexCode code, String descriptor) {
        var words = code.units();
        int self = code.registers() - code.inputs();
        require(words.length >= 6 && self >= 0 && self < 15 && (words[0] & 255) == 0x5b
                && (Short.toUnsignedInt(words[0]) >>> 12) == self && (words[0] >>> 8 & 15) == self + 1);
        var ref = code.fieldRefs().get(Short.toUnsignedInt(words[1]));
        require(ref != null && owner.equals(ref.owner()) && ref.name().matches("this\\$[0-9]+")
                && descriptor.equals(ref.descriptor()));
        var fields = node(owner).orElseThrow(IllegalArgumentException::new).fields().stream()
                .filter(f -> f.name().equals(ref.name()) || (f.flags() & AccessFlags.ACC_SYNTHETIC) != 0).toList();
        require(fields.size() == 1 && fields.getFirst().name().equals(ref.name())
                && fields.getFirst().descriptor().equals(descriptor)
                && fields.getFirst().flags() == (Modifier.FINAL | AccessFlags.ACC_SYNTHETIC));
        return ref;
    }

    // 只消除唯一构造器中保存的外围实例. 方法内匿名类还要核对声明方法不是静态方法.
    String outerReceiver(DexCode.FieldRef ref) {
        return captures.computeIfAbsent(ref, this::verifyCapture);
    }

    // 注解, 保存指令和实际创建点须同时成立.
    private String verifyCapture(DexCode.FieldRef ref) {
        String owner = ref.owner();
        var def = definition(owner).orElseThrow(IllegalArgumentException::new);
        String outer = def.enclosingOwner(owner).orElseThrow(IllegalArgumentException::new);
        require(owner.startsWith(outer + "$") && ref.descriptor().equals("L" + outer + ";"));
        require(definition(outer).isPresent());
        var parent = node(outer).orElseThrow(IllegalArgumentException::new);
        require(DexMemberClass.validClassFlags(parent.flags()) && !libraries.contains(outer));
        var constructors = node(owner).orElseThrow(IllegalArgumentException::new).methods().stream()
                .filter(m -> m.name().equals("<init>")).toList();
        var original = constructors.stream().filter(m -> !DexConstructorBridge.hasMarker(m.descriptor())).toList();
        require(original.size() == 1 && original.getFirst().descriptor().startsWith("(" + ref.descriptor()));
        var constructor = original.getFirst();
        if (constructors.size() > 1) {
            require(constructors.size() == 2 && def.memberClass(owner).filter(m -> !Modifier.isStatic(m.accessFlags())
                    && m.enclosing().equals(outer)).isPresent());
            var bridge = constructors.stream().filter(m -> m != constructor).findFirst().orElseThrow();
            var target = new DexCode.Method(owner, "<init>", bridge.descriptor(), -1);
            require(bridgeDelegate(def, target).equals(constructor));
        }
        var init = def.read(owner, "<init>" + constructor.descriptor()).orElseThrow(IllegalArgumentException::new);
        require(ref.equals(captureField(owner, init, ref.descriptor())));
        boolean namedMember = def.memberClass(owner).filter(m -> !Modifier.isStatic(m.accessFlags())
                && m.enclosing().equals(outer)).isPresent();
        DexNestAccessor.verifyCapture(init, constructor.descriptor(), namedMember);
        def.enclosingMethod(owner).ifPresent(method -> {
            DexNestAccessor.verifyEnclosingMethod(parent, method);
            var creation = definition(outer).orElseThrow(IllegalArgumentException::new)
                    .read(outer, method.name() + method.descriptor()).orElseThrow(IllegalArgumentException::new);
            DexCaptureSite.verify(creation, constructor);
        });
        return type(ref.descriptor(), outer) + ".this";
    }

    // 先核准桥接体, 再按真实声明检查私有性与异常. 不能只根据访问器名称拼接源码.
    String expandAccessor(String caller, DexCode.Method target, String receiver, List<String> args) {
        String outer = target.owner();
        require(target.accessFlags() == -1 && !outer.equals(caller) && !libraries.contains(outer));
        var local = definition(caller).orElseThrow(IllegalArgumentException::new);
        String qualifier = type("L" + outer + ";", outer);
        if (receiver == null) {
            require(local.memberClass(caller).filter(m -> m.enclosing().equals(outer)).isPresent()
                    || !bound.isEmpty() && local.enclosingMethod(caller).filter(m -> m.owner().equals(outer)).isPresent());
            var hierarchy = new DexHierarchy(this::staticNode);
            verifyQualifierRoot(hierarchy, outer, caller, qualifier);
            verifyQualifierScopes(hierarchy, outer, outer, qualifier);
            receiver = qualifier;
        } else {
            require(local.enclosingOwner(caller).filter(outer::equals).isPresent() && receiver.equals(qualifier + ".this"));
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

    // 构造器只声明自身简单名. 私有成员只能在已核准的同一外围声明内引用.
    private String localMemberName(String owner, String caller, boolean constructor, boolean capturesOuter) {
        var names = new java.util.ArrayDeque<String>();
        String current = owner;
        boolean exported = true;
        // 按包级类型的规则精确比较包名, 无调用方时仍须整条声明链公开.
        boolean packageVisible = DexTypes.validOwner(caller) && DexHierarchy.visibleType(owner, caller, 0);
        boolean internal = false;
        while (current.contains("$")) {
            internal |= current.equals(caller);
            require(!libraries.contains(current));
            var def = definition(current).orElseThrow(IllegalArgumentException::new);
            var member = def.memberClass(current).orElseThrow(IllegalArgumentException::new);
            int flags = member.accessFlags();
            if ((flags & AccessFlags.ACC_ENUM) != 0) {
                // 枚举只提供引用名称, 不能还原为普通构造器或猜测缺失的父类.
                require(!constructor && names.isEmpty());
                var type = node(current).orElseThrow(IllegalArgumentException::new);
                require("java/lang/Enum".equals(type.parent()) && (type.flags() & AccessFlags.ACC_ENUM) != 0);
            }
            if (constructor && names.isEmpty()) {
                // 非静态内部类的构造器可能带合成外围参数, 不能原样发布.
                require(Modifier.isStatic(flags) != capturesOuter && !Modifier.isInterface(flags));
                require(node(current).isPresent());
            }
            exported &= Modifier.isPublic(flags);
            // 同包可引用 protected 和包级成员, 但任一层 private 都必须验证外围关系.
            packageVisible &= !Modifier.isPrivate(flags);
            require(!names.contains(member.simpleName()));
            names.addFirst(member.simpleName());
            current = member.enclosing();
            require(!libraries.contains(current) && definition(current).isPresent());
            int outer = node(current).orElseThrow(IllegalArgumentException::new).flags();
            require(DexMemberClass.validClassFlags(outer));
            exported &= Modifier.isPublic(outer);
            require(!Modifier.isInterface(outer) || Modifier.isPublic(flags) && Modifier.isStatic(flags));
        }
        require(!names.contains(current.substring(current.lastIndexOf('/') + 1)));
        if (!exported && !packageVisible && !internal && !current.equals(caller)) {
            // 兄弟成员之间不能仅凭共同前缀授予私有访问权. 对调用者也逐级证明相同的外围声明.
            require(caller != null && caller.startsWith(current + "$"));
            var anonymous = definition(caller).flatMap(d -> d.enclosingMethod(caller));
            if (anonymous.isPresent()) {
                // 仅授予匿名类对直接外围类所声明成员的访问权, 不递归猜测多层捕获.
                var method = anonymous.get();
                require(caller.startsWith(method.owner() + "$") && definition(owner).orElseThrow(IllegalArgumentException::new)
                        .memberClass(owner).filter(m -> m.enclosing().equals(method.owner())).isPresent());
                DexNestAccessor.verifyEnclosingMethod(node(method.owner()).orElseThrow(IllegalArgumentException::new), method);
            } else {
                localMemberName(caller, caller, false, false);
            }
        }
        return constructor ? names.getLast() : current.replace('/', '.') + "." + String.join(".", names);
    }

    // 泛型实参可能仅存在于注解中, 不能用方法本身的可见性代替它的可见性.
    void verifySignatureType(String owner, String caller) {
        if (owner.equals(caller) || DexGenericSignature.publicPlatformType(owner)) {
            return;
        }
        require(owner.contains("/") || !caller.contains("/"));
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        require(DexHierarchy.visibleType(owner, caller, type.flags()));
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

    // 仅当 DEX 中没有定义时补充已核对的平台继承边.
    static Optional<DexHierarchy.Node> platformType(String owner) {
        // 只补接口的种类和父边. 没有泛型替换信息时不提供擦除后的 compareTo(Object).
        if (owner.equals("java/lang/Comparable") || owner.equals("java/lang/Cloneable")
                || owner.equals("java/io/Serializable")) {
            return Optional.of(new DexHierarchy.Node(Modifier.PUBLIC | Modifier.INTERFACE | Modifier.ABSTRACT,
                    "java/lang/Object", List.of(), List.of(), List.of()));
        }
        return Optional.ofNullable(PLATFORM_PARENTS.get(owner))
                .map(parent -> new DexHierarchy.Node(Modifier.PUBLIC, parent, List.of(), List.of(), List.of()));
    }

    // 只有实际声明能证明成员类名称, 不从匿名类编号或任意美元符号推测嵌套关系.
    String type(String descriptor) {
        return type(descriptor, null);
    }

    // 方法片段知道实际调用方, 无上下文的类型查询仍然只接受公开声明.
    String type(String descriptor, String caller) {
        if (descriptor.contains("$")) {
            require(DexTypes.validType(descriptor));
            int dims = descriptor.lastIndexOf('[') + 1;
            String name = descriptor.substring(dims + 1, descriptor.length() - 1);
            if (definition(name).isPresent()) {
                return localMemberName(name, caller, false, false) + "[]".repeat(dims);
            }
            if (libraries.contains(name)) {
                return libraries.sourceName(name).orElseThrow(IllegalArgumentException::new) + "[]".repeat(dims);
            }
        }
        return DexTypedMethod.type(descriptor);
    }

    // 发布前只检查已解码的指令地址. 整数和类型化路径都要核准本类的静态限定名.
    void verifyExternal(DexCode code, String caller, Set<Integer> addresses) {
        boolean calls = libraries != DexClassPath.empty() && !code.methods().isEmpty();
        boolean qualifier = localTypes.linked && !code.fields().isEmpty();
        if (code.methods().isEmpty() && !qualifier) {
            return;
        }
        short[] words = code.units();
        for (int pc : addresses) {
            int op = words[pc] & 255;
            if (qualifier && op >= 0x60 && op <= 0x6d && code.fields().containsKey(Short.toUnsignedInt(words[pc + 1]))) {
                verifyStaticQualifier(new DexHierarchy(this::staticNode), caller, caller);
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
        if (target.name().equals("<init>") && (code.accessFlags() & 0x10000) != 0
                && !Modifier.isStatic(code.accessFlags()) && pc == DexConstructorPairs.firstCall(code.units())) {
            // 调用和受检异常已经由构造调用校验核准.
            return;
        }
        if (target.accessFlags() != -1 || !libraries.contains(owner) || definition(owner).isPresent()) {
            return;
        }
        boolean stat = op == 0x71 || op == 0x77;
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        if (target.name().equals("<init>")) {
            require((op == 0x70 || op == 0x76) && !Modifier.isAbstract(type.flags()));
        } else {
            require(op != 0x70 && op != 0x76);
            require(stat || Modifier.isInterface(type.flags()) == (op == 0x72 || op == 0x78));
        }
        var method = hierarchy.method(owner, target.name(), target.descriptor(), caller, stat)
                .orElseThrow(IllegalArgumentException::new);
        require(libraries.contains(method.owner()) && definition(method.owner()).isEmpty());
        verifyLibraryExceptions(method, code, pc);
    }

    // 自定义受检异常必须有真实的异常父链和被保护调用的显式抛出声明.
    boolean declaresCatch(DexCode.Method target, String caller, String exception) {
        if (exception.contains("$") || definition(exception).isEmpty() || definition(target.owner()).isEmpty()) {
            return false;
        }
        var type = node(exception).orElseThrow(IllegalArgumentException::new);
        require(DexHierarchy.visibleType(exception, caller, type.flags())
                && accepts("L" + exception + ";", "Ljava/lang/Exception;"));
        var declared = hierarchy.method(target.owner(), target.name(), target.descriptor(), caller, false);
        if (declared.isEmpty()) {
            return false;
        }
        var method = declared.get();
        var def = definition(method.owner()).orElseThrow(IllegalArgumentException::new);
        var metadata = localTypes.metadata(method.owner());
        return def.reader().methodAnnotations(def.entry(), metadata, method).exceptions().equals(List.of(exception));
    }

    // 使用解析后的声明而非符号引用的类名. 同一方法在不同地址的受保护范围可能不同.
    private void verifyLibraryExceptions(DexCode.Method method, DexCode code, int pc) {
        for (String thrown : libraries.exceptions(method.owner(), method.name() + method.descriptor())) {
            require(handled(code, pc, thrown));
        }
    }

    // catch-all 可能只是 finally 的清理和重抛, 不能视为消费了受检异常.
    private boolean handled(DexCode code, int pc, String thrown) {
        String actual = "L" + thrown + ";";
        if (hierarchy.assignable(actual, "Ljava/lang/RuntimeException;")
                || hierarchy.assignable(actual, "Ljava/lang/Error;")) {
            return true;
        }
        return code.exceptions().stream().anyMatch(t -> hierarchy.assignable(actual, "L" + t + ";"))
                || code.handlers().stream().anyMatch(h -> h.start() <= pc && pc < h.end() && h.type() != null
                && hierarchy.assignable(actual, "L" + h.type() + ";"));
    }

    // SSA 使用点和源码实参采用同一条可赋值规则.
    boolean accepts(String actual, String expected) {
        if (actual.equals(expected) || localTypes.linked && hierarchy.assignable(actual, expected)) {
            return true;
        }
        if (!"Ljava/lang/Number;".equals(expected) || !BOXED_NUMBERS.contains(actual)) {
            return false;
        }
        // 真实声明优先, 包括不兼容或损坏的声明. 不把该特例扩展到数组和引用汇合.
        String owner = actual.substring(1, actual.length() - 1);
        return definition(owner).isEmpty() && definition("java/lang/Number").isEmpty()
                && !libraries.contains(owner) && !libraries.contains("java/lang/Number");
    }

    // 仅在工作区内合并不同的来源. 即使未提供平台声明, Object 根上界仍可由描述符证明.
    String joinReferences(Set<String> types, String expected, String caller) {
        require(localTypes.linked && types.size() > 1);
        if (expected.equals("Ljava/lang/Object;") && types.contains(expected)) {
            return expected;
        }
        return hierarchy.joinReferences(List.copyOf(types), expected, caller).orElseThrow(IllegalArgumentException::new);
    }

    // 显式向上转型固定 Java 重载选择, 禁止用向下强转掩盖未知类型.
    String argument(DexTypedRegisters slots, int slot, String expected) {
        return argument(slots, slot, expected, null);
    }

    // 空引用在每个使用点按实际原型定型, 防止无类型 null 选中另一重载.
    String argument(DexTypedRegisters slots, int slot, String expected, String caller) {
        Integer bits = slots.sharedInteger(slot);
        if (bits != null && "IZBSC".contains(expected)) {
            String literal = DexTypedMethod.literal(expected, bits);
            return "BSC".contains(expected) ? "((" + type(expected) + ") " + literal + ")" : literal;
        }
        if (slots.isSharedNull(slot)) {
            require(expected.startsWith("L") || expected.startsWith("["));
            return "((" + type(expected, caller) + ") null)";
        }
        String actual = slots.descriptor(slot);
        String value = slots.read(slot, actual);
        if (actual.equals(expected)) {
            return value;
        }
        require(accepts(actual, expected));
        return "((" + type(expected, caller) + ") " + value + ")";
    }

    // 不跨过同名隐藏字段, 限定符仍然是 DEX 引用的接收者类型.
    DexCode.Field field(DexCode.FieldRef ref, String caller) {
        require(ref != null && DexTypes.validName(ref.name()));
        if (ref.owner().contains("$")) {
            type("L" + ref.owner() + ";", caller);
        }
        var member = hierarchy.field(ref.owner(), ref.name(), ref.descriptor(), caller, false)
                .orElseThrow(IllegalArgumentException::new);
        require((member.flags() & AccessFlags.ACC_SYNTHETIC) == 0);
        return new DexCode.Field(member.name(), member.descriptor(), Modifier.isFinal(member.flags()),
                false, false, "", Modifier.isVolatile(member.flags()));
    }

    // 静态访问需要完整的声明表, 不能把平台父边占位当作没有同名字段的证明.
    private Optional<DexHierarchy.Node> staticNode(String owner) {
        boolean local = definition(owner).isPresent();
        require(!local || !libraries.contains(owner));
        var declaration = local ? node(owner) : libraries.node(owner);
        declaration.ifPresent(type -> {
            int flags = type.flags();
            require((flags & ~(Modifier.PUBLIC | Modifier.FINAL | Modifier.ABSTRACT | Modifier.INTERFACE
                    | AccessFlags.ACC_SUPER | AccessFlags.ACC_ENUM | AccessFlags.ACC_ANNOTATION)) == 0);
            require(!Modifier.isInterface(flags) || Modifier.isAbstract(flags));
            require(!Modifier.isFinal(flags) || !Modifier.isAbstract(flags));
            require("java/lang/Object".equals(owner) == (type.parent() == null));
        });
        return declaration;
    }

    // 核准符号所有者本身, 不能改用实际声明类绕过隐藏或把二进制名猜成成员限定名.
    private void verifyStaticQualifier(DexHierarchy declarations, String owner, String caller) {
        require(owner.contains("/") || !caller.contains("/"));
        if (owner.contains("$") && definition(owner).isPresent()) {
            var member = definition(owner).flatMap(d -> d.memberClass(owner))
                    .orElseThrow(IllegalArgumentException::new);
            require((member.accessFlags() & AccessFlags.ACC_ENUM) != 0);
            verifyMemberQualifier(declarations, owner, caller, member);
            return;
        }
        String source = owner.contains("$")
                ? libraries.sourceName(owner, declarations::unshadowed).orElseThrow(IllegalArgumentException::new)
                : DexTypes.sourceName(owner);
        verifyQualifierRoot(declarations, owner, caller, source);
    }

    // 已验证的本地嵌套类也必须检查限定名首段, 防止静态调用绑定到同名字段.
    private void verifyQualifierRoot(DexHierarchy declarations, String owner, String caller, String source) {
        String root = source.split("\\.", 2)[0];
        require(!root.matches("(?:p|value)[0-9]+") && declarations.unshadowed(caller, root));
        verifyPackageRoot(owner, caller);
    }

    // 接口声明和静态访问都使用全限定名. 同包类型优先于包名, 不能让首段重新绑定为类型.
    void verifyPackageRoot(String owner, String caller) {
        int slash = owner.indexOf('/');
        if (slash < 0) {
            require(!caller.contains("/"));
            return;
        }
        String peer = caller.substring(0, caller.lastIndexOf('/') + 1) + owner.substring(0, slash);
        require(!peer.equals(caller) && definition(peer).isEmpty() && !libraries.contains(peer));
    }

    // 发射时可能为读取结果声明局部变量, 数组也必须核准引用元素类型.
    private void verifyStaticFieldType(String descriptor, String caller) {
        int start = descriptor.lastIndexOf('[') + 1;
        if (descriptor.charAt(start) != 'L') {
            return;
        }
        String owner = descriptor.substring(start + 1, descriptor.length() - 1);
        require(owner.contains("/") || !caller.contains("/"));
        var type = staticNode(owner);
        require(type.isPresent() ? DexHierarchy.visibleType(owner, caller, type.get().flags())
                : DexGenericSignature.publicPlatformType(owner));
        if (owner.contains("$") && definition(owner).isPresent()) {
            require((type.orElseThrow(IllegalArgumentException::new).flags() & AccessFlags.ACC_ENUM) != 0);
            type(descriptor, caller);
        } else {
            require(!owner.contains("$") || libraries.sourceName(owner).isPresent());
        }
    }

    // 静态读写共用声明核准. 保留 final 供写入检查, 不能让 javac 把外部读取改成常量加载.
    DexCode.Field staticField(DexCode.FieldRef ref, String caller) {
        require(ref != null && DexTypes.validOwner(ref.owner()) && DexTypes.validOwner(caller));
        var declarations = new DexHierarchy(this::staticNode);
        var member = declarations.field(ref.owner(), ref.name(), ref.descriptor(), caller, true)
                .orElseThrow(IllegalArgumentException::new);
        verifyStaticQualifier(declarations, ref.owner(), caller);
        String descriptor = member.descriptor();
        int flags = member.flags();
        int declaring = staticNode(member.owner()).orElseThrow(IllegalArgumentException::new).flags();
        // SDK 不经过 DEX 的字段分组校验, 必须排除方法标记和非法的接口字段.
        if ((flags & AccessFlags.ACC_ENUM) != 0) {
            require((declaring & AccessFlags.ACC_ENUM) != 0 && descriptor.equals("L" + member.owner() + ";")
                    && flags == (Modifier.PUBLIC | Modifier.STATIC | Modifier.FINAL | AccessFlags.ACC_ENUM));
        } else {
            require((flags & ~Modifier.fieldModifiers()) == 0);
            require(!Modifier.isInterface(declaring) || flags == (Modifier.PUBLIC | Modifier.STATIC | Modifier.FINAL));
        }
        verifyStaticFieldType(descriptor, caller);
        boolean isFinal = Modifier.isFinal(flags);
        require(!isFinal || member.owner().equals(caller) || member.runtimeValue()
                || descriptor.length() > 1 && !descriptor.equals("Ljava/lang/String;"));
        return new DexCode.Field(member.name(), descriptor, isFinal, true, false, "", Modifier.isVolatile(flags));
    }

    // 具名静态成员类需要同时证明源码名称, 限定名首段和实际方法声明.
    void verifyStaticMember(DexCode.Method method, String caller) {
        String owner = method.owner();
        var def = definition(owner).orElseThrow(IllegalArgumentException::new);
        var member = def.memberClass(owner).orElseThrow(IllegalArgumentException::new);
        require(Modifier.isStatic(member.accessFlags()) && !libraries.contains(owner)
                && (member.accessFlags() & AccessFlags.ACC_ENUM) == 0);
        verifyMemberQualifier(new DexHierarchy(this::staticNode), owner, caller, member);
        var body = def.read(owner, method.name() + method.descriptor()).orElseThrow(IllegalArgumentException::new);
        require(Modifier.isStatic(body.accessFlags()) && body.signature().isEmpty() && body.exceptions().isEmpty());
    }

    // 表达式首段也可绑定到外围类及其继承字段. 逐层核对具名成员, 不靠截断二进制名猜测作用域.
    private void verifyQualifierScopes(DexHierarchy declarations, String owner, String scope, String source) {
        while (true) {
            verifyQualifierRoot(declarations, owner, scope, source);
            if (!scope.contains("$")) {
                return;
            }
            scope = definition(scope).orElseThrow(IllegalArgumentException::new).memberClass(scope)
                    .orElseThrow(IllegalArgumentException::new).enclosing();
        }
    }

    // 成员枚举常量和静态方法共用限定名检查, 不允许中间段被同名字段遮蔽.
    private void verifyMemberQualifier(DexHierarchy declarations, String owner, String caller, DexMemberClass member) {
        String source = type("L" + owner + ";", caller);
        verifyQualifierScopes(declarations, owner, caller, source);
        // 作为表达式时中间段也可能绑定到字段, 即使该字段上恰好有同名可调用方法.
        while (true) {
            String enclosing = member.enclosing();
            require(declarations.unshadowed(enclosing, member.simpleName()));
            if (!enclosing.contains("$")) {
                break;
            }
            member = definition(enclosing).flatMap(d -> d.memberClass(enclosing)).orElseThrow(IllegalArgumentException::new);
        }
    }

    // 已有声明时必须核对分派, 不允许把缺失或私有方法当成外部 API.
    void verifyCall(DexCode.Method target, String caller, int op, DexCode code, int pc) {
        if (target.accessFlags() != -1 || definition(target.owner()).isEmpty()) {
            return;
        }
        boolean stat = op == 0x71 || op == 0x77;
        var type = node(target.owner()).orElseThrow(IllegalArgumentException::new);
        require(stat || Modifier.isInterface(type.flags()) == (op == 0x72 || op == 0x78));
        var method = hierarchy.method(target.owner(), target.name(), target.descriptor(), caller, stat)
                .orElseThrow(IllegalArgumentException::new);
        require((method.accessFlags() & (AccessFlags.ACC_SYNTHETIC | AccessFlags.ACC_BRIDGE)) == 0);
        if (libraries.contains(method.owner()) && definition(method.owner()).isEmpty()) {
            verifyLibraryExceptions(method, code, pc);
        }
    }

    // 接收者的 this 身份由解码器证明. 此处仅验证 super 的直接父边和实际实现.
    void verifySuperCall(DexCode.Method target, String caller) {
        superExceptions(target, caller);
    }

    // 发布阶段必须沿用同一分派结果, 不能读取符号所有者上不存在的异常表.
    private List<String> superExceptions(DexCode.Method target, String caller) {
        require(definition(caller).isPresent());
        var method = new DexHierarchy(this::declaredNode).superMethod(target, caller)
                .orElseThrow(IllegalArgumentException::new);
        String owner = method.owner();
        String key = method.name() + method.descriptor();
        var def = definition(owner);
        if (def.isPresent()) {
            var body = def.get().read(owner, key).orElseThrow(IllegalArgumentException::new);
            require(body.accessFlags() == method.accessFlags() && body.signature().isEmpty());
            return body.exceptions();
        }
        require(libraries.contains(owner));
        return libraries.exceptions(owner, key);
    }

    // 构造器不继承, 直接在唯一父类中核准完整原型, 访问权限和异常声明.
    void verifySuperConstructor(DexCode.Method target, String caller, DexCode code, int pc) {
        require(target != null && target.name().equals("<init>") && target.descriptor().endsWith(")V")
                && target.accessFlags() == -1 && !target.owner().equals(caller));
        String parent = target.owner();
        // 整类读取直接解码 code_item, 即使目标是 Object 也必须先核对调用方的直接父边.
        if (localTypes.linked) {
            require(definition(caller).isPresent()
                    && parent.equals(declaredNode(caller).orElseThrow(IllegalArgumentException::new).parent()));
        }
        if (parent.equals("java/lang/Object")) {
            require(target.descriptor().equals("()V"));
            return;
        }
        require(!parent.contains("$"));
        var type = declaredNode(parent).orElseThrow(IllegalArgumentException::new);
        require(!Modifier.isInterface(type.flags()) && !Modifier.isFinal(type.flags())
                && DexHierarchy.visibleType(parent, caller, type.flags()));
        var matches = type.methods().stream().filter(m -> m.name().equals("<init>")
                && m.descriptor().equals(target.descriptor())).toList();
        require(matches.size() == 1);
        int flags = matches.getFirst().accessFlags();
        // 单方法验证没有调用方的层级信息, 只沿用公开无参构造器的受限入口.
        require(localTypes.linked || target.descriptor().equals("()V") && Modifier.isPublic(flags));
        require(DexConstructorPairs.validFlags(flags) && (flags & AccessFlags.ACC_SYNTHETIC) == 0
                && (Modifier.isProtected(flags) || DexHierarchy.visibleType(parent, caller, flags)));
        String key = "<init>" + target.descriptor();
        var def = definition(parent);
        List<String> exceptions;
        if (def.isPresent()) {
            var body = def.get().read(parent, key).orElseThrow(IllegalArgumentException::new);
            require(body.accessFlags() == flags && body.signature().isEmpty());
            exceptions = body.exceptions();
        } else {
            exceptions = libraries.exceptions(parent, key);
        }
        for (String thrown : exceptions) {
            require(handled(code, pc, thrown));
        }
    }

    // 仅在同一已证明的外围类中消除桥接, 不把非法标记名传入普通 Java 类型解析.
    void verifyBridge(DexCode.Method target, String caller, DexCode code, int pc) {
        String owner = target.owner();
        var def = definition(owner).orElseThrow(IllegalArgumentException::new);
        var member = def.memberClass(owner).orElseThrow(IllegalArgumentException::new);
        require((member.accessFlags() & AccessFlags.ACC_ENUM) == 0);
        require(Modifier.isStatic(member.accessFlags()) && (member.enclosing().equals(caller)
                || definition(caller).flatMap(d -> d.memberClass(caller)).filter(m -> m.enclosing().equals(owner)).isPresent()));
        var method = bridgeDelegate(def, target);
        var body = def.read(owner, "<init>" + method.descriptor()).orElseThrow(IllegalArgumentException::new);
        require(body.signature().isEmpty() && body.accessFlags() == method.accessFlags());
        for (String thrown : body.exceptions()) {
            require(handled(code, pc, thrown));
        }
    }

    // 只有空标记类型和逐字转发均获验证, 才能将两个入口视为同一个构造器.
    private DexCode.Method bridgeDelegate(DexCodeReader.Definition def, DexCode.Method target) {
        String owner = target.owner();
        String marker = DexConstructorBridge.marker(target);
        localTypes.verifyMarker(marker);
        var bridge = def.read(owner, "<init>" + target.descriptor()).orElseThrow(IllegalArgumentException::new);
        return DexConstructorBridge.delegate(bridge, target);
    }

    // 构造器不能继承. 调用方和声明类不同的情况下只接受可访问的直接构造器.
    void verifyConstructor(DexCode.Method target, String caller) {
        if (definition(target.owner()).isEmpty()) {
            return;
        }
        var type = node(target.owner()).orElseThrow(IllegalArgumentException::new);
        require((type.flags() & (Modifier.ABSTRACT | Modifier.INTERFACE | AccessFlags.ACC_ENUM)) == 0);
        require(hierarchy.method(target.owner(), "<init>", target.descriptor(), caller, false).isPresent());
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
            require(Modifier.isStatic(flags)
                    && (flags & (Modifier.ABSTRACT | Modifier.INTERFACE | AccessFlags.ACC_ENUM)) == 0);
            String descriptor = "L" + owner + ";";
            type(descriptor, caller);
            return descriptor;
        }
        require(anonymousCandidate(owner, caller));
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        require((type.flags() & ~Modifier.FINAL) == 0 && "java/lang/Object".equals(type.parent())
                && type.interfaces().size() == 1 && definition(owner).isPresent() && !libraries.contains(owner));
        String contract = type.interfaces().getFirst();
        require(definition(contract).isEmpty());
        if (contract.equals("java/util/Iterator")) {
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
        require(init.accessFlags() == 0x10000 && run.accessFlags() == Modifier.PUBLIC);
        require(init.exceptions().isEmpty() && run.exceptions().isEmpty());
        require(descriptor.startsWith("L") && DexTypes.validType(descriptor));
        if (expression.equals("this")) {
            var enclosing = def.enclosingMethod(owner).orElseThrow(IllegalArgumentException::new);
            require(enclosing.owner().equals(caller) && methodKey.equals(enclosing.name() + enclosing.descriptor()));
            require(descriptor.equals("L" + caller + ";") && field.name().matches("this\\$[0-9]+"));
            DexCapturedAction.verifyConstructor(init, id);
            outerReceiver(new DexCode.FieldRef(owner, field.name(), descriptor));
            return DexCapturedAction.renderOuter(owner, run, this);
        }
        int kind = declaredNode(descriptor.substring(1, descriptor.length() - 1))
                .filter(n -> Modifier.isInterface(n.flags())).isPresent() ? 0x72 : 0x6e;
        for (var call : run.methods().values()) {
            verifyCall(call, owner, kind, run, -1);
            verifyExternalCall(run, owner, call, kind, -1);
        }
        return DexCapturedAction.render(owner, init, run, id, descriptor, expression, kind);
    }
}
