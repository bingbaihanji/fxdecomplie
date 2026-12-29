package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 验证构造器桥接体只丢弃末尾空标记, 所有实际参数按原顺序透传. */
final class DexConstructorBridge {
    // 不持有工作区或寄存器状态.
    private DexConstructorBridge() {
        throw new AssertionError();
    }

    // 名称仅用于筛选候选, 不能单独证明存在编译器桥接.
    static boolean hasMarker(String descriptor) {
        return descriptor.endsWith("-IA;)V");
    }

    // 对照完整的最后一个参数, 避免其他包中同后缀的类型冒充标记.
    static String marker(DexCode.Method target) {
        String owner = target.owner();
        int split = owner.indexOf('$');
        require(split > 0 && split > owner.lastIndexOf('/'));
        var proto = MethodTypeDesc.ofDescriptor(target.descriptor());
        require(proto.parameterCount() > 0 && DexTypes.validOwner(owner));
        // 不同版本的 D8 分别以成员自身或最外层声明命名. 不能借用兄弟类的空标记.
        String descriptor = proto.parameterType(proto.parameterCount() - 1).descriptorString();
        require(descriptor.equals("L" + owner + "-IA;") || descriptor.equals("L" + owner.substring(0, split) + "-IA;"));
        return descriptor.substring(1, descriptor.length() - 1);
    }

    // 直接调用与区间调用都要逐字校验, 不能只按参数个数推测委托.
    static DexCode.Method delegate(DexCode bridge, DexCode.Method target) {
        require(target.name().equals("<init>") && hasMarker(target.descriptor()) && target.accessFlags() == -1);
        require(bridge.accessFlags() == (DexMemberFlags.ACC_CONSTRUCTOR | AccessFlags.ACC_SYNTHETIC)
                && bridge.handlers().isEmpty() && bridge.exceptions().isEmpty() && bridge.signature().isEmpty());
        short[] words = bridge.units();
        require(words.length == 4 && words[3] == 0x0e && ((words[0] & 255) == 0x70 || (words[0] & 255) == 0x76));
        var proto = MethodTypeDesc.ofDescriptor(target.descriptor());
        int last = proto.parameterCount() - 1;
        require(last >= 0 && proto.parameterType(last).descriptorString().startsWith("L"));
        String descriptor = proto.dropParameterTypes(last, last + 1).descriptorString();
        var call = DexTypedCall.read(bridge, words, 0);
        var method = call.method();
        require(method.owner().equals(target.owner()) && method.name().equals("<init>")
                && method.descriptor().equals(descriptor)
                && method.accessFlags() == (DexMemberFlags.ACC_CONSTRUCTOR | Modifier.PRIVATE));
        int slot = bridge.registers() - bridge.inputs();
        require(slot >= 0 && call.receiver() == slot);
        slot++;
        for (var arg : call.arguments()) {
            require(arg.slot() == slot);
            slot += DexTypedRegisters.width(arg.type());
        }
        require(slot == bridge.registers() - 1);
        return method;
    }
}
