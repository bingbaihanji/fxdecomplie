package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_ENUM;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_SYNTHETIC;
import static com.bingbaihanji.bdec.dex.DexChecks.require;
import static com.bingbaihanji.bdec.dex.DexMemberFlags.ACC_CONSTRUCTOR;
import static com.bingbaihanji.bdec.dex.DexEnumConstant.VALUES;
import static com.bingbaihanji.bdec.dex.DexEnumConstant.field;
import static java.lang.reflect.Modifier.FINAL;
import static java.lang.reflect.Modifier.PRIVATE;
import static java.lang.reflect.Modifier.PROTECTED;
import static java.lang.reflect.Modifier.PUBLIC;
import static java.lang.reflect.Modifier.STATIC;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按声明和方法体共同证明枚举隐式实现, 实例状态只接受构造参数直接初始化的整数字段. */
final class DexEnumDeclaration {
    // 编译器注入的名称和序号参数不出现在源码构造器中.
    private static final String INIT = "(Ljava/lang/String;I)V";

    // 枚举和根类已有的无参方法不能被同名整数取值方法覆盖.
    private static final Set<String> RESERVED = Set.of("values", "$values", "name", "ordinal", "toString", "hashCode",
            "getDeclaringClass", "describeConstable", "getClass", "clone", "finalize", "wait", "notify", "notifyAll");
    // 成员既不能有额外标志, 也不能同时出现多个可见性.
    private static final int VISIBILITY = PUBLIC | PRIVATE | PROTECTED;

    /** 字段表只提供声明, 构造顺序由初始化器的实际写入证明. */
    private record Fields(Set<String> constants, Map<String, DexHierarchy.Member> instances) {}

    // 只提供无状态声明入口.
    private DexEnumDeclaration() {
        throw new AssertionError();
    }

    // 类标志, 父边和成员关系已由调用方核准. 成员枚举隐含 static 和 final.
    static String render(String owner, DexMemberClass member, DexHierarchy.Node node, Map<String, DexCode> methods) {
        String type = "L" + owner + ";";
        String array = "[" + type;
        var fields = fields(owner, type, node.fields());
        int count = fields.instances.size();
        String descriptor = "(Ljava/lang/String;I" + "I".repeat(count) + ")V";
        var init = new DexCode.Method(owner, "<init>", descriptor, PRIVATE | ACC_CONSTRUCTOR);
        var factory = new DexCode.Method(owner, "$values", "()" + array, PRIVATE | STATIC | ACC_SYNTHETIC);
        var clinit = new DexCode.Method(owner, "<clinit>", "()V", STATIC | ACC_CONSTRUCTOR);
        var values = new DexCode.Method(owner, "values", "()" + array, PUBLIC | STATIC);
        var lookup = new DexCode.Method(owner, "valueOf", "(Ljava/lang/String;)" + type, PUBLIC | STATIC);
        var expected = Set.of(init, factory, clinit, values, lookup);
        require(node.methods().containsAll(expected) && methods.size() == node.methods().size());
        var body = body(methods, init, 3 + count, 3 + count, 3);
        var members = new StringBuilder(constructor(body, owner, member.simpleName(), fields.instances));
        for (var method : node.methods()) {
            if (!expected.contains(method)) {
                members.append(getter(owner, fields.instances, method, methods));
            }
        }
        var start = methods.get("<clinit>()V");
        require(start != null && start.registers() >= 3 && start.registers() <= 3 + count);
        var code = body(methods, clinit, start.registers(), 0, 3 + count);
        var constants = DexEnumConstant.read(code, fields.constants, init, factory);
        verifyArray(methods, factory, constants.stream().map(DexEnumConstant::name).toList(), array);
        verifyValues(body(methods, values, 1, 0, 1), owner, array);
        verifyLookup(body(methods, lookup, 2, 1, 2), owner);
        String access = Modifier.toString(member.accessFlags() & VISIBILITY);
        return (access.isEmpty() ? "" : access + " ") + "enum " + member.simpleName() + " {\n    "
                + String.join(", ", constants.stream().map(DexEnumConstant::source).toList()) + members + "\n}\n";
    }

