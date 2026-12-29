package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.reflect.Modifier;
import java.nio.BufferUnderflowException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 单次类声明校验的接口图, 只合并本地可见的朴素抽象方法. */
final class DexClassContracts {
    // 直接接口为第一层, 限制任意继承路径的长度.
    private static final int MAX_DEPTH = 32;
    // 接口只声明公开抽象方法.
    private static final int DECLARATION = Modifier.PUBLIC | Modifier.ABSTRACT;
    // 复用请求内的唯一定义查找和限定名检查.
    private final DexWorkspace workspace;
    // 当前路径用于识别环, 不将已完成的菱形祖先当成回边.
    private final Set<String> active = new HashSet<>();
    // 每条新路径仍需核准可见性和总深度.
    private final Map<String, Verified> completed = new HashMap<>();
    // 键为方法名和参数描述符, 值为含返回类型的完整方法键.
    private final Map<String, String> requirements = new HashMap<>();
    // 与层级查询一样限制整张图的边和成员总量, 重复继承边也计入预算.
    private int remainingEdges = 512;
    private int remainingMethods = 8192;

    /** 已验证接口的访问标志及从该接口起算的最长路径长度. */
    private record Verified(int flags, int height) {}

    // 每次校验单独持有遍历状态, 不跨工作区缓存.
    private DexClassContracts(DexWorkspace workspace) {
        this.workspace = workspace;
    }

    /** 验证直接及继承契约, 无法证明时拒绝整个声明. */
    static void verify(String owner, DexWorkspace workspace, DexClassLayout layout) {
        verify(owner, workspace, layout, Map.of());
    }

    // 只把未被覆盖的父类方法与子类自己的声明合并, 抽象子类也不能忽略已有实现与契约的冲突.
    static void verify(String owner, DexWorkspace workspace, DexClassLayout layout,
                       Map<String, DexClassLayout.Method> inherited) {
        verifyContracts(owner, workspace, layout, inherited, List.of());
    }

    // 具体成员子类还须兑现外围父类延后的接口义务. 重新按子类可见性核验整张接口图.
    static void verifyContracts(String owner, DexWorkspace workspace, DexClassLayout layout,
                                Map<String, DexClassLayout.Method> inherited, List<String> parentContracts) {
        require(DexTypes.validOwner(owner) && workspace != null && layout != null);
        require(parentContracts.isEmpty() || layout.contracts().isEmpty());
        var contracts = parentContracts.isEmpty() ? layout.contracts() : parentContracts;
        if (contracts.isEmpty()) {
            return;
        }
        require(layout.header().signature().isEmpty());
        var graph = new DexClassContracts(workspace);
        graph.active.add(owner);
        try {
            // 同一父列表不能重复声明接口, 不同分支可以共享祖先.
            var direct = new HashSet<String>();
            for (String contract : contracts) {
                require(direct.add(contract));
                graph.visit(owner, contract, 1);
            }
            graph.checkMethods(layout, inherited);
        } catch (IndexOutOfBoundsException | BufferUnderflowException invalid) {
            throw new IllegalArgumentException("接口声明数据不完整", invalid);
        }
    }

    // 每条边独立核准访问权限, 仅在整条父链验证完毕后复用节点.
    private int visit(String caller, String contract, int depth) {
        remainingEdges--;
        require(depth <= MAX_DEPTH && remainingEdges >= 0);
        require(DexTypes.validOwner(contract));
        boolean member = contract.contains("$");
        require(!member || depth == 1);
        workspace.verifyPackageRoot(contract, caller);
        var known = completed.get(contract);
        if (known != null) {
            // 同一祖先可能先从短路径到达, 复用时不能漏算它自己的父链.
            require(depth - 1 + known.height() <= MAX_DEPTH);
            require(DexHierarchy.visibleType(contract, caller, known.flags()));
            return known.height();
        }
        require(active.add(contract));
        var node = member ? memberInterface(caller, contract) : plainInterface(contract);
        require(DexHierarchy.visibleType(contract, caller, node.flags()));
        merge(node);
        int height = 1;
        for (String parent : node.interfaces()) {
            height = Math.max(height, 1 + visit(contract, parent, depth + 1));
        }
        active.remove(contract);
        completed.put(contract, new Verified(node.flags(), height));
        return height;
    }

    // 顶级接口只使用 DEX 中的完整声明.
    private DexHierarchy.Node plainInterface(String contract) {
        var def = workspace.definition(contract).orElseThrow(IllegalArgumentException::new);
        return def.reader().plainInterface(def.entry());
    }

    // 公开依赖与同一外围声明内的静态兄弟成员使用不同的可见性证据.
    private DexHierarchy.Node memberInterface(String caller, String contract) {
        var impl = workspace.analysis(caller).layout;
        if (DexAndroidParent.supports(impl.parent()) && contract.startsWith("android/")) {
            return platformInterface(caller, contract);
        }
        if (DexAndroidParent.supports(impl.parent()) && (contract.startsWith("androidx/")
                || impl.header().member() == null)) {
            return publicInterface(caller, contract);
        }
        var member = impl.header().member();
        require(member != null && Modifier.isStatic(member.accessFlags()) && !Modifier.isInterface(impl.flags()));
        var outer = workspace.analysis(member.enclosing()).layout;
        require(outer.header().members().contains(caller) && outer.header().members().contains(contract));
        var base = workspace.analysis(contract).layout;
        var header = base.header();
        require(header.member() != null && member.enclosing().equals(header.member().enclosing())
                && header.signature().isEmpty() && header.members().isEmpty() && base.contracts().isEmpty()
                && (base.flags() & ~Modifier.PUBLIC) == (Modifier.INTERFACE | Modifier.ABSTRACT));
        for (var method : base.methods()) {
            require(method.offset() == 0 && method.annotations().equals(DexAnnotationReader.Annotations.EMPTY));
        }
        return workspace.node(contract).orElseThrow(IllegalArgumentException::new);
    }

