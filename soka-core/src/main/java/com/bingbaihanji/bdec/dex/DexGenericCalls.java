package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/** 仅对已核准的源码类型和确切的 DEX 方法引用推断泛型调用结果. */
final class DexGenericCalls {
    // 与签名解析器一致, 限制输入长度和嵌套深度.
    private static final int MAX_LENGTH = 8192;
    private static final int MAX_DEPTH = 16;
    // 通配符前缀包含边界类型前的空格.
    private static final String EXTENDS = "? extends ";
    private static final String SUPER = "? super ";

    // 工具类不持有方法或类型变量上下文.
    private DexGenericCalls() {
        throw new AssertionError();
    }

    /** 实参按原型顺序传入, 不含接收者. 静态调用的接收者为 null, 未知调用一律拒绝. */
    static String infer(DexCode.Method target, String receiver, List<String> args) {
        require(target != null && target.owner() != null && args != null);
        require(target.accessFlags() == -1 || Modifier.isStatic(target.accessFlags()) == (receiver == null));
        if (target.owner().equals("java/util/Collections")) {
            require(receiver == null && matches(target, "singletonList", "(Ljava/lang/Object;)Ljava/util/List;"));
            return "java.util.List<" + referenceArgument(args) + ">";
        }

        // 只取真实声明类的参数, 不从同名方法或未知子类猜测实参映射.
        require(receiver != null && receiver.startsWith(target.owner().replace('/', '.') + "<")
                && receiver.endsWith(">"));
        List<String> types = parameters(receiver, 0);
        // 查询容器本身不读取元素, 不应尝试对通配符执行捕获转换.
        if (args.isEmpty() && switch (target.owner()) {
            case "java/util/Collection", "java/util/List", "java/util/Set", "java/util/Map" -> true;
            default -> false;
        }) {
            if (matches(target, "size", "()I")) {
                return "int";
            }
            if (matches(target, "isEmpty", "()Z")) {
                return "boolean";
            }
        }
        return switch (target.owner()) {
            case "java/lang/Iterable", "java/util/List", "java/util/Collection", "java/util/Set" -> {
                if (isSubList(target)) {
                    require(args.equals(List.of("int", "int")));
                    // 子列表仍是同一元素类型的视图, 不能在此处把通配符投影为可读上界.
                    yield receiver;
                }
                if (matches(target, "iterator", "()Ljava/util/Iterator;")) {
                    require(args.isEmpty());
                    // 创建迭代器不读取元素, 此时不能把通配符替换成上界.
                    yield "java.util.Iterator<" + types.getFirst() + ">";
                }
                require(target.owner().equals("java/util/List") && matches(target, "get", "(I)Ljava/lang/Object;")
                        && args.size() == 1 && "int".equals(args.getFirst()));
                yield readable(types.getFirst());
            }
            case "java/util/Map" -> {
                if (args.isEmpty()) {
                    String view = mapView(target, types);
                    require(view != null);
                    yield view;
                }
                require(matches(target, "get", "(Ljava/lang/Object;)Ljava/lang/Object;"));
                // get 的形参是 Object 而非 K, 键的具体类型不参与 V 的推断.
                referenceArgument(args);
                yield readable(types.get(1));
            }
            case "java/util/Iterator", "java/util/Optional" -> {
                if (isIteratorHasNext(target)) {
                    require(args.isEmpty());
                    yield "boolean";
                }
                String name = target.owner().equals("java/util/Iterator") ? "next" : "get";
                require(matches(target, name, "()Ljava/lang/Object;") && args.isEmpty());
                yield readable(types.getFirst());
            }
            default -> throw new IllegalArgumentException();
        };
    }

