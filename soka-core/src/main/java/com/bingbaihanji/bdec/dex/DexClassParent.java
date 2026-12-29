package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.nio.BufferUnderflowException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** 核准普通父类, 跨库 Android 父链和平台异常的继承声明. */
final class DexClassParent {
    // 仅核对平台异常的固定直接父边, 每一层实际声明均须来自外部索引.
    private static final Map<String, String> EXCEPTION_PARENTS = Map.of(
            "java/lang/RuntimeException", "java/lang/Exception", "java/lang/Exception", "java/lang/Throwable",
            "java/lang/Error", "java/lang/Throwable", "java/lang/Throwable", "java/lang/Object");
    // 桥接, 合成和可变参数方法不能仅用擦除原型证明源码分派.
    private static final int UNSUPPORTED = AccessFlags.ACC_BRIDGE | AccessFlags.ACC_SYNTHETIC | AccessFlags.ACC_VARARGS;

    // 校验过程不保留工作区或类布局.
    private DexClassParent() {
        throw new AssertionError();
    }

    /** 继承方法和类型投影必须来自同一次父类验证. */
    record Verified(Map<String, DexClassLayout.Method> inherited, DexClassProjection projection,
                    Map<String, String> bridges) {}

    /** 验证非 Object 直接父类, 无法证明源码继承安全时抛出 IllegalArgumentException. */
    static Verified verify(String owner, DexWorkspace workspace, DexClassLayout layout) {
        require(DexTypes.validOwner(owner) && workspace != null && layout != null);
        String parent = layout.parent();
        require(DexTypes.validOwner(parent) && (!parent.contains("$") || parent.equals(DexSavedStateParent.BASE))
                && !parent.equals(owner)
                && !parent.equals("java/lang/Object") && !owner.equals("java/lang/Object")
                && !Modifier.isInterface(layout.flags())
                && !layout.contracts().contains(parent));
        try {
            workspace.verifyPackageRoot(parent, owner);
            if (DexAndroidParent.supports(parent) || parent.equals("java/lang/Thread")) {
                DexAndroidParent.verify(owner, workspace, layout);
                verifyConstructors(owner, workspace, layout);
                return new Verified(Map.of(), null, Map.of());
            }
            var local = workspace.definition(parent);
            if (local.isEmpty()) {
                return verifyException(owner, workspace, layout);
            }
            var base = workspace.analysis(parent).layout;
            // 参数化父类必须由子类的实际继承签名证明, 不能把缺失签名当作原样转发.
            var projection = layout.header().signature().isEmpty() ? null
                    : DexClassProjection.superclass(owner, workspace, layout);
            require(DexHierarchy.visibleType(parent, owner, base.flags()) && "java/lang/Object".equals(base.parent()));
            var member = layout.header().member();
            boolean enclosing = member != null && parent.equals(member.enclosing());
            if (enclosing) {
                verifyEnclosing(owner, layout, base);
            } else if (layout.header().capturesOuter()) {
                verifyMemberBase(owner, workspace, layout, base);
            } else {
                require((base.flags() & ~Modifier.PUBLIC) == 0 && base.contracts().isEmpty()
                        && (projection != null || DexClassHeader.EMPTY.equals(base.header())));
            }
            var bridges = DexCovariantBridge.verify(owner, workspace, layout);
            var inherited = verifyMembers(owner, layout, base, projection, bridges);
            if (enclosing || layout.header().capturesOuter()) {
                require(bridges.isEmpty() && inherited.values().stream().noneMatch(m -> Modifier.isAbstract(m.flags())));
            }
            if (enclosing) {
                if (DexIterableContract.matches(base)) {
                    DexIterableContract.verifyChild(parent, workspace, base, layout);
                } else {
                    DexClassContracts.verifyContracts(owner, workspace, layout, inherited, base.contracts());
                }
            }
            // 父类即使有匹配的构造器声明, 也不能缺少通向 Object 的初始化调用.
            verifyConstructors(parent, workspace, base);
            verifyConstructors(owner, workspace, layout);
            return new Verified(inherited, projection, bridges);
        } catch (IndexOutOfBoundsException | BufferUnderflowException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    // 具体非静态成员可以实现另一顶级抽象类的契约. 父类的合成访问器必须逐条核验, 不能视作实例实现.
    private static void verifyMemberBase(String owner, DexWorkspace workspace, DexClassLayout layout,
                                         DexClassLayout base) {
        var member = layout.header().member();
        require(member.matches(owner, layout.flags()) && !Modifier.isAbstract(layout.flags())
                && workspace.definition(member.enclosing()).orElseThrow(IllegalArgumentException::new)
                        .declaresMember(owner)
                && layout.header().signature().isEmpty() && layout.contracts().isEmpty()
                && base.flags() == (Modifier.PUBLIC | Modifier.ABSTRACT) && base.header().member() == null
                && base.header().signature().isEmpty() && base.contracts().isEmpty());
        for (var method : base.methods()) {
            String name = method.key().substring(0, method.key().indexOf('('));
            if (DexNestAccessor.matches(name)) {
                var alias = workspace.accessorName(layout.parent(), name,
                        method.proto().descriptorString(), method.flags());
                require(layout.methods().stream().noneMatch(m -> m.key().startsWith(alias + "(")));
                workspace.verifyAccessorDeclaration(layout.parent(), method, base.reader().apply(method));
            }
        }
    }

    // 只接受同一棵声明树中双向登记的静态具体成员. 外围类与成员必须一起通过整类验证.
    private static void verifyEnclosing(String owner, DexClassLayout layout, DexClassLayout base) {
        require(Modifier.isStatic(layout.header().member().accessFlags()) && !Modifier.isAbstract(layout.flags())
                && layout.header().signature().isEmpty() && layout.contracts().isEmpty());
        require((base.flags() & ~(Modifier.PUBLIC | Modifier.ABSTRACT)) == 0
                && base.header().member() == null
                && (base.header().signature().isEmpty() || DexIterableContract.matches(base))
                && base.header().members().contains(owner));
    }

    // 只允许平台声明完整的非泛型异常链. 不从内置的可赋值父边推测构造器和继承成员.
    private static Verified verifyException(String owner, DexWorkspace workspace, DexClassLayout layout) {
        require(layout.header().signature().isEmpty() && layout.header().member() == null
                && layout.contracts().isEmpty() && !Modifier.isAbstract(layout.flags()));
        var inherited = new HashSet<String>();
        String current = layout.parent();
        require(EXCEPTION_PARENTS.containsKey(current));
        while (true) {
            require(workspace.libraryContains(current) && workspace.definition(current).isEmpty());
            var type = workspace.node(current).orElseThrow(IllegalArgumentException::new);
            require((type.flags() & ~AccessFlags.ACC_SUPER) == Modifier.PUBLIC);
            type.fields().forEach(field -> inherited.add(field.name()));
            type.methods().forEach(method -> inherited.add(method.name()));
            if (current.equals("java/lang/Object")) {
                require(type.parent() == null && type.interfaces().isEmpty());
                break;
            }
            String expected = EXCEPTION_PARENTS.get(current);
            require(expected != null && expected.equals(type.parent()));
            require(type.interfaces().isEmpty() || current.equals("java/lang/Throwable")
                    && type.interfaces().equals(List.of("java/io/Serializable")));
            current = expected;
        }
        // 对同名字段, 重载或覆盖一律回退, 不以擦除签名猜测源级绑定.
        for (var field : layout.fields()) {
            require(!inherited.contains(field.name()));
        }
        for (var method : layout.methods()) {
            String name = method.key().substring(0, method.key().indexOf('('));
            require((method.flags() & UNSUPPORTED) == 0 && (name.equals("<init>") || !inherited.contains(name)));
        }
        verifyConstructors(owner, workspace, layout);
        return new Verified(Map.of(), null, Map.of());
    }

    // 字段隐藏可能改变源码绑定. 方法按 Java 签名定位, 再对照包含返回类型的完整原型.
    private static Map<String, DexClassLayout.Method> verifyMembers(String owner, DexClassLayout layout,
            DexClassLayout base, DexClassProjection projection, Map<String, String> bridges) {
        var fields = new HashSet<String>();
        for (var field : base.fields()) {
            // 私有静态字段不参与子类实例参数化, 仍然在下方检查同名冲突.
            require(field.sourceType().isEmpty() || layout.header().capturesOuter()
                    && Modifier.isPrivate(field.flags()) && Modifier.isStatic(field.flags()));
            fields.add(field.name());
        }
        for (var field : layout.fields()) {
            require(!fields.contains(field.name()));
        }
        var inherited = new HashMap<String, DexClassLayout.Method>();
        var constructors = new HashSet<Integer>();
        for (var method : base.methods()) {
            if (layout.header().capturesOuter()
                    && DexNestAccessor.matches(method.key().substring(0, method.key().indexOf('(')))) {
                continue;
            }
            require((method.flags() & UNSUPPORTED) == 0);
            if (!method.annotations().signature().isEmpty()) {
                require(projection != null && !method.key().startsWith("<") && !Modifier.isStatic(method.flags()));
                DexGenericSignature.parse(method.annotations().signature(), method.proto(),
                        projection.variables(), name -> -1);
            }
            if (method.key().startsWith("<init>(")) {
                // 同元数构造器可能让源码实参重新选择重载.
                require(constructors.add(method.proto().parameterCount()));
            } else if (!method.key().equals("<clinit>()V")) {
                inherited.put(DexClassLayout.Method.inheritedKey(method.key()), method);
            }
        }
        var unmatched = new HashMap<>(bridges);
        for (var method : layout.methods()) {
            String name = method.key().substring(0, method.key().indexOf('('));
            if (DexNestAccessor.matches(name)) {
                String alias = DexNestAccessor.aliasName(name);
                require(base.methods().stream().noneMatch(m -> m.key().startsWith(alias + "(")));
                continue;
            }
            if (method.key().startsWith("<") || DexCovariantBridge.bridge(method.flags())) {
                continue;
            }
            var previous = inherited.remove(DexClassLayout.Method.inheritedKey(method.key()));
            if (previous == null) {
                continue;
            }
            int flags = previous.flags();
            // 只接纳精确实例覆盖, 泛型覆盖还需逐字核对签名.
            require(!Modifier.isFinal(flags) && !Modifier.isStatic(flags)
                    && (method.flags() & (Modifier.STATIC | UNSUPPORTED)) == 0
                    && (Modifier.isProtected(flags) || DexHierarchy.visibleType(layout.parent(), owner, flags))
                    && visibility(method.flags()) >= visibility(flags)
                    && previous.key().equals(unmatched.getOrDefault(method.key(), method.key()))
                    && method.annotations().signature().equals(previous.annotations().signature())
                    && method.annotations().exceptions().isEmpty());
            unmatched.remove(method.key());
        }
        require(unmatched.isEmpty());
        return Map.copyOf(inherited);
    }

    // 按 Java 覆盖允许的可见性顺序比较, 不能直接比较修饰符位值.
    static int visibility(int flags) {
        if (Modifier.isPublic(flags)) {
            return 3;
        }
        if (Modifier.isProtected(flags)) {
            return 2;
        }
        return Modifier.isPrivate(flags) ? 0 : 1;
    }

    // 逐个核对实际 super 调用, 不用某个可访问的无参构造器替代调用点证据.
    private static void verifyConstructors(String owner, DexWorkspace workspace, DexClassLayout layout) {
        // 线程桥的专用校验同时证明唯一私有构造器, 外围捕获和 Thread 的无参父调用.
        if (layout.parent().equals("java/lang/Thread")) {
            var bridges = layout.methods().stream().filter(m -> DexConstructorBridge.hasMarker(m.key())).toList();
            require(bridges.size() == 1);
            var target = new DexCode.Method(owner, "<init>", bridges.getFirst().proto().descriptorString(), -1);
            require(!workspace.libraryContains(DexConstructorBridge.marker(target)));
            DexConstructorBridge.verifyThread(workspace, target, layout.header().member().enclosing());
            return;
        }
        boolean found = false;
        for (var method : layout.methods()) {
            if (!method.key().startsWith("<init>(")) {
                continue;
            }
            // 合成桥委托给本类真实构造器, 由整类组装逐条核验, 本身不能充当父构造调用证据.
            if (DexConstructorBridge.hasMarker(method.key())) {
                var member = layout.header().member();
                require(member != null && Modifier.isStatic(member.accessFlags()));
                if (layout.parent().equals(DexSavedStateParent.BASE)) {
                    var target = new DexCode.Method(owner, "<init>", method.proto().descriptorString(), -1);
                    require(method.proto().parameterCount() == 2
                            && method.key().startsWith("<init>(Landroid/os/Parcel;")
                            && member.matches(owner, layout.flags())
                            && !workspace.libraryContains(DexConstructorBridge.marker(target)));
                    DexConstructorBridge.verifyDeclaration(owner, workspace, layout, method);
                } else {
                    require(layout.parent().equals(member.enclosing()));
                }
                continue;
            }
            // 父类不会经过当前整类的发射循环, 必须另行证明接收者是 this, 参数字数和赋值顺序正确.
            if (layout.parent().equals("java/lang/Object")) {
                require(workspace.analysis(owner).body(method).preview().isPresent());
                found = true;
                continue;
            }
            // 派生声明也可用独立布局检查, 只有当前分析会话自己创建的声明才能复用方法缓存.
            var analysis = workspace.analysis(owner);
            var code = layout == analysis.layout ? analysis.body(method).code : layout.reader().apply(method);
            int pc = DexConstructorPairs.firstCall(code.units());
            require(pc >= 0);
            var target = code.methods().get(Short.toUnsignedInt(code.units()[pc + 1]));
            require(target != null);
            if (owner.equals(target.owner()) && DexAndroidParent.supports(layout.parent())) {
                // 同类委托必须到达已验证的真实父构造器, 不用另一个无关构造器替代链终点.
                require(workspace.analysis(owner).body(method).preview().isPresent());
                continue;
            }
            require(layout.parent().equals(target.owner()));
            workspace.verifySuperConstructor(target, owner, code, pc);
            found = true;
        }
        require(found);
    }
}
