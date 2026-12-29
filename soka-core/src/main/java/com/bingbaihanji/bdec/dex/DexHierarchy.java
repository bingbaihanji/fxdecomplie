package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_ABSTRACT;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_BRIDGE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_FINAL;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_INTERFACE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PRIVATE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PROTECTED;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PUBLIC;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_STATIC;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_SYNTHETIC;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_VARARGS;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_VOLATILE;

import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** 只使用当前请求给出的 DEX 声明, 不从宿主类路径补全类型或成员. */
final class DexHierarchy {
    // Object 是无需平台 DEX 即可确定的根, 不假设它声明了任何成员.
    private static final String OBJECT = "java/lang/Object";
    // 数组的固有非数组父类型不依赖宿主类路径.
    private static final Set<String> ARRAY_SUPERTYPES = Set.of(
            "Ljava/lang/Object;", "Ljava/lang/Cloneable;", "Ljava/io/Serializable;");
    // 分别限制递归深度和节点数, 重复边及单次查询扫描的声明总数.
    private static final int MAX_TYPES = 128;
    private static final int MAX_EDGES = 512;
    private static final int MAX_MEMBERS = 8192;
    // 类和成员至多拥有一个访问级别.
    private static final int VISIBILITY = ACC_PUBLIC | ACC_PRIVATE | ACC_PROTECTED;
    // 仅保存调用方的查找入口, 不跨查询缓存成功或失败结果.
    private final Function<String, Optional<Node>> lookup;

    /** 类型声明快照, parent 和 interfaces 使用内部名, 只包含本地声明. */
    record Node(int flags, String parent, List<String> interfaces, List<DexCode.Method> methods, List<Member> fields) {
        // 隔离读取器复用的临时列表.
        Node {
            interfaces = List.copyOf(interfaces);
            methods = List.copyOf(methods);
            fields = List.copyOf(fields);
        }
    }

    /** 字段声明, owner 为实际声明类型的内部名. */
    record Member(String owner, String name, String descriptor, int flags, boolean runtimeValue) {
        // DEX 元数据不等同于类文件的 ConstantValue 属性, 未知时不能排除编译期内联.
        Member(String owner, String name, String descriptor, int flags) {
            this(owner, name, descriptor, flags, false);
        }
    }

    /** 注入按内部名查找唯一声明的入口, 未知或重复类型应返回空. */
    DexHierarchy(Function<String, Optional<Node>> lookup) {
        this.lookup = Objects.requireNonNull(lookup);
    }

    // 实参已按目标原型定型. 引用和基本类型分属不同的严格调用集合, 不依赖装箱选择重载.
    static boolean separateArguments(MethodTypeDesc target, MethodTypeDesc other) {
        if (target.parameterCount() != other.parameterCount()) {
            return true;
        }
        for (int i = 0; i < target.parameterCount(); i++) {
            if (target.parameterType(i).isPrimitive() != other.parameterType(i).isPrimitive()) {
                return true;
            }
        }
        return false;
    }

    // 整类继承核验复用相同的环检测和图预算. 调用方还须确认每个节点都来自真实声明.
    Map<String, Node> ancestry(String parent) {
        var graph = new Graph();
        DexChecks.require(graph.load(parent, false));
        int remaining = MAX_MEMBERS;
        for (var node : graph.nodes.values()) {
            remaining -= node.fields().size() + node.methods().size();
            DexChecks.require(remaining >= 0);
        }
        return Map.copyOf(graph.nodes);
    }

    /** 用完整描述符证明赋值关系, 不做基本类型提升或装箱. */
    boolean assignable(String actual, String expected) {
        if (!DexTypes.validType(actual) || !DexTypes.validType(expected)) {
            return false;
        }
        int depth = 0;
        while (actual.charAt(depth) == '[' && expected.charAt(depth) == '[') {
            depth++;
        }
        actual = actual.substring(depth);
        expected = expected.substring(depth);
        if (actual.equals(expected)) {
            return true;
        }
        if (actual.startsWith("[")) {
            return ARRAY_SUPERTYPES.contains(expected);
        }
        if (!actual.startsWith("L") || !expected.startsWith("L")) {
            return false;
        }
        String target = expected.substring(1, expected.length() - 1);
        var graph = new Graph();
        return OBJECT.equals(target) || graph.load(actual.substring(1, actual.length() - 1), null)
                && graph.nodes.containsKey(target);
    }

