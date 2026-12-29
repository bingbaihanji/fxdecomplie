package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_ENUM;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_SYNTHETIC;
import static com.bingbaihanji.bdec.dex.DexChecks.require;
import static com.bingbaihanji.bdec.dex.DexMemberFlags.ACC_CONSTRUCTOR;
import static java.lang.reflect.Modifier.FINAL;
import static java.lang.reflect.Modifier.PUBLIC;
import static java.lang.reflect.Modifier.STATIC;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 验证 javac 合成映射类的完整静态初始化, 不向普通字段解析开放 synthetic 声明. */
final class DexEnumSwitchMap {
    // 只允许逐项忽略运行期缺失的枚举常量.
    private static final String MISSING_FIELD = "java/lang/NoSuchFieldError";

    // 解析不保留跨请求状态.
    private DexEnumSwitchMap() {
        throw new AssertionError();
    }

    // 声明和初始化器必须来自同一份本地定义, 不能只凭字段前缀判断.
    static Map<Integer, String> read(DexWorkspace workspace, String caller, DexCode.FieldRef field, String enumOwner) {
        String holder = field.owner();
        require(DexTypes.validOwner(caller) && holder.startsWith(caller + "$")
                && DexHierarchy.visibleType(holder, caller, 0) && !workspace.libraryContains(holder)
                && field.name().equals("$SwitchMap$" + enumOwner.replace('/', '$')));
        var def = workspace.definition(holder).orElseThrow(IllegalArgumentException::new);
        var node = workspace.metadata(holder).node();
        var member = new DexHierarchy.Member(holder, field.name(), "[I", STATIC | FINAL | ACC_SYNTHETIC);
        var method = new DexCode.Method(holder, "<clinit>", "()V", STATIC | ACC_CONSTRUCTOR);
        require(node.flags() == ACC_SYNTHETIC && "java/lang/Object".equals(node.parent()) && node.interfaces().isEmpty()
                && node.fields().equals(List.of(member)) && node.methods().equals(List.of(method))
                && def.reader().classSignature(def.entry()).isEmpty() && workspace.definition(MISSING_FIELD).isEmpty());
        var code = def.read(holder, "<clinit>()V").orElseThrow(IllegalArgumentException::new);
        require(code.inputs() == 0 && code.outputs() == 1 && code.exceptions().isEmpty() && code.signature().isEmpty());
        var constants = constants(workspace, caller, holder, enumOwner);
        var words = code.units();
        int array = allocation(code, words, field, enumOwner);
        var labels = new HashMap<Integer, String>();
        int pc = 9;
        for (var handler : code.handlers()) {
            require(handler.start() == pc && MISSING_FIELD.equals(handler.type()));
            pc = entry(code, words, pc, array, field, constants, labels);
            require(handler.end() == pc);
            // Debug 跳过 move-exception, Release 可让异常和正常路径直接共享下一项.
            if (handler.target() != pc) {
                require(handler.target() == pc + 1 && pc <= words.length - 3 && words[pc] == 0x0228
                        && (words[pc + 1] & 255) == 0x0d
                        && Short.toUnsignedInt(words[pc + 1]) >>> 8 < code.registers());
                pc += 2;
            }
        }
        require(!labels.isEmpty() && pc == words.length - 1 && words[pc] == 0x0e);
        return Map.copyOf(labels);
    }

    // 使用点和初始化器必须调用同一个枚举类型的无参虚方法, 且不能携带多余的寄存器位.
    static void verifyOrdinal(short[] words, int pc, DexTypedCall call, String enumOwner) {
        require((words[pc] == 0x106e && (words[pc + 2] & 0xfff0) == 0 || words[pc] == 0x0174)
                && call.method().equals(new DexCode.Method(enumOwner, "ordinal", "()I", -1))
                && (words[pc + 3] & 255) == 0x0a);
    }

    // 复用成员枚举的构造序号, values 克隆及隐式方法核验. 不按声明列表的顺序推断映射值.
    private static Set<DexCode.FieldRef> constants(DexWorkspace workspace, String caller, String holder, String owner) {
        var member = workspace.definition(owner).flatMap(def -> def.memberClass(owner))
                .orElseThrow(IllegalArgumentException::new);
        var enclosing = workspace.definition(member.enclosing()).orElseThrow(IllegalArgumentException::new);
        require(enclosing.declaresMember(owner));
        String type = "L" + owner + ";";
        workspace.type(type, caller);
        workspace.type(type, holder);
        workspace.enumSource(owner, member);
        workspace.node("java/lang/Enum").ifPresent(base -> require(base.methods().contains(
                new DexCode.Method("java/lang/Enum", "ordinal", "()I", PUBLIC | FINAL))));
        var constants = new HashSet<DexCode.FieldRef>();
        for (var field : workspace.metadata(owner).node().fields()) {
            if (field.flags() == (ACC_ENUM | PUBLIC | STATIC | FINAL)) {
                constants.add(new DexCode.FieldRef(owner, field.name(), type));
            }
        }
        return constants;
    }

    // 只接受通过本枚举 values().length 分配并立即保存到目标字段的 int 数组.
    private static int allocation(DexCode code, short[] words, DexCode.FieldRef field, String owner) {
        require(words.length >= 10 && words[0] == 0x71 && words[2] == 0 && (words[3] & 255) == 0x0c);
        var factory = new DexCode.Method(owner, "values", "()[L" + owner + ";", -1);
        require(factory.equals(code.methods().get(Short.toUnsignedInt(words[1]))));
        var length = DexArrayOp.read(words, 4, code.registers());
        var array = DexArrayOp.read(words, 5, code.registers());
        require(length.op() == 0x21 && length.array() == Short.toUnsignedInt(words[3]) >>> 8
                && array.op() == 0x23 && array.index() == length.value()
                && "[I".equals(code.types().get(Short.toUnsignedInt(words[6])))
                && words[7] == (array.value() << 8 | 0x69)
                && field.equals(code.fieldRefs().get(Short.toUnsignedInt(words[8]))));
        return array.value();
    }

    // 每项都要证明 aput 的数组, 下标和值来自三个独立槽. 仅首项可复用分配结果.
    private static int entry(DexCode code, short[] words, int pc, int array, DexCode.FieldRef field,
                             Set<DexCode.FieldRef> constants, Map<Integer, String> labels) {
        require(pc <= words.length - 9);
        if (field.equals(code.fieldRefs().get(Short.toUnsignedInt(words[pc + 1])))) {
            require((words[pc] & 255) == 0x62 && pc <= words.length - 11);
            array = Short.toUnsignedInt(words[pc]) >>> 8;
            pc += 2;
        } else {
            require(labels.isEmpty());
        }
        var constant = code.fieldRefs().get(Short.toUnsignedInt(words[pc + 1]));
        int value = Short.toUnsignedInt(words[pc]) >>> 8;
        require((words[pc] & 255) == 0x62 && constants.remove(constant) && value != array);
        var call = DexTypedCall.read(code, words, pc + 2);
        verifyOrdinal(words, pc + 2, call, constant.owner());
        require(call.receiver() == value);
        int index = Short.toUnsignedInt(words[pc + 5]) >>> 8;
        int literal = words[pc + 6];
        int key = literal >> 12;
        var store = DexArrayOp.read(words, pc + 7, code.registers());
        require((literal & 255) == 0x12 && key > 0 && store.op() == 0x4b && store.array() == array
                && store.index() == index && store.value() == ((literal >>> 8) & 15)
                && array != index && array != store.value() && index != store.value());
        require(labels.put(key, constant.name()) == null);
        return pc + 9;
    }
}
