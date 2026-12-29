package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** 只有构造器逐一保存原始入参且桥接体纯转发时, 才允许隐藏匿名类的合成成员. */
final class DexCaptureLayout {
    // 外部 Object 构造器没有本类声明标志.
    private static final DexCode.Method OBJECT_INIT = new DexCode.Method("java/lang/Object", "<init>", "()V", -1);
    // 擦除后的 next 必须是公开的合成桥接方法.
    private static final int BRIDGE_FLAGS = AccessFlags.ACC_PUBLIC | AccessFlags.ACC_SYNTHETIC | AccessFlags.ACC_BRIDGE;

    // 不保留跨方法状态.
    private DexCaptureLayout() {
        throw new AssertionError();
    }

    /** 按构造原型的参数顺序返回捕获字段名, 不依赖字段表或 iput 的排列顺序. */
    static List<String> fields(DexCode constructor, DexHierarchy.Node node, String descriptor) {
        require(node != null && "java/lang/Object".equals(node.parent()) && descriptor != null);
        int self = receiver(constructor, DexMemberFlags.ACC_CONSTRUCTOR);
        // javac 的匿名构造器签名可能只保留源码层的空参数列表.
        require("".equals(constructor.signature()) || "()V".equals(constructor.signature()));
        var proto = MethodTypeDesc.ofDescriptor(descriptor);
        int count = proto.parameterCount();
        require(descriptor.endsWith(")V") && count > 0 && count == node.fields().size() && self < 15);
        short[] words = constructor.units();
        int call = count * 2;
        require(words.length == call + 4 && words[call + 3] == 0x0e);
        require((words[call] == 0x1070 || words[call] == 0x0176) && words[call + 2] == self);
        require(OBJECT_INIT.equals(constructor.methods().get(Short.toUnsignedInt(words[call + 1]))));

        // 每个声明只能被消费一次, 即使不同的 field_id 引用同一字段也不例外.
        String owner = node.fields().getFirst().owner();
        require(DexTypes.validOwner(owner));
        var declared = new HashMap<String, DexHierarchy.Member>();
        for (var field : node.fields()) {
            require(owner.equals(field.owner())
                    && field.flags() == (AccessFlags.ACC_FINAL | AccessFlags.ACC_SYNTHETIC));
            require(field.name() != null && declared.put(field.name(), field) == null);
        }
        // 22c 只有四位源寄存器. 记录首槽后再沿原型遍历, 避免同类型参数或宽值高字发生别名.
        var stores = new DexCode.FieldRef[16];
        for (int pc = 0; pc < call; pc += 2) {
            int word = Short.toUnsignedInt(words[pc]);
            int slot = word >>> 8 & 15;
            require(word >>> 12 == self && slot > self && stores[slot] == null);
            var ref = constructor.fieldRefs().get(Short.toUnsignedInt(words[pc + 1]));
            require(ref != null && owner.equals(ref.owner()) && DexTypes.validType(ref.descriptor()));
            var field = declared.remove(ref.name());
            require(field != null && ref.descriptor().equals(field.descriptor()));
            require((word & 255) == iput(ref.descriptor()));
            stores[slot] = ref;
        }
        var names = new ArrayList<String>(count);
        int slot = self + 1;
        for (var parameter : proto.parameterList()) {
            require(slot < stores.length && stores[slot] != null);
            var ref = stores[slot];
            require(parameter.descriptorString().equals(ref.descriptor()));
            String name = ref.name();
            if (name.matches("this\\$[0-9]+")) {
                int split = owner.lastIndexOf('$');
                require(names.isEmpty() && split > 0
                        && ref.descriptor().equals("L" + owner.substring(0, split) + ";"));
            } else {
                require(name.startsWith("val$") && DexTypes.validName(name.substring(4)));
            }
            names.add(name);
            slot += DexTypedRegisters.width(ref.descriptor());
        }
        require(slot == constructor.registers());
        return List.copyOf(names);
    }

    /** 只接受 this.next() 的虚调用及紧随其后的原样对象返回. */
    static void verifyBridge(DexCode bridge, String owner, String targetDescriptor) {
        int self = receiver(bridge, BRIDGE_FLAGS);
        require(bridge.inputs() == 1 && "".equals(bridge.signature()) && DexTypes.validOwner(owner));
        require(targetDescriptor != null && !targetDescriptor.equals("()Ljava/lang/Object;"));
        require((targetDescriptor.startsWith("()L") || targetDescriptor.startsWith("()["))
                && DexTypes.validType(targetDescriptor.substring(2)));
        short[] words = bridge.units();
        require(words.length == 5 && (words[0] == 0x106e && self < 16 || words[0] == 0x0174));
        require(Short.toUnsignedInt(words[2]) == self);
        var target = bridge.methods().get(Short.toUnsignedInt(words[1]));
        require(new DexCode.Method(owner, "next", targetDescriptor, AccessFlags.ACC_PUBLIC).equals(target));
        int result = Short.toUnsignedInt(words[3]) >>> 8;
        require((words[3] & 255) == 0x0c && result < bridge.registers()
                && Short.toUnsignedInt(words[4]) == (result << 8 | 0x11));
    }

    // 两种方法都只调用一次无参实例方法, 不能隐藏异常处理或额外声明.
    private static int receiver(DexCode code, int flags) {
        require(code != null && code.accessFlags() == flags && code.inputs() > 0 && code.inputs() <= code.registers()
                && code.outputs() >= 1 && code.handlers().isEmpty() && code.exceptions().isEmpty());
        return code.registers() - code.inputs();
    }

    // 匿名迭代器允许保存外围引用后再初始化私有状态, 普通局部捕获仍走严格的完整布局验证.
    static List<String> iteratorFields(DexCode init, DexHierarchy.Node node, String owner, String caller) {
        int self = receiver(init, DexMemberFlags.ACC_CONSTRUCTOR);
        var words = init.units();
        require(init.inputs() == 2 && self < 15 && words.length > 6 && words[0] == (short) (self << 12
                | (self + 1) << 8 | 0x5b));
        require((words[2] == 0x1070 || words[2] == 0x0176) && words[4] == self
                && OBJECT_INIT.equals(init.methods().get(Short.toUnsignedInt(words[3]))));
        var field = new DexCode.FieldRef(owner, "this$0", "L" + caller + ";");
        require(field.equals(init.fieldRefs().get(Short.toUnsignedInt(words[1]))));
        require(node.fields().stream().anyMatch(f -> f.name().equals(field.name())
                && f.flags() == (AccessFlags.ACC_FINAL | AccessFlags.ACC_SYNTHETIC)));
        return List.of(field.name());
    }

    // 读取和写入按相同的类型顺序排列, 不能把任意 iget 当成已验证捕获.
    static int iget(String descriptor) {
        return 0x52 + (iput(descriptor) - 0x59);
    }

    // 窄整数各有独立写指令, 不能仅凭寄存器宽度判断.
    static int iput(String descriptor) {
        return switch (descriptor.charAt(0)) {
            case 'I', 'F' -> 0x59;
            case 'J', 'D' -> 0x5a;
            case 'L', '[' -> 0x5b;
            case 'Z' -> 0x5c;
            case 'B' -> 0x5d;
            case 'C' -> 0x5e;
            case 'S' -> 0x5f;
            default -> throw new IllegalArgumentException();
        };
    }
}