    /** 求满足期望上界的最小可见公共引用类型, 无唯一解时只返回已证明的上界. */
    Optional<String> joinReferences(List<String> descriptors, String expected, String caller) {
        if (descriptors == null || descriptors.isEmpty() || descriptors.size() > MAX_TYPES
                || !validReference(expected) || !DexTypes.validOwner(caller)) {
            return Optional.empty();
        }
        // 即使类型相同也先验证整个继承图, 所有分支共用节点和边预算.
        var graph = new Graph();
        int dimensions = Integer.MAX_VALUE;
        for (String descriptor : descriptors) {
            if (!validReference(descriptor)) {
                return Optional.empty();
            }
            int depth = descriptor.lastIndexOf('[') + 1;
            if (descriptor.charAt(depth) == 'L' && !graph.load(descriptor.substring(depth + 1,
                    descriptor.length() - 1), null)) {
                return Optional.empty();
            }
            dimensions = Math.min(dimensions, depth);
        }

        // 一次剥离共有维度. 更浅的上界只能是数组固有父类型, 更深的上界无法满足.
        int boundDepth = expected.lastIndexOf('[') + 1;
        String bound = expected.substring(boundDepth);
        if (boundDepth > dimensions || boundDepth < dimensions && !ARRAY_SUPERTYPES.contains(bound)) {
            return Optional.empty();
        }
        Set<String> common = null;
        for (String descriptor : descriptors) {
            var types = graph.supertypes(descriptor.substring(dimensions));
            if (common == null) {
                common = new HashSet<>(types);
            } else {
                common.retainAll(types);
            }
        }
        if (boundDepth == dimensions && !common.contains(bound) || !graph.visibleComponent(bound, caller)) {
            return Optional.empty();
        }
        // 叶分量不相容时, 往外一层仍全是数组引用. 只在比期望上界更深时保留这些公共维度.
        if (common.isEmpty() && dimensions - 1 > boundDepth && graph.visibleComponent("Ljava/lang/Object;", caller)) {
            return Optional.of("[".repeat(dimensions - 1) + "Ljava/lang/Object;");
        }

        // 先限制上界和可见性, 再剔除仍有更具体候选的父类型, 避免依赖输入或遍历顺序.
        Set<String> minimal = new HashSet<>();
        Set<String> broader = new HashSet<>();
        for (String candidate : common) {
            if (!graph.visibleComponent(candidate, caller)) {
                continue;
            }
            var types = graph.supertypes(candidate);
            if (boundDepth == dimensions && !types.contains(bound)) {
                continue;
            }
            minimal.add(candidate);
            for (String type : types) {
                if (!candidate.equals(type)) {
                    broader.add(type);
                }
            }
        }
        minimal.removeAll(broader);
        return Optional.of(minimal.size() == 1 ? "[".repeat(dimensions) + minimal.iterator().next() : expected);
    }

    // 仅允许完整的对象或数组描述符, 不接受基本类型和空值占位符.
    private static boolean validReference(String descriptor) {
        return descriptor != null && descriptor.length() <= 4096 && DexTypes.validType(descriptor)
                && (descriptor.startsWith("L") || descriptor.startsWith("["));
    }

    /** 返回实际声明的方法, 不把仅返回类型不同的声明当作可区分的 Java 重载. */
    Optional<DexCode.Method> method(String owner, String name, String descriptor, String caller, boolean isStatic) {
        return method(owner, name, descriptor, caller, isStatic, false);
    }

    // super 的符号所有者必须是直接父类, 查找不从调用类自身的覆盖方法开始.
    Optional<DexCode.Method> superMethod(DexCode.Method target, String caller) {
        if (target == null || target.accessFlags() != -1 || !DexTypes.validName(target.name())) {
            return Optional.empty();
        }
        return method(target.owner(), target.name(), target.descriptor(), caller, false, true);
    }

