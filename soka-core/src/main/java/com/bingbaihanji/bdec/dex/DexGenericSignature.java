package com.bingbaihanji.bdec.dex;

import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

/** 已按 DEX 方法原型核对擦除的泛型声明片段, 所有类名均使用源码全名. */
record DexGenericSignature(String prefix, List<String> parameters, String result, Map<String, String> bounds) {
    // 限制元数据总量和递归层数, 数组维数单独按描述符上限检查.
    private static final int MAX_LENGTH = 8192;
    private static final int MAX_DEPTH = 16;
    private static final int MAX_DIMENSIONS = 255;
    // 类和方法共享变量预算, 外部声明的元数也须在分配实参列表前检查.
    private static final int MAX_VARIABLES = 16;
    private static final String OBJECT = "Ljava/lang/Object;";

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
        return parse(signature, proto, List.of(), owner -> -1);
    }

    /** 类变量只参与擦除和名称校验, 自定义类型的元数由调用方按内部名核准. */
    static DexGenericSignature parse(String signature, MethodTypeDesc proto, List<String> classVariables,
                                     ToIntFunction<String> customArity) {
        return parse(signature, proto, classVariables, customArity, name -> {});
    }

    // 解析工作区签名时, 包括被擦除的嵌套类型也必须对调用方可见.
    static DexGenericSignature parse(String signature, MethodTypeDesc proto, List<String> classVariables,
                                     ToIntFunction<String> customArity, Consumer<String> checkOwner) {
        return method(signature, proto, DexClassVariables.unbounded(classVariables), customArity, checkOwner);
    }

    // 类变量只导入擦除表, 方法声明不会再次输出类形参.
    static DexGenericSignature method(String signature, MethodTypeDesc proto, DexClassVariables scope,
                                      ToIntFunction<String> customArity, Consumer<String> checkOwner) {
        if (proto == null || scope == null || customArity == null || checkOwner == null) {
            throw new IllegalArgumentException();
        }
        var parser = new Parser(signature, customArity, checkOwner, Context.DECLARATION);
        parser.bounds.putAll(scope.bounds());
        return parser.method(proto);
    }

    // 字段仍只接受参数化类, 或已绑定的类变量及其一维数组.
    static String field(String signature, ClassDesc expected, DexClassVariables scope) {
        return field(signature, expected, scope, owner -> -1);
    }

    // 只有字段实参可查询本地声明, 不改变字段最外层允许的类型.
    static String field(String signature, ClassDesc expected, DexClassVariables scope,
                        ToIntFunction<String> customArity) {
        var parser = new Parser(signature, customArity, name -> {}, Context.FIELD);
        if (expected == null || scope == null || customArity == null || !signature.startsWith("L")
                && !signature.startsWith("T") && !signature.startsWith("[T")) {
            throw new IllegalArgumentException();
        }
        parser.bounds.putAll(scope.bounds());
        Type field = parser.type(0);
        parser.finish();
        return field.checked(expected);
    }

    // 无界父边和旧方法入口只有名称, 仍按完整的无界类签名预算校验.
    static DexClassVariables unbounded(List<String> names) {
        if (names == null || names.size() > MAX_VARIABLES) {
            throw new IllegalArgumentException();
        }
        if (names.isEmpty()) {
            return DexClassVariables.EMPTY;
        }
        var parser = new Parser("", owner -> -1, name -> {}, Context.DECLARATION);
        int remaining = MAX_LENGTH - OBJECT.length() - 2;
        for (String name : names) {
            if (name == null || name.length() > remaining - OBJECT.length() - 1) {
                throw new IllegalArgumentException();
            }
            remaining -= name.length() + OBJECT.length() + 1;
            checkText(name);
            parser.addClassVariable(name);
        }
        String prefix = "<" + String.join(", ", parser.bounds.keySet()) + ">";
        return new DexClassVariables(prefix, parser.bounds);
    }

    // 类声明没有工作区可见性回调, 上界和嵌套实参只允许已核准的平台类型.
    static DexClassVariables classScope(String signature) {
        var parser = new Parser(signature, owner -> -1, owner -> {
            if (!publicPlatformType(owner)) {
                throw new IllegalArgumentException();
            }
        }, Context.CLASS);
        if (signature.isEmpty()) {
            return DexClassVariables.EMPTY;
        }
        parser.expect('<');
        String prefix = parser.declarations();
        parser.expectObject();
        parser.finish();
        return new DexClassVariables(prefix, parser.bounds);
    }

    /** 空串表示无类签名. 其余仅接受无界形参和唯一的 Object 父类, 保留声明顺序. */
    static List<String> classVariables(String signature) {
        var parser = new Parser(signature, owner -> -1, name -> {}, Context.DECLARATION);
        if (signature.isEmpty()) {
            return List.of();
        }
        parser.expect('<');
        parser.classDeclarations();
        parser.expectObject();
        parser.finish();
        return List.copyOf(parser.bounds.keySet());
    }

    /** 当前子类的有序形参和直接父类的完整源码类型, 不替换上层变量. */
    record Parent(List<String> variables, String source) {
        // 隔离声明列表, 防止后续绑定改变形参顺序.
        Parent {
            variables = List.copyOf(variables);
        }
    }

    /** 仅解析一个参数化父类. 自定义声明由调用方核准, 元数为零表示已确认非泛型. */
    static Parent parent(String signature, String expectedParent, ToIntFunction<String> customArity,
                         Consumer<String> verifyType) {
        return parent(signature, expectedParent, customArity, verifyType, false);
    }

    // 单继承接口以 Object 开头, 后续只能出现与 class_def 唯一父接口一致的参数化类型.
    static Parent parent(String signature, String expectedParent, ToIntFunction<String> customArity,
                         Consumer<String> verifyType, boolean interfaceEdge) {
        if (!DexTypes.validOwner(expectedParent) || customArity == null || verifyType == null
                || expectedParent.equals("java/lang/Object") || INDEPENDENT_INTERFACES.contains(expectedParent)
                || EXCLUSIVE_INTERFACES.contains(expectedParent) || expectedParent.equals("java/lang/Class")
                || expectedParent.equals("java/util/Optional")) {
            throw new IllegalArgumentException();
        }
        var parser = new Parser(signature, customArity, verifyType, Context.PARENT);
        if (parser.take('<')) {
            parser.classDeclarations();
        }
        if (interfaceEdge) {
            parser.expectObject();
        }
        // 直接比较原始内部名, 不把数组或擦除相同的变量当作父类.
        parser.expect('L');
        String owner = parser.owner();
        if (!owner.equals(expectedParent)) {
            throw new IllegalArgumentException();
        }
        String source = parser.classType(owner, 0).source();
        parser.finish();
        return new Parent(List.copyOf(parser.bounds.keySet()), source);
    }

    // 未加载 SDK 时只接受已核实的公开平台类型, 不推断未公开的实现类.
    static boolean publicPlatformType(String owner) {
        return Parser.platformArity(owner) > 0 || INDEPENDENT_INTERFACES.contains(owner)
                || EXCLUSIVE_INTERFACES.contains(owner) || switch (owner) {
            case "java/lang/Object", "java/lang/Number", "java/lang/String", "java/lang/Integer", "java/lang/Long",
                    "java/lang/Double", "java/lang/Float", "java/lang/Boolean", "java/lang/Short", "java/lang/Byte",
                    "java/lang/Character", "java/lang/Void" -> true;
            default -> false;
        };
    }

    // 与 DEX 读取器的可打印 ASCII 范围一致, 不猜测含 $ 的二进制名.
    private static void checkText(String text) {
        if (text == null || text.length() > MAX_LENGTH
                || !text.chars().allMatch(c -> c > ' ' && c < 127 && c != '$')) {
            throw new IllegalArgumentException();
        }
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

    /** 继承实参不可直接使用通配符. 字段仅保留最外层通配符, 不猜测嵌套捕获的转换. */
    private enum Context { DECLARATION, CLASS, PARENT, FIELD }

    /** 单次解析的游标和变量表, 先绑定类变量再解析方法声明. */
    private static final class Parser {
        // 原始签名和下一个未消费字符的位置.
        private final String text;
        private int index;
        // 按声明顺序保存类型变量到上界描述符的映射.
        private final Map<String, String> bounds = new LinkedHashMap<>();
        // 只查询当前解析请求提供的自定义声明.
        private final ToIntFunction<String> customArity;
        private final Consumer<String> checkOwner;
        private final Context context;
        // 类型变量不能遮蔽已输出的限定名首段或默认包类名.
        private final Set<String> roots = new HashSet<>();

        // 为当前签名建立独立的解析状态.
        private Parser(String text, ToIntFunction<String> customArity, Consumer<String> checkOwner,
                       Context context) {
            checkText(text);
            this.text = text;
            this.customArity = customArity;
            this.checkOwner = checkOwner;
            this.context = context;
        }

        // 已消费左尖括号, 类形参只接受唯一且明确的 Object 上界.
        private void classDeclarations() {
            do {
                addClassVariable(declarationName());
                expectObject();
            } while (!take('>'));
        }

        // 无界类形参不能遮蔽自身上界 java.lang.Object 的包名.
        private void addClassVariable(String name) {
            checkVariable(name);
            if (name.equals("java")) {
                throw new IllegalArgumentException();
            }
            bounds.put(name, OBJECT);
        }

        // 类上界和父类必须逐字匹配 Object, 不接受具有相同擦除的其他签名.
        private void expectObject() {
            if (!text.startsWith(OBJECT, index)) {
                throw new IllegalArgumentException();
            }
            index += OBJECT.length();
        }

        // 消费到第一个冒号, 保留后续界限交给对应的声明解析器.
        private String declarationName() {
            int start = index;
            while (!take(':')) {
                next();
            }
            return text.substring(start, index - 1);
        }

        // 同时拒绝重复形参和方法形参对类形参的遮蔽.
        private void checkVariable(String name) {
            if (bounds.size() >= MAX_VARIABLES || bounds.containsKey(name)
                    || !DexTypes.validName(name) || !DexTypes.validOwner(name)) {
                throw new IllegalArgumentException();
            }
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
            finish();
            return new DexGenericSignature(prefix, parameters, result.checked(proto.returnType()), bounds);
        }

        // 禁止尾随接口或其他未消费内容, 变量不能遮蔽源码限定名.
        private void finish() {
            if (index != text.length() || bounds.keySet().stream().anyMatch(roots::contains)) {
                throw new IllegalArgumentException();
            }
        }

        // 按声明顺序绑定变量, 保留上界顺序以免改变擦除.
        private String declarations() {
            List<String> declarations = new ArrayList<>();
            do {
                String name = declarationName();
                checkVariable(name);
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
                if (INDEPENDENT_INTERFACES.contains(owner) || EXCLUSIVE_INTERFACES.contains(owner)
                        || context == Context.CLASS && platformArity(owner) != 0) {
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
                int count = context == Context.FIELD && depth == 0 ? platformArity(owner) : arity(owner);
                if (count == 0) {
                    throw new IllegalArgumentException();
                }
                List<String> arguments = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    arguments.add(argument(depth + 1));
                }
                expect('>');
                source += "<" + String.join(", ", arguments) + ">";
            } else if (context != Context.DECLARATION
                    && (depth == 0 && context != Context.CLASS || arity(owner) != 0)) {
                throw new IllegalArgumentException();
            }
            expect(';');
            return new Type(source, "L" + owner + ";");
        }

        // 只有实参位置允许通配符, 带界通配符仍按同一层的引用类型校验.
        private String argument(int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException();
            }
            if (context == Context.PARENT && depth == 1 || context == Context.FIELD && depth > 1) {
                return type(depth).source();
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

        // 平台白名单优先, 不允许外部声明覆盖平台元数或扩大白名单.
        private int arity(String owner) {
            int known = platformArity(owner);
            if (known > 0 || publicPlatformType(owner)) {
                return known;
            }
            if (owner.startsWith("java/") || owner.startsWith("javax/") || owner.startsWith("android/")) {
                throw new IllegalArgumentException();
            }
            int count = customArity.applyAsInt(owner);
            if (count < 0 || count > MAX_VARIABLES) {
                throw new IllegalArgumentException();
            }
            return count;
        }

        // 白名单内的平台类型均为公开类型, 其余类型不能仅凭包名前缀放行.
        private static int platformArity(String owner) {
            return switch (owner) {
                case "java/lang/Class", "java/lang/Iterable", "java/lang/Comparable", "java/util/Collection",
                        "java/util/List", "java/util/ArrayList", "java/util/LinkedList", "java/util/Set",
                        "java/util/HashSet", "java/util/LinkedHashSet", "java/util/Queue", "java/util/Deque",
                        "java/util/Iterator", "java/util/Optional", "java/util/Comparator", "java/util/stream/Stream",
                        "java/util/function/Supplier", "java/util/function/Consumer",
                        "java/util/function/Predicate" -> 1;
                case "java/util/Map", "java/util/HashMap", "java/util/LinkedHashMap",
                        "java/util/function/Function" -> 2;
                default -> 0;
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
            checkOwner.accept(owner);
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
