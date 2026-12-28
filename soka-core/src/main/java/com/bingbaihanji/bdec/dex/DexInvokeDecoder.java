package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_ABSTRACT;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PRIVATE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PROTECTED;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PUBLIC;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_STATIC;

import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.List;

/** 按原型解码 35c 和 3rc 调用, 只读取调用前的寄存器版本. */
final class DexInvokeDecoder {
    // DEX 构造方法标志, 不属于 JVM 的方法访问标志.
    private static final int ACC_CONSTRUCTOR = 0x10000;

    // 禁止实例化.
    private DexInvokeDecoder() {
        throw new AssertionError();
    }

    /** 静态调用没有接收者. void 和丢弃结果的调用仍需执行, 此时 dest 为 -1. */
    record Call(DexCode.Method method, Variable receiver, List<Variable> arguments, JavaType resultType, int dest) {}

    // 旧整数路径和专用发射器不能表达 super, 不向它们开放这两种分派.
    static int width(int op) {
        return switch (op) {
            case 0x6e, 0x70, 0x71, 0x72, 0x74, 0x76, 0x77, 0x78 -> 3;
            default -> 0;
        };
    }

    // 仅类型化路径能区分父类分派和普通虚调用. 宽度不包含 move-result.
    static int typedWidth(int op) {
        return isSuper(op) ? 3 : width(op);
    }

    // 同时识别 35c 和 3rc 的父类分派.
    static boolean isSuper(int op) {
        return op == 0x6f || op == 0x75;
    }

    // 无法证明分派, 参数或结果合法时返回 null, 不提前绑定结果寄存器.
    static Call decode(DexCode code, String owner, short[] words, int pc, Variable[] values) {
        if (code == null || words == null || values == null || values.length != code.registers()
                || pc < 0 || pc > words.length - 3) {
            return null;
        }
        int word = Short.toUnsignedInt(words[pc]);
        int op = word & 255;
        if (width(op) == 0) {
            return null;
        }
        boolean range = op >= 0x74;
        boolean isStatic = op == 0x71 || op == 0x77;
        boolean direct = op == 0x70 || op == 0x76;
        int count = range ? word >>> 8 : word >>> 12;
        int registers = Short.toUnsignedInt(words[pc + 2]);
        if (count > code.outputs() || (range ? registers + count > values.length : count > 5)) {
            return null;
        }
        var method = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
        if (!validTarget(method, owner, isStatic, direct)) {
            return null;
        }
        // 未知调用者时无法排除本类继承引用, 整数路径不能代替工作区核准该声明.
        if ((op == 0x6e || op == 0x74) && method.accessFlags() == -1 && !DexTypes.validOwner(owner)) {
            return null;
        }
        MethodTypeDesc proto;
        try {
            proto = MethodTypeDesc.ofDescriptor(method.descriptor());
        } catch (IllegalArgumentException | IndexOutOfBoundsException invalid) {
            return null;
        }
        int firstArg = isStatic ? 0 : 1;
        // 35c 将 G 拼到 CDEF 之后, 3rc 保留无符号起点. count 计寄存器字而非参数个数.
        int encoded = range ? registers : registers | ((word & 0x0f00) << 8);
        int cursor = 0;
        Variable receiver = null;
        var arguments = new ArrayList<Variable>(proto.parameterCount());
        for (int i = 0; i < proto.parameterCount() + firstArg; i++) {
            if (cursor >= count) {
                return null;
            }
            int reg = registerAt(range, encoded, cursor++);
            var value = read(code, owner, values, reg);
            if (value == null || value.type() == null) {
                return null;
            }
            if (i < firstArg) {
                if (!JavaType.classType(method.owner()).equals(value.type())) {
                    return null;
                }
                receiver = value;
            } else {
                var expected = DexTypes.invokeType(proto.parameterType(i - firstArg).descriptorString());
                if (expected == null || expected.kind() != value.type().kind()
                        || !expected.descriptor().equals(value.type().descriptor())) {
                    return null;
                }
                // 宽参数必须显式占用连续两字. 任一半被覆盖后, 即使版本号相同也不能拼接.
                if (expected.slotCount() == 2) {
                    if (cursor >= count || registerAt(range, encoded, cursor) != reg + 1
                            || reg + 1 >= values.length || value.slot() != reg || values[reg + 1] != value) {
                        return null;
                    }
                    cursor++;
                }
                arguments.add(value);
            }
        }
        if (cursor != count) {
            return null;
        }

        String result = proto.returnType().descriptorString();
        JavaType type = result.equals("V") ? JavaType.VOID : DexTypes.invokeType(result);
        if (type == null) {
            return null;
        }
        // 只配对紧邻且类型匹配的 move-result 系列指令, 绝不跳过其他指令寻找结果.
        int dest = -1;
        int next = pc + 3 < words.length ? Short.toUnsignedInt(words[pc + 3]) : 0;
        int move = next & 255;
        if (move >= 0x0a && move <= 0x0c) {
            dest = next >>> 8;
            int expectedMove = switch (type.kind()) {
                case INT, FLOAT -> 0x0a;
                case LONG, DOUBLE -> 0x0b;
                case CLASS, ARRAY -> 0x0c;
                default -> -1;
            };
            if (move != expectedMove || dest + type.slotCount() > values.length) {
                return null;
            }
        }
        return new Call(method, receiver, List.copyOf(arguments), type, dest);
    }

    // 按字索引读取 3rc 连续寄存器或 35c 的四位寄存器号.
    static int registerAt(boolean range, int encoded, int index) {
        return range ? encoded + index : (encoded >>> (4 * index)) & 15;
    }

    // 外部引用缺少声明标志时只信任普通分派, direct 必须有本类私有实例方法的证据.
    static boolean validTarget(DexCode.Method method, String owner, boolean isStatic, boolean direct) {
        return validTarget(method, owner, isStatic, direct, false);
    }

    // 只有类型化调用路径可以提供已核准的成员类限定名, 整数路径不能直接输出二进制名.
    static boolean validTarget(DexCode.Method method, String owner, boolean isStatic, boolean direct,
                               boolean verifiedQualifier) {
        if (method == null || method.descriptor() == null || !DexTypes.validOwner(method.owner())
                || !DexTypes.validName(method.name()) || isStatic && !verifiedQualifier && method.owner().contains("$")) {
            return false;
        }
        int flags = method.accessFlags();
        boolean local = method.owner().equals(owner);
        if (flags == -1) {
            return !direct && !local;
        }
        if (flags < 0 || (flags & ACC_CONSTRUCTOR) != 0 || isStatic != ((flags & ACC_STATIC) != 0)) {
            return false;
        }
        boolean isPrivate = (flags & ACC_PRIVATE) != 0;
        if (Integer.bitCount(flags & (ACC_PUBLIC | ACC_PRIVATE | ACC_PROTECTED)) > 1
                || ((isPrivate || isStatic) && (flags & ACC_ABSTRACT) != 0)) {
            return false;
        }
        return (!isPrivate || local) && (isStatic || direct == isPrivate);
    }

    // 仅未被覆盖的实例输入首槽隐式表示 this, 其他槽必须已有定义.
    private static Variable read(DexCode code, String owner, Variable[] values, int reg) {
        if (reg >= values.length) {
            return null;
        }
        if (values[reg] != null || (code.accessFlags() & ACC_STATIC) != 0
                || reg != code.registers() - code.inputs() || !DexTypes.validOwner(owner)) {
            return values[reg];
        }
        var self = new Variable(reg, 0, JavaType.classType(owner), true, reg);
        self.setName("this");
        return self;
    }
}