    private Optional<DexCode.Method> method(String owner, String name, String descriptor, String caller,
                                             boolean isStatic, boolean viaSuper) {
        if (descriptor == null || descriptor.length() > 4096 || !validPrototype(descriptor)) {
            return Optional.empty();
        }
        String parameters = descriptor.substring(0, descriptor.indexOf(')') + 1);
        return resolve(owner, name, descriptor, caller, isStatic, parameters, viaSuper)
                .map(m -> new DexCode.Method(m.owner(), m.name(), m.descriptor(), m.flags()));
    }

    /** 先按字段名确定隐藏关系, 再校验描述符和静态性. */
    Optional<Member> field(String owner, String name, String descriptor, String caller, boolean isStatic) {
        return DexTypes.validType(descriptor) ? resolve(owner, name, descriptor, caller, isStatic, null, false)
                : Optional.empty();
    }

    // 限定名出现在表达式中时, 同名字段会使 Java 把类型或包名解析为值. 缺少父边也不能证明安全.
    boolean unshadowed(String owner, String name) {
        var graph = new Graph();
        if (!graph.load(owner, null)) {
            return false;
        }
        int remaining = MAX_MEMBERS;
        for (Node node : graph.nodes.values()) {
            for (Member field : node.fields()) {
                if (--remaining < 0 || name.equals(field.name())) {
                    return false;
                }
            }
        }
        return true;
    }

    // 校验整个原型, 不接受残缺参数和无法作为 Java 类型的名称.
    private static boolean validPrototype(String descriptor) {
        try {
            var proto = MethodTypeDesc.ofDescriptor(descriptor);
            for (var parameter : proto.parameterList()) {
                if (!DexTypes.validType(parameter.descriptorString())) {
                    return false;
                }
            }
            String result = proto.returnType().descriptorString();
            return result.equals("V") || DexTypes.validType(result);
        } catch (IllegalArgumentException | IndexOutOfBoundsException invalid) {
            return false;
        }
    }

    // 任何同名冲突都先于可见性过滤, 不能因为近处声明不可用而回退到远处声明.
    private Optional<Member> resolve(String owner, String name, String descriptor, String caller, boolean isStatic,
                                     String parameters, boolean viaSuper) {
        boolean constructor = parameters != null && "<init>".equals(name);
        if (!DexTypes.validOwner(caller) || !(constructor || DexTypes.validName(name))) {
            return Optional.empty();
        }
        var graph = new Graph();
        if (!graph.load(owner, null) || !graph.visible(owner, caller)
                || viaSuper && !graph.validSuperPath(owner, caller, name, descriptor)) {
            return Optional.empty();
        }
        var search = new Search(graph, name, parameters);
        if (!search.find(owner, constructor, caller) || search.match == null) {
            return Optional.empty();
        }
        Member match = search.match;
        int flags = match.flags();
        if (!descriptor.equals(match.descriptor()) || isStatic != ((flags & ACC_STATIC) != 0)
                || flags < 0 || Integer.bitCount(flags & VISIBILITY) > 1 || (flags & ACC_SYNTHETIC) != 0
                || !graph.visible(match.owner(), caller) || !graph.accessible(viaSuper ? caller : owner, caller, match)) {
            return Optional.empty();
        }
        if (viaSuper && ((flags & ACC_ABSTRACT) != 0 || (graph.nodes.get(match.owner()).flags() & ACC_INTERFACE) != 0)) {
            return Optional.empty();
        }
        if (constructor) {
            if (!descriptor.endsWith(")V") || !DexConstructorPairs.validFlags(flags)
                    || (graph.nodes.get(owner).flags() & ACC_INTERFACE) != 0) {
                return Optional.empty();
            }
        } else if (parameters != null) {
            if ((flags & (ACC_BRIDGE | DexMemberFlags.ACC_CONSTRUCTOR)) != 0 || (flags & ACC_ABSTRACT) != 0
                    && (flags & (ACC_PRIVATE | ACC_STATIC | ACC_FINAL)) != 0) {
                return Optional.empty();
            }
        } else if ((flags & ACC_FINAL) != 0 && (flags & ACC_VOLATILE) != 0) {
            return Optional.empty();
        }
        return Optional.of(match);
    }

