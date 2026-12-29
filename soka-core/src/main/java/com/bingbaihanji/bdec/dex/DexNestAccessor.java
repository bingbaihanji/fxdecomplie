package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.List;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 以原始名称和完整原型核验合成访问器, 仅在源码层使用别名或展开已证实的桥接体. */
final class DexNestAccessor {
    // D8 合成访问器的名称前缀.
    private static final String PREFIX = "-$$Nest$";


    // 无状态的桥接校验入口.
    private DexNestAccessor() {
        throw new AssertionError();
    }

    // 名称只用于筛选候选, 不证明桥接语义.
    static boolean matches(String name) {
        if (!name.startsWith(PREFIX) || name.length() > 256) {
            return false;
        }
        String rest = name.substring(PREFIX.length());
        for (String kind : List.of("fget", "fput", "sfget", "sfput", "m", "sm")) {
            if (rest.startsWith(kind) && DexTypes.validName(rest.substring(kind.length()))) {
                return true;
            }
        }
        return false;
    }

    // 静态方法桥不占用接收者槽, 实例字段读取则不能作为独立表达式语句.
    static boolean staticMethod(String name) {
        return name.startsWith(PREFIX + "sm");
    }

    static boolean fieldRead(String name) {
        return name.startsWith(PREFIX + "fget");
    }

    // EnclosingMethod 只有符号引用, 必须在外围类中重新核对声明.
    static void verifyEnclosingMethod(DexHierarchy.Node parent, DexCode.Method method) {
        var matches = parent.methods().stream().filter(m -> m.owner().equals(method.owner())
                && m.name().equals(method.name()) && m.descriptor().equals(method.descriptor())).toList();
        require(matches.size() == 1);
        int flags = matches.getFirst().accessFlags();
        require((flags & (Modifier.STATIC | Modifier.ABSTRACT | Modifier.NATIVE | AccessFlags.ACC_SYNTHETIC)) == 0);
    }

    // 已检查首条 iput-object. 只证明外围字段身份, 不消除构造器中的其他初始化动作.
    static void verifyCapture(DexCode init, String descriptor, boolean namedMember) {
        verifyCapture(init, descriptor, namedMember, "java/lang/Object");
    }

    // 只有外部已核验的直接父类才允许在 super 后执行同一套直线初始化校验.
    static void verifyCapture(DexCode init, String descriptor, boolean namedMember, String initializerParent) {
        var words = init.units();
        require(init.inputs() >= 2 && init.handlers().isEmpty() && words.length >= 6 && words[words.length - 1] == 0xe
                && ((words[2] & 255) == 0x70 || (words[2] & 255) == 0x76));
        var call = DexTypedCall.read(init, words, 2);
        var proto = MethodTypeDesc.ofDescriptor(descriptor);
        int self = init.registers() - init.inputs();
        require(proto.parameterCount() > 0 && self >= 0 && call.receiver() == self && call.method().name().equals("<init>")
                && call.method().accessFlags() == -1 && !DexConstructorBridge.hasMarker(descriptor));
        if (!call.method().descriptor().equals(proto.dropParameterTypes(0, 1).descriptorString())) {
            require(namedMember && call.method().owner().equals("java/lang/Object")
                    && call.method().descriptor().equals("()V"));
            verifyMemberAssignments(init, proto, self);
            return;
        }
        int slot = self + 2;
        for (var arg : call.arguments()) {
            require(arg.slot() == slot);
            slot += DexTypedRegisters.width(arg.type());
        }
        require(slot == init.registers());
        if (words.length > 6) {
            require(call.method().owner().equals(initializerParent) && call.arguments().isEmpty());
            verifyInitializers(init, self);
        }
    }

    // 具名内部类允许在 Object 构造后按原型顺序保存显式参数, 不接受改写外围引用或重复写入.
    private static void verifyMemberAssignments(DexCode init, MethodTypeDesc proto, int self) {
        var words = init.units();
        require(proto.parameterCount() > 1 && words.length == 6 + 2 * (proto.parameterCount() - 1));
        var written = new HashSet<Integer>();
        written.add(Short.toUnsignedInt(words[1]));
        int slot = self + 2;
        for (int i = 1, pc = 5; i < proto.parameterCount(); i++, pc += 2) {
            String type = proto.parameterType(i).descriptorString();
            int word = Short.toUnsignedInt(words[pc]);
            require((word & 255) == DexCaptureLayout.iput(type) && word >>> 12 == self && (word >>> 8 & 15) == slot);
            int index = Short.toUnsignedInt(words[pc + 1]);
            var field = init.fields().get(index);
            require(written.add(index) && field != null && !field.isStatic() && type.equals(field.descriptor()));
            slot += DexTypedRegisters.width(type);
        }
        require(slot == init.registers());
    }

