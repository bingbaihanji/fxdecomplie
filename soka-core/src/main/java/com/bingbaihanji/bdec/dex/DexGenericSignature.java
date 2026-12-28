package com.bingbaihanji.bdec.dex;

import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 已按 DEX 方法原型核对擦除的泛型声明片段, 所有类名均使用源码全名. */
record DexGenericSignature(String prefix, List<String> parameters, String result, Map<String, String> bounds) {
    // 限制元数据总量和递归层数, 数组维数单独按描述符上限检查.
    private static final int MAX_LENGTH = 8192;
    private static final int MAX_DEPTH = 16;
    private static final int MAX_DIMENSIONS = 255;

    // 这些接口没有相互冲突的成员或泛型父接口, 可与 Object 或 Number 一同作为上界.
    private static final Set<String> INDEPENDENT_INTERFACES = Set.of(
            "java/io/Serializable", "java/lang/Cloneable", "java/lang/Runnable", "java/lang/Comparable");
    // 其余已知接口只取一个, 不推断继承实参或默认方法是否兼容.
    private static final Set<String> EXCLUSIVE_INTERFACES = Set.of(
            "java/lang/CharSequence", "java/lang/AutoCloseable", "java/io/Closeable",
            "java/lang/Iterable", "java/util/Collection", "java/util/List", "java/util/Set", "java/util/Queue",
            "java/util/Deque", "java/util/Iterator", "java/util/Comparator", "java/util/Map", "java/util/stream/Stream",
            "java/util/function/Supplier", "java/util/function/Consumer", "java/util/function/Predicate",
            "java/util/function/Function");

    // 固定已核对的参数顺序和变量擦除表.
    DexGenericSignature {
        parameters = List.copyOf(parameters);
        bounds = Map.copyOf(bounds);
    }

    /** 只接受能完整解析且逐项匹配原型的方法签名, 其余抛出 IllegalArgumentException. */
    static DexGenericSignature parse(String signature, MethodTypeDesc proto) {
        // 与 DEX 读取器的可打印 ASCII 范围一致, 不猜测含 $ 的二进制名.
        if (proto == null || signature == null || signature.length() > MAX_LENGTH
                || !signature.chars().allMatch(c -> c > ' ' && c < 127 && c != '$')) {
            throw new IllegalArgumentException();
        }
        return new Parser(signature).method(proto);
    }

    /** 同步保留源码和擦除描述符, 避免从渲染后的类型反推原型. */
    private record Type(String source, String erased) {
        // 擦除必须完全相同, 不做可赋值性推断.
        private String checked(ClassDesc expected) {
            if (!erased.equals(expected.descriptorString())) {
                throw new IllegalArgumentException();
            }
            return source;
        }
    }

    /** 单次解析的游标和方法级变量表, 不借用外部类的类型变量. */
    private static final class Parser {
        // 原始签名和下一个未消费字符的位置.
        private final String text;
        private int index;
        // 类型变量到上界描述符的映射.
        private final Map<String, String> bounds = new HashMap<>();
        // 类型变量不能遮蔽已输出的限定名首段或默认包类名.
        private final Set<String> roots = new HashSet<>();

        // 为当前方法建立独立的解析状态.
        private Parser(String text) {
            this.text = text;
        }

        // 按原型限定参数数量, 返回类型之后不允许异常签名或其他尾随内容.
        private DexGenericSignature method(MethodTypeDesc proto) {
            String prefix = take('<') ? declarations() : "";
            expect('(');
            List<String> parameters = new ArrayList<>(proto.parameterCount());
            for (int i = 0; i < proto.parameterCount(); i++) {
                parameters.add(type(0).checked(proto.parameterType(i)));
            }
            expect(')');
            Type result = take('V') ? new Type("void", "V") : type(0);
            if (index != text.length() || bounds.keySet().stream().anyMatch(roots::contains)) {
                throw new IllegalArgumentException();
            }
            return new DexGenericSignature(prefix, parameters, result.checked(proto.returnType()), bounds);
        }

        // 按声明顺序绑定变量, 保留上界顺序以免改变擦除.
        private String declarations() {
            List<String> declarations = new ArrayList<>();
            do {
                int start = index;
                while (!take(':')) {
                    next();
                }
                String name = text.substring(start, index - 1);
                if (!DexTypes.validName(name) || !DexTypes.validOwner(name) || bounds.containsKey(name)) {
                    throw new IllegalArgumentException();
                }
                declarations.add(declaration(name));
            } while (!take('>'));
            return "<" + String.join(", ", declarations) + ">";
        }