    // 成员解析和泛型嵌套实参共享顶层类型可见性规则.
    static boolean visibleType(String owner, String caller, int flags) {
        int access = flags & VISIBILITY;
        return owner.equals(caller) || access == ACC_PUBLIC || access == 0 && samePackage(owner, caller);
    }

    // 包名必须完整相等, 不能用共同前缀代替.
    private static boolean samePackage(String left, String right) {
        int length = left.lastIndexOf('/') + 1;
        return length == right.lastIndexOf('/') + 1 && left.regionMatches(0, right, 0, length);
    }

    /** 每次查询独立验证类型图, 分开记录当前路径和已完成节点以区分环与菱形. */
    private final class Graph {
        // 只有完整验证的类型才可以参与解析.
        private final Map<String, Node> nodes = new HashMap<>();
        // 路径长度也受类型总预算限制.
        private final Set<String> active = new HashSet<>();
        // 重复边同样消耗预算.
        private int edges;

        // 根允许类或接口, 其余边必须与实际类型种类相符.
        private boolean load(String owner, Boolean expectInterface) {
            if (!DexTypes.validOwner(owner)) {
                return false;
            }
            Node node = nodes.get(owner);
            if (node == null) {
                if (nodes.size() + active.size() >= MAX_TYPES || !active.add(owner)) {
                    return false;
                }
                node = lookup.apply(owner).orElse(null);
                if (node == null && OBJECT.equals(owner)) {
                    node = new Node(ACC_PUBLIC, null, List.of(), List.of(), List.of());
                }
                if (node == null || node.flags() < 0 || Integer.bitCount(node.flags() & VISIBILITY) > 1
                        || node.interfaces().size() > MAX_EDGES - edges) {
                    return false;
                }
                edges += node.interfaces().size();
                if (node.parent() != null && (++edges > MAX_EDGES || (node.flags() & ACC_INTERFACE) != 0
                        && !OBJECT.equals(node.parent()) || !load(node.parent(), false))) {
                    return false;
                }
                for (String iface : node.interfaces()) {
                    if (!load(iface, true)) {
                        return false;
                    }
                }
                active.remove(owner);
                nodes.put(owner, node);
            }
            return expectInterface == null || expectInterface == ((node.flags() & ACC_INTERFACE) != 0);
        }

        // 剥离公共维度后, 剩余数组只有三个非数组父类型, 基本类型分量只与自身相容.
        private Set<String> supertypes(String component) {
            if (component.startsWith("[")) {
                return ARRAY_SUPERTYPES;
            }
            if (!component.startsWith("L")) {
                return Set.of(component);
            }
            var types = new HashSet<String>();
            collectTypes(component.substring(1, component.length() - 1), types);
            types.add("Ljava/lang/Object;");
            return types;
        }

        // 按分支收集已验证的可达类型, 菱形继承只遍历一次, 不混入其他输入的声明.
        private void collectTypes(String owner, Set<String> types) {
            if (!types.add("L" + owner + ";")) {
                return;
            }
            Node node = nodes.get(owner);
            if (node == null) {
                return;
            }
            if (node.parent() != null) {
                collectTypes(node.parent(), types);
            }
            for (String iface : node.interfaces()) {
                collectTypes(iface, types);
            }
        }

        // 只有数组固有父类型可以在未加载声明时直接证明可见.
        private boolean visibleComponent(String component, String caller) {
            if (!component.startsWith("L")) {
                return true;
            }
            String owner = component.substring(1, component.length() - 1);
            return nodes.containsKey(owner) ? visible(owner, caller) : ARRAY_SUPERTYPES.contains(component);
        }

