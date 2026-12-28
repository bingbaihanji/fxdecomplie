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
    record Member(String owner, String name, String descriptor, int flags) {}

    /** 注入按内部名查找唯一声明的入口, 未知或重复类型应返回空. */
    DexHierarchy(Function<String, Optional<Node>> lookup) {
        this.lookup = Objects.requireNonNull(lookup);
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
            return expected.equals("Ljava/lang/Object;") || expected.equals("Ljava/lang/Cloneable;")
                    || expected.equals("Ljava/io/Serializable;");
        }
        if (!actual.startsWith("L") || !expected.startsWith("L")) {
            return false;
        }
        String target = expected.substring(1, expected.length() - 1);
        var graph = new Graph();
        return OBJECT.equals(target) || graph.load(actual.substring(1, actual.length() - 1), null)
                && graph.nodes.containsKey(target);
    }

    /** 返回实际声明的方法, 不把仅返回类型不同的声明当作可区分的 Java 重载. */
    Optional<DexCode.Method> method(String owner, String name, String descriptor, String caller, boolean isStatic) {
        if (descriptor == null || descriptor.length() > 4096 || !validPrototype(descriptor)) {
            return Optional.empty();
        }
        String parameters = descriptor.substring(0, descriptor.indexOf(')') + 1);
        return resolve(owner, name, descriptor, caller, isStatic, parameters)
                .map(m -> new DexCode.Method(m.owner(), m.name(), m.descriptor(), m.flags()));
    }

    /** 先按字段名确定隐藏关系, 再校验描述符和静态性. */
    Optional<Member> field(String owner, String name, String descriptor, String caller, boolean isStatic) {
        return DexTypes.validType(descriptor) ? resolve(owner, name, descriptor, caller, isStatic, null)
                : Optional.empty();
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
                                     String parameters) {
        boolean constructor = parameters != null && "<init>".equals(name);
        if (!DexTypes.validOwner(caller) || !(constructor || DexTypes.validName(name))) {
            return Optional.empty();
        }
        var graph = new Graph();
        if (!graph.load(owner, null) || !graph.visible(owner, caller)) {
            return Optional.empty();
        }
        var search = new Search(graph.nodes, name, parameters);
        if (!search.find(owner, constructor) || search.match == null) {
            return Optional.empty();
        }
        Member match = search.match;
        int flags = match.flags();
        if (!descriptor.equals(match.descriptor()) || isStatic != ((flags & ACC_STATIC) != 0)
                || flags < 0 || Integer.bitCount(flags & VISIBILITY) > 1 || (flags & ACC_SYNTHETIC) != 0
                || !graph.visible(match.owner(), caller) || !graph.accessible(owner, caller, match)) {
            return Optional.empty();
        }
        if (constructor) {
            if (!descriptor.endsWith(")V") || !DexConstructorPairs.validFlags(flags)
                    || (graph.nodes.get(owner).flags() & ACC_INTERFACE) != 0) {
                return Optional.empty();
            }
        } else if (parameters != null) {
            if ((flags & (ACC_BRIDGE | 0x10000)) != 0 || (flags & ACC_ABSTRACT) != 0
                    && (flags & (ACC_PRIVATE | ACC_STATIC | ACC_FINAL)) != 0) {
                return Optional.empty();
            }
        } else if ((flags & ACC_FINAL) != 0 && (flags & ACC_VOLATILE) != 0) {
            return Optional.empty();
        }
        return Optional.of(match);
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

        // 没有内部类访问上下文时, 不推断私有或受保护类型的外部可见性.
        private boolean visible(String owner, String caller) {
            int access = nodes.get(owner).flags() & VISIBILITY;
            return owner.equals(caller) || access == ACC_PUBLIC || access == 0 && samePackage(owner, caller);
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
        private final Map<String, Node> nodes;
        // 查询名和方法参数前缀, 字段没有参数前缀.
        private final String name;
        private final String parameters;
        // 菱形路径只检查一次同一个接口.
        private final Set<String> visited = new HashSet<>();
        // 剩余扫描预算和唯一候选.
        private int remaining = MAX_MEMBERS;
        private Member match;

        // 方法和字段共用继承与歧义处理.
        private Search(Map<String, Node> nodes, String name, String parameters) {
            this.nodes = nodes;
            this.name = name;
            this.parameters = parameters;
        }

        // 类方法优先于接口方法, 字段还需检查更近的子类引入的接口常量.
        private boolean find(String owner, boolean constructor) {
            var interfaces = new ArrayList<String>();
            for (String type = owner; type != null; type = nodes.get(type).parent()) {
                Node node = nodes.get(type);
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
            return inherited(interfaces);
        }

        // 同一分支遇到声明即停止, 不把接口静态方法或私有方法当作继承成员.
        private boolean inherited(List<String> interfaces) {
            for (String type : interfaces) {
                if (!visited.add(type)) {
                    continue;
                }
                Node node = nodes.get(type);
                Member before = match;
                if (!scan(type, node)) {
                    return false;
                }
                if (match == before) {
                    if (!inherited(node.interfaces())) {
                        return false;
                    }
                } else if (parameters != null && (match.flags() & (ACC_STATIC | ACC_PRIVATE)) != 0) {
                    return false;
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