        // 已消费变量名后的第一个冒号. 双冒号表示没有类界, 不能补入 Object.
        private String declaration(String name) {
            var parts = new ArrayList<String>();
            if (!take(':')) {
                expect('L');
                String owner = owner();
                expect(';');
                if (INDEPENDENT_INTERFACES.contains(owner) || EXCLUSIVE_INTERFACES.contains(owner)) {
                    throw new IllegalArgumentException();
                }
                bounds.put(name, "L" + owner + ";");
                if (!take(':')) {
                    return owner.equals("java/lang/Object") ? name : name + " extends " + DexTypes.sourceName(owner);
                }
                // 只有核实过继承关系的类才能追加接口, 此时显式 Object 也必须输出.
                if (!owner.equals("java/lang/Object") && !owner.equals("java/lang/Number")) {
                    throw new IllegalArgumentException();
                }
                parts.add(DexTypes.sourceName(owner));
            }

            var interfaces = new HashSet<String>();
            boolean hasExclusive = false;
            do {
                expect('L');
                String owner = owner();
                // 按擦除判重, 即使实参不同也不能重复同一接口.
                if (!interfaces.add(owner)) {
                    throw new IllegalArgumentException();
                }
                if (!INDEPENDENT_INTERFACES.contains(owner)) {
                    if (hasExclusive || !EXCLUSIVE_INTERFACES.contains(owner)) {
                        throw new IllegalArgumentException();
                    }
                    hasExclusive = true;
                }
                // 先绑定最左上界, 再解析 Comparable<T> 等实参中的自引用.
                bounds.putIfAbsent(name, "L" + owner + ";");
                parts.add(classType(owner, 0).source());
            } while (take(':'));
            return name + " extends " + String.join(" & ", parts);
        }

        // 迭代消费数组前缀, 泛型实参只能是引用类型, 包括基本类型数组.
        private Type type(int depth) {
            int dimensions = 0;
            while (take('[')) {
                if (++dimensions > MAX_DIMENSIONS) {
                    throw new IllegalArgumentException();
                }
            }
            char tag = next();
            Type element = switch (tag) {
                case 'T' -> variable();
                case 'L' -> classType(owner(), depth);
                default -> {
                    if ((depth > 0 && dimensions == 0) || "ZBCSIJFD".indexOf(tag) < 0) {
                        throw new IllegalArgumentException();
                    }
                    String descriptor = String.valueOf(tag);
                    yield new Type(ClassDesc.ofDescriptor(descriptor).displayName(), descriptor);
                }
            };
            return dimensions == 0 ? element : new Type(element.source() + "[]".repeat(dimensions),
                    "[".repeat(dimensions) + element.erased());
        }

        // 未声明的变量即使位于被擦除的实参内部也要拒绝.
        private Type variable() {
            int start = index;
            while (!take(';')) {
                next();
            }
            String name = text.substring(start, index - 1);
            String erased = bounds.get(name);
            if (erased == null) {
                throw new IllegalArgumentException();
            }
            return new Type(name, erased);
        }

        // 参数化类只在源码中保留实参, 擦除仍使用原始内部名.
        private Type classType(String owner, int depth) {
            String source = DexTypes.sourceName(owner);
            if (take('<')) {
                int count = arity(owner);
                List<String> arguments = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    arguments.add(argument(depth + 1));
                }
                expect('>');
                source += "<" + String.join(", ", arguments) + ">";
            }
            expect(';');
            return new Type(source, "L" + owner + ";");
        }

        // 只有实参位置允许通配符, 带界通配符仍按同一层的引用类型校验.
        private String argument(int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException();
            }
            if (take('*')) {
                return "?";
            }
            if (take('+')) {
                return "? extends " + type(depth).source();
            }
            if (take('-')) {
                return "? super " + type(depth).source();
            }
            return type(depth).source();
        }

        // 原型不含泛型元数, 仅接受已知实参数量且没有额外上界约束的常用类型.
        private static int arity(String owner) {
            return switch (owner) {
                case "java/lang/Class", "java/lang/Iterable", "java/lang/Comparable", "java/util/Collection",
                        "java/util/List", "java/util/ArrayList", "java/util/LinkedList", "java/util/Set",
                        "java/util/HashSet", "java/util/LinkedHashSet", "java/util/Queue", "java/util/Deque",
                        "java/util/Iterator", "java/util/Optional", "java/util/Comparator", "java/util/stream/Stream",
                        "java/util/function/Supplier", "java/util/function/Consumer",
                        "java/util/function/Predicate" -> 1;
                case "java/util/Map", "java/util/HashMap", "java/util/LinkedHashMap",
                        "java/util/function/Function" -> 2;
                default -> throw new IllegalArgumentException();
            };
        }

        // 逐段验证内部名, 保留分隔符给调用方检查.
        private String owner() {
            int start = index;
            while (index < text.length() && text.charAt(index) != '<' && text.charAt(index) != ';') {
                index++;
            }
            String owner = text.substring(start, index);
            if (!DexTypes.validOwner(owner)) {
                throw new IllegalArgumentException();
            }
            int slash = owner.indexOf('/');
            roots.add(slash < 0 ? owner : owner.substring(0, slash));
            return owner;
        }

        // 截断签名统一视为非法输入.
        private char next() {
            if (index == text.length()) {
                throw new IllegalArgumentException();
            }
            return text.charAt(index++);
        }

        // 仅在匹配时消费可选字符.
        private boolean take(char token) {
            if (index == text.length() || text.charAt(index) != token) {
                return false;
            }
            index++;
            return true;
        }

        // 强制匹配必需的语法字符.
        private void expect(char token) {
            if (next() != token) {
                throw new IllegalArgumentException();
            }
        }
    }
}
