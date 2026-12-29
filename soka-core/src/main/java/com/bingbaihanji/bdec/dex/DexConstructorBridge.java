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

    // 实际桥必须只转发外围实例. 私有构造器可以有自己的初始化动作, 必须整体通过构造发射校验.
    static void verifyThread(DexWorkspace workspace, DexCode.Method target, String caller) {
        String owner = target.owner();
        var def = workspace.definition(owner).orElseThrow(IllegalArgumentException::new);
        var delegate = workspace.bridgeDelegate(def, target);
        String outer = "L" + caller + ";";
        require(delegate.descriptor().equals("(" + outer + ")V"));
        var constructors = workspace.node(owner).orElseThrow(IllegalArgumentException::new).methods().stream()
                .filter(method -> method.name().equals("<init>")).toList();
        int synthetic = DexMemberFlags.ACC_CONSTRUCTOR | AccessFlags.ACC_SYNTHETIC;
        require(constructors.size() == 2 && constructors.contains(delegate)
                && constructors.contains(new DexCode.Method(owner, "<init>", target.descriptor(), synthetic)));
        String key = "<init>" + delegate.descriptor();
        var init = def.read(owner, key).orElseThrow(IllegalArgumentException::new);
        require(init.accessFlags() == delegate.accessFlags() && init.inputs() == 2 && init.signature().isEmpty()
                && init.handlers().isEmpty() && init.exceptions().isEmpty());
        workspace.verifyOuterCapture(owner, init, outer);
        verifyThreadParent(workspace, owner, init);
        require(DexFrontend.decodeMethod(init, owner, key, workspace).isPresent());
    }

    // 桥接调用和读取外围实例都要核准同一父调用, 捕获分析不能递归发射构造器.
    static void verifyThreadParent(DexWorkspace workspace, String owner, DexCode init) {
        require(init.units().length >= 6 && init.inputs() == 2);
        // 必须调用 Thread 的无参构造器, 后续字段初始化仍保留在私有构造器内.
        var words = init.units();
        require((words[2] & 255) == 0x70 || (words[2] & 255) == 0x76);
        var parent = DexTypedCall.read(init, words, 2);
        require(parent.method().equals(new DexCode.Method("java/lang/Thread", "<init>", "()V", -1))
                && parent.receiver() == init.registers() - init.inputs());
        DexConstructorPairs.checkPadding(words, 2);
        workspace.verifySuperConstructor(parent.method(), owner, init, 2);
    }

    // 即使没有调用点, 桥也必须精确委托本类真实的私有构造器.
    static void verifyDeclaration(String owner, DexWorkspace workspace, DexClassLayout layout,
                                  DexClassLayout.Method bridge) {
        var member = layout.header().member();
        require(member != null && !Modifier.isInterface(layout.flags())
                && bridge.flags() == (DexMemberFlags.ACC_CONSTRUCTOR | AccessFlags.ACC_SYNTHETIC)
                && bridge.annotations().equals(DexAnnotationReader.Annotations.EMPTY));
        if (layout.header().capturesOuter()) {
            // 父链验证已逐条核对唯一线程桥及其外围捕获.
            require(layout.parent().equals("java/lang/Thread"));
            return;
        }
        var definition = workspace.definition(owner).orElseThrow(IllegalArgumentException::new);
        var target = new DexCode.Method(owner, "<init>", bridge.proto().descriptorString(), -1);
        var delegate = workspace.bridgeDelegate(definition, target);
        require(layout.methods().stream().anyMatch(m -> m.key().equals("<init>" + delegate.descriptor())
                && m.flags() == delegate.accessFlags() && m.annotations().signature().isEmpty()));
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
        DexConstructorPairs.checkPadding(words, 0);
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