        // 没有内部类访问上下文时, 不推断私有或受保护类型的外部可见性.
        private boolean visible(String owner, String caller) {
            return visibleType(owner, caller, nodes.get(owner).flags());
        }

        // 先只遍历父类一侧的声明. 只排除不参与严格调用的重载, 不猜测数值提升或可变参数.
        private boolean validSuperPath(String owner, String caller, String name, String descriptor) {
            if (nodes.containsKey(caller) || (nodes.get(owner).flags() & ACC_INTERFACE) != 0) {
                return false;
            }
            var prototype = MethodTypeDesc.ofDescriptor(descriptor);
            int remaining = MAX_MEMBERS;
            for (var entry : nodes.entrySet()) {
                Node type = entry.getValue();
                if ((type.flags() & ACC_INTERFACE) == 0 && ((type.flags() & ACC_FINAL) != 0
                        || OBJECT.equals(entry.getKey()) != (type.parent() == null)
                        || type.parent() != null && !visible(type.parent(), entry.getKey()))) {
                    return false;
                }
                for (var method : type.methods()) {
                    if (--remaining < 0) {
                        return false;
                    }
                    if (!name.equals(method.name())) {
                        continue;
                    }
                    String other = method.descriptor();
                    if (!entry.getKey().equals(method.owner()) || other == null || other.length() > 4096
                            || !validPrototype(other) || (method.accessFlags() & ACC_VARARGS) != 0
                            || !separateArguments(prototype, MethodTypeDesc.ofDescriptor(other))
                            && (!descriptor.equals(other) || (method.accessFlags() & (ACC_BRIDGE | ACC_SYNTHETIC)) != 0)) {
                        return false;
                    }
                }
            }
            // 只有实际的直接父边才能把 super 的接收者视作 caller, 普通父类变量仍走原有访问规则.
            return load(caller, false) && owner.equals(nodes.get(caller).parent());
        }

        // 跨包 protected 实例要求 owner 是 caller 或其子类, 包级成员不能跨包继承后再恢复.
        private boolean accessible(String owner, String caller, Member member) {
            String declaring = member.owner();
            int access = member.flags() & VISIBILITY;
            if (access == ACC_PUBLIC) {
                return true;
            }
            if (access == ACC_PRIVATE) {
                return owner.equals(declaring) && declaring.equals(caller);
            }
            if (access == ACC_PROTECTED) {
                if (samePackage(declaring, caller)) {
                    return true;
                }
                if ((member.flags() & ACC_STATIC) != 0) {
                    return load(caller, false) && onChain(caller, declaring, null);
                }
                return onChain(owner, caller, declaring);
            }
            if (!samePackage(declaring, caller)) {
                return false;
            }
            for (String type = owner; type != null; type = nodes.get(type).parent()) {
                if (!samePackage(type, declaring)) {
                    return false;
                }
                if (type.equals(declaring)) {
                    return true;
                }
            }
            return false;
        }

        // 仅沿父类链查找, 不能用共同接口证明子类访问权限.
        private boolean onChain(String type, String target, String stop) {
            while (type != null && !type.equals(stop)) {
                if (type.equals(target)) {
                    return true;
                }
                type = nodes.get(type).parent();
            }
            return false;
        }
    }

    /** 在已验证的图上查找一个源码可表达的声明, 不复制整张成员表. */
    private static final class Search {
        // 当前查询的类型快照.
        private final Graph graph;
        // 查询名和方法参数前缀, 字段没有参数前缀.
        private final String name;
        private final String parameters;
        // 菱形路径只检查一次同一个接口.
        private final Set<String> visited = new HashSet<>();
        // 剩余扫描预算和唯一候选.
        private int remaining = MAX_MEMBERS;
        private Member match;

        // 方法和字段共用继承与歧义处理.
        private Search(Graph graph, String name, String parameters) {
            this.graph = graph;
            this.name = name;
            this.parameters = parameters;
        }