    // 常量数组仍限于已验证的七项以内布局, 构造调用最多占用五个寄存器字.
    private static Fields fields(String owner, String type, List<DexHierarchy.Member> fields) {
        require(fields.size() >= 2 && fields.size() <= 10);
        var names = new HashSet<String>();
        var constants = new HashSet<String>();
        var instances = new HashMap<String, DexHierarchy.Member>();
        for (var field : fields) {
            require(owner.equals(field.owner()) && !field.runtimeValue() && validName(field.name())
                    && names.add(field.name()));
            if (VALUES.equals(field.name())) {
                require(field.flags() == (PRIVATE | STATIC | FINAL | ACC_SYNTHETIC)
                        && ("[" + type).equals(field.descriptor()));
            } else if (field.flags() == (PUBLIC | STATIC | FINAL | ACC_ENUM)) {
                require(type.equals(field.descriptor()));
                constants.add(field.name());
            } else {
                require((field.flags() & ~VISIBILITY) == FINAL && Integer.bitCount(field.flags() & VISIBILITY) <= 1
                        && field.descriptor().equals("I"));
                instances.put(field.name(), field);
            }
        }
        require(names.contains(VALUES) && !constants.isEmpty() && constants.size() <= 7 && instances.size() <= 2);
        return new Fields(Set.copyOf(constants), Map.copyOf(instances));
    }

    // Java 编译器会忽略部分标识符字符, 禁止还原后重名.
    private static boolean validName(String name) {
        return DexTypes.validName(name) && name.codePoints().noneMatch(Character::isIdentifierIgnorable);
    }

    // 按完整原型和声明标志匹配, 拒绝额外控制流或不可保留的签名.
    private static DexCode body(Map<String, DexCode> methods, DexCode.Method method, int registers, int in, int out) {
        var code = methods.get(method.name() + method.descriptor());
        require(code != null && code.accessFlags() == method.accessFlags() && code.registers() == registers
                && code.inputs() == in && code.outputs() == out
                && code.handlers().isEmpty() && code.exceptions().isEmpty());
        require(code.signature().isEmpty() || method.name().equals("<init>")
                && code.signature().equals("(" + "I".repeat(in - 3) + ")V"));
        return code;
    }

    // 核对父构造器和每次 iput 的参数槽, 拒绝重复写入或把 name 和 ordinal 当作用户参数.
    private static String constructor(DexCode code, String owner, String simple,
                                      Map<String, DexHierarchy.Member> fields) {
        var w = code.units();
        require(w.length == 4 + 2 * fields.size() && w[0] == 0x3070 && w[2] == 0x210 && w[w.length - 1] == 0x0e);
        var parent = new DexCode.Method("java/lang/Enum", "<init>", INIT, -1);
        require(parent.equals(code.methods().get(Short.toUnsignedInt(w[1]))));
        if (fields.isEmpty()) {
            return "";
        }
        var declarations = new StringBuilder(";\n");
        var args = new ArrayList<String>();
        var assignments = new StringBuilder();
        var assigned = new HashSet<String>();
        for (int pc = 3; pc < w.length - 1; pc += 2) {
            require(w[pc] == ((3 + args.size()) << 8 | 0x59));
            var field = instanceField(code, w[pc + 1], owner, fields);
            String name = field.name();
            require(assigned.add(name));
            declarations.append("    ").append(Modifier.toString(field.flags())).append(" int ")
                    .append(name).append(";\n");
            args.add("int " + name);
            assignments.append("        this.").append(name).append(" = ").append(name).append(";\n");
        }
        return declarations + "\n    private " + simple + "(" + String.join(", ", args) + ") {\n"
                + assignments + "    }";
    }

    // 只接受 this 字段读取后立即原样返回, 不能丢弃其他方法或将计算结果降级为取值方法.
    private static String getter(String owner, Map<String, DexHierarchy.Member> fields, DexCode.Method method,
                                 Map<String, DexCode> methods) {
        int flags = method.accessFlags();
        require(owner.equals(method.owner()) && validName(method.name()) && !RESERVED.contains(method.name())
                && method.descriptor().equals("()I") && (flags & ~(VISIBILITY | FINAL)) == 0
                && Integer.bitCount(flags & VISIBILITY) <= 1);
        var code = body(methods, method, 2, 1, 0);
        var w = code.units();
        require(w.length == 3 && w[0] == 0x1052 && w[2] == 0x0f);
        String field = instanceField(code, w[1], owner, fields).name();
        String prefix = flags == 0 ? "" : Modifier.toString(flags) + " ";
        return "\n\n    " + prefix + "int " + method.name() + "() {\n        return this." + field + ";\n    }";
    }