    // SDK 成员接口必须双向登记且只声明普通抽象方法. 每项义务都交由 checkMethods 兑现.
    private DexHierarchy.Node platformInterface(String caller, String contract) {
        var library = workspace.libraries();
        String outer = contract.substring(0, contract.indexOf('$'));
        require(contract.indexOf('$') == contract.lastIndexOf('$') && workspace.definition(outer).isEmpty()
                && workspace.definition(contract).isEmpty() && library.plainType(contract)
                && library.publicMemberInterface(contract));
        require(library.sourceName(contract).orElseThrow(IllegalArgumentException::new)
                .equals(workspace.type("L" + contract + ";", caller)));
        var node = library.node(contract).orElseThrow(IllegalArgumentException::new);
        require(node.flags() == (DECLARATION | Modifier.INTERFACE) && node.interfaces().isEmpty()
                && node.fields().isEmpty() && !node.methods().isEmpty() && "java/lang/Object".equals(node.parent()));
        for (var method : node.methods()) {
            require(!library.genericMethod(contract, method.name() + method.descriptor()));
        }
        return node;
    }

    // 直接实现外部公开成员接口时, 核对双向登记及完整原型, 不借用兄弟成员的访问权限.
    private DexHierarchy.Node publicInterface(String caller, String contract) {
        var def = workspace.definition(contract).orElseThrow(IllegalArgumentException::new);
        var nested = def.memberClass(contract).orElseThrow(IllegalArgumentException::new);
        var outer = workspace.definition(nested.enclosing()).orElseThrow(IllegalArgumentException::new);
        require(outer.declaresMember(contract));
        var type = workspace.metadata(contract);
        int flags = Modifier.PUBLIC | Modifier.INTERFACE | Modifier.ABSTRACT;
        require(!workspace.libraryContains(contract) && nested.matches(contract, flags)
                && nested.accessFlags() == (flags | Modifier.STATIC) && type.node().flags() == flags
                && type.node().interfaces().isEmpty() && type.node().fields().isEmpty()
                && !type.node().methods().isEmpty() && type.node().methods().size() <= remainingMethods
                && "java/lang/Object".equals(type.node().parent())
                && def.reader().classSignature(def.entry()).isEmpty());
        workspace.type("L" + contract + ";", caller);
        // 同一个成员接口可以有多个回调. 每个抽象方法都必须被校验, 不能只检查首个声明.
        var layout = workspace.analysis(contract).layout;
        require(nested.equals(layout.header().member()) && layout.header().members().isEmpty()
                && layout.methods().size() == type.node().methods().size());
        for (var method : layout.methods()) {
            require(method.offset() == 0 && method.annotations().equals(DexAnnotationReader.Annotations.EMPTY));
        }
        return type.node();
    }

    // 单个接口内不允许重复声明, 不同接口可声明完全相同的方法.
    private void merge(DexHierarchy.Node node) {
        remainingMethods -= node.methods().size();
        require(remainingMethods >= 0);
        var local = new HashSet<String>();
        for (var method : node.methods()) {
            require(method.accessFlags() == DECLARATION && DexTypes.validName(method.name()));
            String key = method.name() + method.descriptor();
            String signature = DexClassLayout.Method.inheritedKey(key);
            require(local.add(signature));
            String previous = requirements.putIfAbsent(signature, key);
            require(previous == null || previous.equals(key));
        }
    }

    // 抽象类和子接口可以延后实现, 但不能用不兼容的声明掩盖同一契约.
    private void checkMethods(DexClassLayout layout, Map<String, DexClassLayout.Method> inherited) {
        boolean deferred = Modifier.isAbstract(layout.flags());
        boolean iface = Modifier.isInterface(layout.flags());
        var matched = new HashSet<String>();
        for (var method : layout.methods()) {
            String signature = DexClassLayout.Method.inheritedKey(method.key());
            int split = signature.indexOf('(');
            String name = signature.substring(0, split);
            if (DexNestAccessor.matches(name)) {
                // 静态访问器的源码别名不得与任何接口实例方法同签名, 也不能替代接口实现.
                require(!iface && DexNestAccessor.validFlags(method.flags())
                        && !requirements.containsKey(DexNestAccessor.aliasName(name) + signature.substring(split)));
                continue;
            }
            String expected = requirements.get(signature);
            if (expected == null && !iface) {
                continue;
            }
            // 逐个核对重载的返回类型, 不能依靠擦除或协变推断实现关系.
            require(matched.add(signature) && (expected == null || expected.equals(method.key())));
            require(method.annotations().signature().isEmpty() && method.annotations().exceptions().isEmpty());
            if (Modifier.isAbstract(method.flags())) {
                require(deferred && method.flags() == DECLARATION);
            } else {
                require(!iface && (method.flags() & ~Modifier.FINAL) == Modifier.PUBLIC);
            }
        }
        for (var entry : requirements.entrySet()) {
            var parent = inherited.get(entry.getKey());
            if (parent != null) {
                require(matched.add(entry.getKey()) && parent.key().equals(entry.getValue())
                        && (parent.flags() & ~Modifier.FINAL) == Modifier.PUBLIC
                        && parent.annotations().exceptions().isEmpty() && parent.annotations().signature().isEmpty());
            }
        }
        require(deferred || matched.containsAll(requirements.keySet()));
    }
}