        // 类方法优先于接口方法, 字段还需检查更近的子类引入的接口常量.
        private boolean find(String owner, boolean constructor, String caller) {
            var interfaces = new ArrayList<String>();
            for (String type = owner; type != null; type = graph.nodes.get(type).parent()) {
                Node node = graph.nodes.get(type);
                if (!scan(type, node)) {
                    return false;
                }
                if (constructor || match != null && parameters != null) {
                    return true;
                }
                if (match != null) {
                    break;
                }
                interfaces.addAll(node.interfaces());
                if ((node.flags() & ACC_INTERFACE) != 0) {
                    break;
                }
            }
            var methods = new ArrayList<Member>();
            if (!inherited(interfaces, methods)) {
                return false;
            }
            if (methods.size() == 1) {
                match = methods.getFirst();
            } else if (!methods.isEmpty()) {
                return mostSpecific(methods, caller);
            }
            return true;
        }

        // 只合并原型相同且可见的普通接口实例方法. 去掉所有候选的严格祖先后必须只剩一个声明.
        private boolean mostSpecific(List<Member> methods, String caller) {
            String descriptor = methods.getFirst().descriptor();
            var ancestors = new HashSet<String>();
            for (Member method : methods) {
                if ((method.flags() & ~ACC_ABSTRACT) != ACC_PUBLIC || !descriptor.equals(method.descriptor())
                        || !graph.visible(method.owner(), caller)) {
                    return false;
                }
                for (String parent : graph.nodes.get(method.owner()).interfaces()) {
                    graph.collectTypes(parent, ancestors);
                }
            }
            for (Member method : methods) {
                if (!ancestors.contains("L" + method.owner() + ";")) {
                    if (match != null) {
                        return false;
                    }
                    match = method;
                }
            }
            return match != null;
        }

        // 同一分支遇到声明即停止, 不把接口静态方法或私有方法当作继承成员.
        private boolean inherited(List<String> interfaces, List<Member> methods) {
            for (String type : interfaces) {
                if (!visited.add(type)) {
                    continue;
                }
                Node node = graph.nodes.get(type);
                Member before = match;
                if (!scan(type, node)) {
                    return false;
                }
                if (match == before) {
                    if (!inherited(node.interfaces(), methods)) {
                        return false;
                    }
                } else if (parameters != null) {
                    if ((match.flags() & (ACC_STATIC | VISIBILITY)) != ACC_PUBLIC) {
                        return false;
                    }
                    methods.add(match);
                    match = null;
                }
            }
            return true;
        }

        // 只按 Java 签名筛选候选, 重复声明或伪造的声明归属都使本次查询失败.
        private boolean scan(String type, Node node) {
            if (parameters == null) {
                for (Member field : node.fields()) {
                    if (--remaining < 0) {
                        return false;
                    }
                    if (name.equals(field.name())) {
                        if (match != null || !type.equals(field.owner())) {
                            return false;
                        }
                        match = field;
                    }
                }
            } else {
                // 只忽略与唯一普通声明共存的协变实例桥. 仅有桥时不能继续向父类查找.
                Set<String> bridges = new HashSet<>();
                Member local = null;
                for (var method : node.methods()) {
                    if (--remaining < 0) {
                        return false;
                    }
                    if (!name.equals(method.name()) || method.descriptor() == null
                            || !method.descriptor().startsWith(parameters)) {
                        continue;
                    }
                    if (match != null || !type.equals(method.owner())) {
                        return false;
                    }
                    int flags = method.accessFlags();
                    if ((flags & (ACC_STATIC | ACC_SYNTHETIC | ACC_BRIDGE)) == (ACC_SYNTHETIC | ACC_BRIDGE)) {
                        if (!bridges.add(method.descriptor())) {
                            return false;
                        }
                    } else if (local == null) {
                        local = new Member(type, name, method.descriptor(), flags);
                    } else {
                        return false;
                    }
                }
                if (!bridges.isEmpty() && (local == null || bridges.contains(local.descriptor())
                        || (local.flags() & ACC_STATIC) != 0)) {
                    return false;
                }
                if (local != null) {
                    match = local;
                }
            }
            return true;
        }
    }
}