    // 返回空串表示可直接使用参数化接收者, 但结果仍取擦除声明. null 表示需要原始接收者.
    static String fieldCall(DexTypedCall call, String receiver, DexTypedRegisters slots, int opcode) {
        var method = call.method();
        String owner = method.owner();
        if (!receiver.startsWith(owner.replace('/', '.') + "<")) {
            return null;
        }
        if (List.of("java/util/List", "java/util/Set", "java/util/Collection", "java/util/Map",
                "java/util/Iterator", "java/lang/Iterable").contains(owner)) {
            require(opcode == 0x72 || opcode == 0x78);
        } else if (owner.equals("java/util/HashMap")) {
            require(opcode == 0x6e || opcode == 0x74);
        }
        var arguments = parameters(receiver, 0);
        if (isSubList(method)) {
            require(receiver.endsWith(">") && call.receiver() >= 0 && "Ljava/util/List;".equals(call.result())
                    && call.arguments().size() == 2);
            for (var index : call.arguments()) {
                require("I".equals(index.type()) && "I".equals(slots.descriptor(index.slot())));
            }
            return receiver;
        }
        if (owner.equals("java/util/Map") && call.arguments().isEmpty()) {
            require(receiver.endsWith(">") && method.descriptor().equals("()" + call.result()));
            return mapView(method, arguments);
        }
        if (owner.equals("java/util/Map") || owner.equals("java/util/HashMap")) {
            if (matches(method, "get", "(Ljava/lang/Object;)Ljava/lang/Object;")) {
                return "";
            }
            if (matches(method, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;")) {
                for (int i = 0; i < 2; i++) {
                    int slot = call.arguments().get(i).slot();
                    String actual = DexTypedMethod.type(slots.descriptor(slot));
                    if (!arguments.get(i).equals(actual)) {
                        return null;
                    }
                }
                return "";
            }
        }
        if (List.of("java/util/List", "java/util/Set", "java/util/Collection", "java/lang/Iterable").contains(owner)
                && matches(method, "iterator", "()Ljava/util/Iterator;")) {
            return "java.util.Iterator<" + arguments.getFirst() + ">";
        }
        if (owner.equals("java/util/Iterator") && (isIteratorHasNext(method)
                || matches(method, "next", "()Ljava/lang/Object;"))
                || owner.equals("java/util/List") && matches(method, "get", "(I)Ljava/lang/Object;")) {
            return "";
        }
        return null;
    }

    // 只接受 List 接口声明的双下标实例方法, 不猜测实现类的泛型参数映射.
    private static boolean isSubList(DexCode.Method target) {
        return "java/util/List".equals(target.owner()) && matches(target, "subList", "(II)Ljava/util/List;")
                && (target.accessFlags() == -1 || target.accessFlags() == (Modifier.PUBLIC | Modifier.ABSTRACT));
    }

    // Map 的键和值视图尚未读取元素, 保留对应实参的通配符和嵌套类型.
    private static String mapView(DexCode.Method target, List<String> types) {
        require(target.accessFlags() == -1 || !Modifier.isStatic(target.accessFlags()));
        if (matches(target, "keySet", "()Ljava/util/Set;")) {
            return "java.util.Set<" + types.getFirst() + ">";
        }
        if (matches(target, "values", "()Ljava/util/Collection;")) {
            return "java.util.Collection<" + types.get(1) + ">";
        }
        return null;
    }

    // 泛型调用链仅为这个精确的接口方法接受普通 move-result.
    static boolean isIteratorHasNext(DexCode.Method target) {
        return "java/util/Iterator".equals(target.owner()) && matches(target, "hasNext", "()Z");
    }

    // 在声明类分支内同时核对名称和完整的擦除描述符.
    private static boolean matches(DexCode.Method target, String name, String descriptor) {
        return name.equals(target.name()) && descriptor.equals(target.descriptor());
    }

    // Object 形参只接受单个已知引用类型, 不自行推断装箱或顶层通配符.
    private static String referenceArgument(List<String> args) {
        require(args.size() == 1);
        String type = args.getFirst();
        parameters(type, 0);
        return type;
    }

    // 只投影直接读取的这一层, 不改写嵌套类型内部的通配符.
    static String readable(String type) {
        if (type.equals("?") || type.startsWith(SUPER)) {
            return "java.lang.Object";
        }
        return type.startsWith(EXTENDS) ? type.substring(EXTENDS.length()) : type;
    }

    // 校验源码引用类型的结构并提取最外层实参, 类型变量的声明已由签名解析器核准.
    static List<String> parameters(String type, int depth) {
        require(type != null && !type.isEmpty() && type.length() <= MAX_LENGTH && depth <= MAX_DEPTH);
        require(depth != 0 || type.chars().allMatch(c -> c >= 32 && c < 127));
        int end = type.length();
        while (end >= 2 && type.startsWith("[]", end - 2)) {
            end -= 2;
        }
        require(type.length() - end <= 2 * 255);
        int open = type.indexOf('<');
        String name = type.substring(0, open < 0 ? end : open);
        if (open < 0 && end < type.length() && isPrimitive(name)) {
            return List.of();
        }
        require(!name.contains("/") && !name.contains("$") && DexTypes.validOwner(name.replace('.', '/')));
        if (open < 0) {
            return List.of();
        }
        require(type.charAt(end - 1) == '>');
        var result = new ArrayList<String>(2);
        int start = open + 1;
        int nesting = 0;
        // 只在本层逗号或最外层右括号处切分, 嵌套参数的原始拼写保持不变.
        for (int i = start; i < end; i++) {
            char token = type.charAt(i);
            if (token == '<') {
                nesting++;
            } else if (token == '>' && i != end - 1) {
                require(nesting > 0);
                nesting--;
            } else if (i == end - 1 || (token == ',' && nesting == 0)) {
                require(nesting == 0);
                String argument = type.substring(start, i).trim();
                if (!argument.equals("?")) {
                    int offset = argument.startsWith(EXTENDS) ? EXTENDS.length()
                            : argument.startsWith(SUPER) ? SUPER.length() : 0;
                    parameters(argument.substring(offset), depth + 1);
                }
                result.add(argument);
                start = i + 1;
            }
        }
        switch (name) {
            case "java.util.Map" -> require(result.size() == 2);
            case "java.lang.Iterable", "java.util.List", "java.util.Set", "java.util.Iterator", "java.util.Optional" ->
                    require(result.size() == 1);
            default -> require(!result.isEmpty());
        }
        return result;
    }

    // 基本类型只有作为数组元素时才能出现在引用类型中.
    private static boolean isPrimitive(String name) {
        return switch (name) {
            case "boolean", "byte", "char", "short", "int", "long", "float", "double" -> true;
            default -> false;
        };
    }
}