    // 父构造后的直线初始化只能写入已声明的其他实例字段. 拒绝跳入保存序列或改写捕获槽.
    private static void verifyInitializers(DexCode init, int self) {
        var words = init.units();
        var graph = DexExceptionGraph.read(init);
        require(graph.nodes().getLast().pc() == words.length - 1);
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if (pc < 5 || pc == words.length - 1) {
                continue;
            }
            require(node.next().equals(List.of(pc + node.width())));
            int op = words[pc] & 255;
            if (op >= 0x59 && op <= 0x5f) {
                int index = Short.toUnsignedInt(words[pc + 1]);
                var field = init.fields().get(index);
                require(field != null && !field.isStatic() && words[pc + 1] != words[1]
                        && Short.toUnsignedInt(words[pc]) >>> 12 == self);
            }
        }
    }

    // 只在已验证桥接模板后检查对应成员, 防止同名重载或字段签名造成错误绑定.
    static void verifyMember(DexCode accessor, DexCodeReader.Definition def, DexCodeReader.Metadata declarations) {
        int index = Short.toUnsignedInt(accessor.units()[1]);
        if (accessor.units().length == 3) {
            var field = accessor.fields().get(index);
            var fields = declarations.node().fields().stream().filter(f -> f.name().equals(field.name())).toList();
            require(fields.size() == 1 && fields.getFirst().descriptor().equals(field.descriptor())
                    && Modifier.isPrivate(fields.getFirst().flags()) && field.sourceType().isEmpty()
                    && !def.hasFieldSignature(index, declarations.node().fields().size()));
        } else {
            var method = accessor.methods().get(index);
            require(declarations.node().methods().stream().filter(m -> m.name().equals(method.name())).count() == 1);
            var annotations = def.reader().methodAnnotations(def.entry(), declarations, method);
            require(annotations.exceptions().isEmpty() && annotations.signature().isEmpty());
        }
    }

    // 顶级派生类也可实现本地成员接口. 双向成员登记, 方法义务与别名冲突由接口合并阶段逐一核对.
    static boolean validHost(String parent, DexClassHeader header, List<String> contracts) {
        if (!header.signature().isEmpty()) {
            return false;
        }
        if (DexAndroidParent.supports(parent)) {
            return contracts.stream().allMatch(c -> c.contains("$")
                    && (header.member() == null || c.startsWith("android/")));
        }
        return contracts.isEmpty() && (parent.equals("java/lang/Object")
                || header.member() != null && parent.equals(header.member().enclosing()));
    }

    // 部分 D8 版本额外标记桥接位. 不能借此接纳普通静态方法或其他合成声明.
    static boolean validFlags(int flags) {
        return (flags & ~AccessFlags.ACC_BRIDGE) == (AccessFlags.ACC_STATIC | AccessFlags.ACC_SYNTHETIC);
    }

    // 继承冲突检查和实际发射共用同一别名.
    static String aliasName(String name) {
        require(matches(name));
        return "access$" + name.substring(PREFIX.length());
    }

    // 单独展示访问器时保留调用边界, 拒绝已有的同名方法.
    static String alias(String owner, String name, String descriptor, int flags, List<DexCode.Method> methods) {
        require(matches(name) && validFlags(flags));
        String alias = aliasName(name);
        var target = new DexCode.Method(owner, name, descriptor, flags);
        require(methods.stream().filter(target::equals).count() == 1
                && methods.stream().noneMatch(method -> alias.equals(method.name())
                || name.equals(method.name()) && !method.equals(target)));
        return alias;
    }

    // 调用方核准访问器标志, 外围关系和字段私有性(DexCode.Field 不携带可见性).
    static String expand(DexCode accessor, DexCode.Method target, String receiver, List<String> arguments) {
        require(receiver != null && !receiver.isBlank() && arguments != null
                && arguments.stream().allMatch(arg -> arg != null && !arg.isBlank()));
        String member = verifyBody(accessor, target);
        boolean stat = staticMethod(target.name());
        int count = MethodTypeDesc.ofDescriptor(target.descriptor()).parameterCount();
        require(arguments.size() == count - (stat ? 0 : 1));
        String access = receiver + "." + member;
        if (accessor.units().length == 3) {
            return fieldRead(target.name()) ? access : access + " = " + arguments.getFirst();
        }
        return access + "(" + String.join(", ", arguments) + ")";
    }

    // 调用点展开和整类声明共用指令证明. 不为没有调用点的访问器伪造接收者或实参.
    static String verifyBody(DexCode accessor, DexCode.Method target) {
        require(accessor != null && target != null && DexTypes.validOwner(target.owner())
                && target.name() != null && matches(target.name()) && target.descriptor() != null);
        require(accessor.handlers().isEmpty() && accessor.exceptions().isEmpty() && accessor.signature().isEmpty());
        require(accessor.inputs() >= 0 && accessor.inputs() <= 255 && accessor.registers() >= accessor.inputs()
                && accessor.registers() <= 0xffff);
        short[] words = accessor.units();
        String name = target.name().substring(PREFIX.length());
        boolean stat = name.startsWith("sm");
        if (stat || name.startsWith("m")) {
            return invoke(accessor, target, words, stat);
        }
        require(name.startsWith("fget") || name.startsWith("fput"));
        return field(accessor, target, words, name.startsWith("fput"));
    }

    // 35c 和 3rc 都逐字透传全部输入. 只有实例桥的首槽是接收者.
    private static String invoke(DexCode code, DexCode.Method target, short[] words, boolean stat) {
        require(words.length == 4 || words.length == 5);
        int op = words[0] & 255;
        require(stat ? op == 0x71 || op == 0x77 : op == 0x70 || op == 0x76);
        var call = DexTypedCall.read(code, words, 0);
        var method = call.method();
        int flags = method.accessFlags();
        require(target.owner().equals(method.owner()) && DexTypes.validName(method.name())
                && target.name().equals(PREFIX + (stat ? "sm" : "m") + method.name()));
        int allowed = Modifier.PRIVATE | Modifier.STATIC | Modifier.FINAL | Modifier.SYNCHRONIZED | Modifier.NATIVE
                | Modifier.STRICT | AccessFlags.ACC_VARARGS | DexMemberFlags.ACC_DECLARED_SYNCHRONIZED;
        require((flags & ~allowed) == 0 && Modifier.isPrivate(flags) && Modifier.isStatic(flags) == stat);
        var proto = MethodTypeDesc.ofDescriptor(target.descriptor());
        int slot = code.registers() - code.inputs();
        if (!stat) {
            require(proto.parameterCount() > 0 && proto.parameterType(0).descriptorString().equals(call.receiverType()));
            require(call.receiver() == slot);
            slot++;
            proto = proto.dropParameterTypes(0, 1);
        }
        require(proto.descriptorString().equals(method.descriptor()));
        for (var arg : call.arguments()) {
            require(arg.slot() == slot);
            slot += DexTypedRegisters.width(arg.type());
        }
        require(slot == code.registers());
        if (call.result().equals("V")) {
            require(words.length == 4 && words[3] == 0xe);
        } else {
            require(words.length == 5 && (words[3] & 255) == 0xa + kind(call.result()));
            checkReturn(code, call.result(), Short.toUnsignedInt(words[3]) >>> 8, words[4]);
        }
        return method.name();
    }

    // 只认本类声明表里的实例字段, 不从未解析的 FieldRef 猜测继承关系.
    private static String field(DexCode code, DexCode.Method target, short[] words, boolean put) {
        require(words.length == 3);
        int index = Short.toUnsignedInt(words[1]);
        var field = code.fields().get(index);
        require(field != null && !field.isStatic() && DexTypes.validName(field.name()));
        String type = field.descriptor();
        var ref = code.fieldRefs().get(index);
        require(ref == null || ref.equals(new DexCode.FieldRef(target.owner(), field.name(), type)));
        require(target.name().equals(PREFIX + (put ? "fput" : "fget") + field.name()));
        require(target.descriptor().equals("(L" + target.owner() + ";" + (put ? type + ")V" : ")" + type)));
        int width = DexTypedRegisters.width(type);
        int base = code.registers() - code.inputs();
        int word = Short.toUnsignedInt(words[0]);
        int slot = word >>> 8 & 15;
        require(code.inputs() == (put ? 1 + width : 1) && word >>> 12 == base);
        int offset = switch (type) {
            case "Z" -> 3;
            case "B" -> 4;
            case "C" -> 5;
            case "S" -> 6;
            default -> kind(type);
        };
        require((word & 255) == (put ? 0x59 : 0x52) + offset);
        if (put) {
            require(!field.isFinal() && slot == base + 1 && words[2] == 0xe);
        } else {
            checkReturn(code, type, slot, words[2]);
        }
        return field.name();
    }

    // 返回指令必须读取刚定义的完整值, 包括宽值的高半槽.
    private static void checkReturn(DexCode code, String type, int slot, short word) {
        require(slot + DexTypedRegisters.width(type) <= code.registers());
        require(Short.toUnsignedInt(word) == (slot << 8 | 0xf + kind(type)));
    }

    // move-result, return 和普通字段操作共用窄值, 宽值, 引用三种分类.
    private static int kind(String type) {
        return switch (type.charAt(0)) {
            case 'J', 'D' -> 1;
            case 'L', '[' -> 2;
            default -> 0;
        };
    }
}
