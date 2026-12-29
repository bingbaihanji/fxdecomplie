package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 请求内的类型解析与源码可见性. 普通赋值可使用已知平台父边, 声明核验只认实际定义. */
final class DexTypeVisibility {
    // APK 不含启动类路径. 仅补充本地 Android 35 android.jar 核对过的直接父类边, 不虚构成员.
    private static final Map<String, String> PLATFORM_PARENTS = Map.of(
            "android/webkit/WebView", "android/widget/AbsoluteLayout",
            "android/widget/AbsoluteLayout", "android/view/ViewGroup",
            "android/view/ViewGroup", "android/view/View",
            "android/view/View", "java/lang/Object",
            "java/lang/RuntimeException", "java/lang/Exception",
            "java/lang/Exception", "java/lang/Throwable",
            "java/lang/Throwable", "java/lang/Object");
    // 用于精确的 Number 赋值和泛型重载排除, 不向层级图注入方法或公共父类型.
    static final Set<String> BOXED_NUMBERS = Set.of("Ljava/lang/Integer;", "Ljava/lang/Long;",
            "Ljava/lang/Short;", "Ljava/lang/Byte;", "Ljava/lang/Double;", "Ljava/lang/Float;");

    // 三种解析路径共享同一份唯一性索引与额度, 层级遍历状态只属于当前查询.
    final DexDefinitionIndex localTypes;
    final DexClassPath libraries;
    final DexHierarchy hierarchy = new DexHierarchy(this::node);

    // 绑定本次查询的本地与外部声明.
    DexTypeVisibility(DexDefinitionIndex localTypes, DexClassPath libraries) {
        this.localTypes = localTypes;
        this.libraries = libraries;
    }

    // 调用方只依赖唯一性结论, 不感知文件列表和宿主索引的区别.
    Optional<DexCodeReader.Definition> definition(String owner) {
        return localTypes.definition(owner);
    }

    // 外部库可能不在 APK 中, 不能因缺失而捏造声明或未知的继承边.
    Optional<DexHierarchy.Node> node(String owner) {
        return declaredNode(owner).or(() -> platformType(owner));
    }

    // 平台父边没有成员表, 不足以证明 super 不存在其他候选.
    Optional<DexHierarchy.Node> declaredNode(String owner) {
        var def = definition(owner);
        if (def.isPresent()) {
            return Optional.of(localTypes.metadata(owner).node());
        }
        return libraries.node(owner);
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

    // 只有调用方已验证合成保存指令时才允许非静态成员构造器.
    String constructorName(String owner, boolean capturesOuter) {
        if (!owner.contains("$")) {
            require(!capturesOuter);
            return owner.substring(owner.lastIndexOf('/') + 1);
        }
        return localMemberName(owner, owner, true, capturesOuter);
    }

    // 只有直接外围类能隐式提供 this. 双向核对成员目录和外围注解, 不从名称推断捕获关系.
    void verifyMemberAllocation(String owner, String caller, DexMemberClass member) {
        require(caller.equals(member.enclosing()) && !Modifier.isStatic(member.accessFlags())
                && !libraries.contains(owner) && !libraries.contains(caller));
        var outer = definition(caller).orElseThrow(IllegalArgumentException::new);
        var inner = definition(owner).orElseThrow(IllegalArgumentException::new);
        var type = declaredNode(owner).orElseThrow(IllegalArgumentException::new);
        require(member.matches(owner, type.flags()) && outer.declaresMember(owner)
                && outer.reader().classSignature(outer.entry()).isEmpty()
                && inner.reader().classSignature(inner.entry()).isEmpty());
        require(type.interfaces().isEmpty());
        if ("java/lang/Thread".equals(type.parent())) {
            // 私有线程仍须由真实库声明和空标记桥共同证明.
            require(!caller.contains("$") && Modifier.isPrivate(member.accessFlags())
                    && definition(type.parent()).isEmpty() && libraries.node(type.parent()).isPresent()
                    && !libraries.genericMethod(type.parent(), "<init>()V"));
        } else {
            require(!Modifier.isPrivate(member.accessFlags()) && type.parent() != null);
            if (!"java/lang/Object".equals(type.parent())) {
                var parent = definition(type.parent()).orElseThrow(IllegalArgumentException::new);
                require(!libraries.contains(type.parent()) && parent.reader().classSignature(parent.entry()).isEmpty());
            }
        }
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
}
