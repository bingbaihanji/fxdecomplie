package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_ENUM;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_SYNTHETIC;
import static com.bingbaihanji.bdec.dex.DexChecks.require;
import static com.bingbaihanji.bdec.dex.DexCodeReader.ACC_CONSTRUCTOR;
import static java.lang.reflect.Modifier.FINAL;
import static java.lang.reflect.Modifier.PRIVATE;
import static java.lang.reflect.Modifier.PROTECTED;
import static java.lang.reflect.Modifier.PUBLIC;
import static java.lang.reflect.Modifier.STATIC;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 仅当全部字段和方法均为简单枚举的隐式实现时, 才用常量声明替代这些方法. */
final class DexEnumDeclaration {
    // 编译器注入的名称和序号参数不出现在源码构造器中.
    private static final String INIT = "(Ljava/lang/String;I)V";
    // 编译器生成的常量数组字段.
    private static final String VALUES = "$VALUES";

    // 只提供无状态声明入口.
    private DexEnumDeclaration() {
        throw new AssertionError();
    }

    // 类标志, 父边和成员关系已由调用方核准. 成员枚举隐含 static 和 final.
    static String render(String owner, DexMemberClass member, DexHierarchy.Node node, Map<String, DexCode> methods) {
        String type = "L" + owner + ";";
        String array = "[" + type;
        var constants = fields(owner, type, node.fields());
        var init = new DexCode.Method(owner, "<init>", INIT, PRIVATE | ACC_CONSTRUCTOR);
        var factory = new DexCode.Method(owner, "$values", "()" + array, PRIVATE | STATIC | ACC_SYNTHETIC);
        var clinit = new DexCode.Method(owner, "<clinit>", "()V", STATIC | ACC_CONSTRUCTOR);
        var values = new DexCode.Method(owner, "values", "()" + array, PUBLIC | STATIC);
        var lookup = new DexCode.Method(owner, "valueOf", "(Ljava/lang/String;)" + type, PUBLIC | STATIC);
        var expected = Set.of(init, factory, clinit, values, lookup);
        require(node.methods().size() == expected.size()
                && node.methods().containsAll(expected) && methods.size() == expected.size());
        constructor(body(methods, init, 3, 3, 3));
        var order = initialization(body(methods, clinit, 3, 0, 3), constants, init, factory, type);
        verifyArray(methods, factory, order, array);
        verifyValues(body(methods, values, 1, 0, 1), owner, array);
        verifyLookup(body(methods, lookup, 2, 1, 2), owner);
        String access = Modifier.toString(member.accessFlags() & (PUBLIC | PRIVATE | PROTECTED));
        return (access.isEmpty() ? "" : access + " ") + "enum " + member.simpleName() + " {\n    "
                + String.join(", ", order) + "\n}\n";
    }

    // 数组长度和序号只识别非负 const/4, 不推测更大枚举的其他初始化布局.
    private static Set<String> fields(String owner, String type, List<DexHierarchy.Member> fields) {
        require(fields.size() >= 2 && fields.size() <= 8);
        var names = new HashSet<String>();
        boolean array = false;
        for (var field : fields) {
            require(owner.equals(field.owner()) && !field.runtimeValue());
            if (VALUES.equals(field.name())) {
                require(!array && field.flags() == (PRIVATE | STATIC | FINAL | ACC_SYNTHETIC)
                        && ("[" + type).equals(field.descriptor()));
                array = true;
            } else {
                require(field.flags() == (PUBLIC | STATIC | FINAL | ACC_ENUM) && type.equals(field.descriptor()));
                require(DexTypes.validName(field.name())
                        && field.name().codePoints().noneMatch(Character::isIdentifierIgnorable)
                        && names.add(field.name()));
            }
        }
        require(array);
        return names;
    }

    // 按完整原型和声明标志匹配, 拒绝额外控制流或不可保留的签名.
    private static DexCode body(Map<String, DexCode> methods, DexCode.Method method, int registers, int in, int out) {
        var code = methods.get(method.name() + method.descriptor());
        require(code != null && code.accessFlags() == method.accessFlags() && code.registers() == registers
                && code.inputs() == in && code.outputs() == out
                && code.handlers().isEmpty() && code.exceptions().isEmpty());
        require(code.signature().isEmpty() || method.name().equals("<init>") && code.signature().equals("()V"));
        return code;
    }

    // 仅允许将 this, name, ordinal 原样传给 Enum 构造器后立即返回.
    private static void constructor(DexCode code) {
        var w = code.units();
        require(w.length == 4 && w[0] == 0x3070 && w[2] == 0x210 && w[3] == 0x0e);
        var parent = new DexCode.Method("java/lang/Enum", "<init>", INIT, -1);
        require(parent.equals(code.methods().get(Short.toUnsignedInt(w[1]))));
    }

    // 每组严格为 new-instance, const-string, const/4, invoke-direct, sput-object. 字段表顺序不代表序号.
    private static List<String> initialization(DexCode code, Set<String> remaining, DexCode.Method init,
                                               DexCode.Method factory, String type) {
        var w = code.units();
        int end = remaining.size() * 10;
        require(w.length == end + 7);
        var names = new ArrayList<String>(remaining.size());
        for (int pc = 0; pc < end; pc += 10) {
            require(w[pc] == 0x22 && init.owner().equals(code.types().get(Short.toUnsignedInt(w[pc + 1]))));
            require(w[pc + 2] == 0x11a && w[pc + 4] == (names.size() << 12 | 0x212));
            String name = code.strings().get(Short.toUnsignedInt(w[pc + 3]));
            require(remaining.remove(name));
            require(w[pc + 5] == 0x3070 && init.equals(code.methods().get(Short.toUnsignedInt(w[pc + 6])))
                    && w[pc + 7] == 0x210 && w[pc + 8] == 0x69);
            field(code, w[pc + 9], init.owner(), name, type);
            names.add(name);
        }
        // 所有常量完成写入之后才能调用工厂, 结果只允许保存到本类数组.
        require(w[end] == 0x71 && factory.equals(code.methods().get(Short.toUnsignedInt(w[end + 1])))
                && w[end + 2] == 0 && w[end + 3] == 0x0c && w[end + 4] == 0x69 && w[end + 6] == 0x0e);
        field(code, w[end + 5], init.owner(), VALUES, "[" + type);
        return names;
    }

    // 枚举读取路径只提供原始字段引用, 每次读写都与已验证的本类声明逐项比对.
    private static void field(DexCode code, short id, String owner, String name, String descriptor) {
        require(new DexCode.FieldRef(owner, name, descriptor).equals(code.fieldRefs().get(Short.toUnsignedInt(id))));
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