    // 读写必须指向本枚举已声明的整数实例字段, 不能以同名的静态或外部引用替代.
    private static DexHierarchy.Member instanceField(DexCode code, short id, String owner,
                                                      Map<String, DexHierarchy.Member> fields) {
        var ref = code.fieldRefs().get(Short.toUnsignedInt(id));
        require(ref != null && owner.equals(ref.owner()) && ref.descriptor().equals("I")
                && fields.containsKey(ref.name()));
        return fields.get(ref.name());
    }

    // 两种 D8 数组构造均须与初始化顺序完全一致, 禁止重复读取或跳过任何常量.
    private static void verifyArray(Map<String, DexCode> methods, DexCode.Method factory, List<String> names,
                                    String array) {
        int count = names.size();
        var candidate = methods.get(factory.name() + factory.descriptor());
        require(candidate != null);
        boolean filled = candidate.outputs() != 0;
        var code = body(methods, factory, filled ? count : 3, 0, filled ? count : 0);
        var w = code.units();
        if (filled) {
            // sget-object v0..vN 后按同一顺序构造数组并返回 v0.
            int end = 2 * count;
            require(w.length == end + 5 && DexFilledArray.supports(w[end] & 255) && w[end + 3] == 0x0c
                    && w[end + 4] == 0x11);
            var filledArray = DexFilledArray.read(code, w, end);
            require(array.equals(filledArray.descriptor()) && filledArray.sources().size() == count);
            for (int i = 0; i < count; i++) {
                require(w[2 * i] == (i << 8 | 0x62) && filledArray.sources().get(i) == i);
                field(code, w[2 * i + 1], factory.owner(), names.get(i), array.substring(1));
            }
        } else {
            // v0 为固定长度数组, v1 和 v2 分别为常量及其连续下标.
            require(w.length == count * 5 + 4 && w[0] == (count << 12 | 0x12) && w[1] == 0x23
                    && array.equals(code.types().get(Short.toUnsignedInt(w[2]))) && w[w.length - 1] == 0x11);
            for (int i = 0; i < count; i++) {
                int pc = 3 + 5 * i;
                require(w[pc] == 0x162 && w[pc + 2] == (i << 12 | 0x212)
                        && w[pc + 3] == 0x14d && w[pc + 4] == 0x200);
                field(code, w[pc + 1], factory.owner(), names.get(i), array.substring(1));
            }
        }
    }

    // values 必须克隆本类数组, 不能直接泄漏静态数组引用.
    private static void verifyValues(DexCode code, String owner, String array) {
        var w = code.units();
        require(w.length == 9 && w[0] == 0x62 && w[2] == 0x106e && w[4] == 0);
        field(code, w[1], owner, VALUES, array);
        var clone = new DexCode.Method(array, "clone", "()Ljava/lang/Object;", -1);
        require(clone.equals(code.methods().get(Short.toUnsignedInt(w[3]))));
        castResult(code, w, array, 0);
    }

    // valueOf 必须使用本类字面量及原始字符串, 调用结束后允许复用参数槽.
    private static void verifyLookup(DexCode code, String owner) {
        var w = code.units();
        require(w.length == 9 && w[0] == 0x1c && owner.equals(code.types().get(Short.toUnsignedInt(w[1])))
                && w[2] == 0x2071 && w[4] == 0x10);
        var lookup = new DexCode.Method("java/lang/Enum", "valueOf",
                "(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Enum;", -1);
        require(lookup.equals(code.methods().get(Short.toUnsignedInt(w[3]))));
        castResult(code, w, owner, Short.toUnsignedInt(w[5]) >>> 8);
    }

    // move-result-object, check-cast 和 return-object 必须指向同一有效寄存器.
    private static void castResult(DexCode code, short[] w, String type, int slot) {
        int reg = slot << 8;
        require(slot < code.registers() && w[5] == (reg | 0x0c) && w[6] == (reg | 0x1f)
                && type.equals(code.types().get(Short.toUnsignedInt(w[7]))) && w[8] == (reg | 0x11));
    }
}
