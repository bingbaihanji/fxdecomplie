package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.regex.Pattern;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 只消除可证明无初始化副作用, 原样转发到平台实例方法的 D8 桥. */
final class DexApiOutline {
    private static final Pattern SUFFIX = Pattern.compile("[$][$]ExternalSyntheticApiModelOutline[0-9]+$");
    private static final int BRIDGE = AccessFlags.ACC_PUBLIC | AccessFlags.ACC_STATIC
            | AccessFlags.ACC_SYNTHETIC | AccessFlags.ACC_BRIDGE;

    private DexApiOutline() {
        throw new AssertionError();
    }

    // 名称只是筛选条件, 不能据此推测实际调用目标.
    static boolean matches(String owner) {
        return SUFFIX.matcher(owner).find();
    }

    // 调用方仍按原始静态原型取值, 不越过分支或重新求值接收者.
    static String call(DexWorkspace workspace, String caller, DexTypedCall call, DexTypedRegisters slots) {
        require(call.receiver() < 0 && call.result().equals("V") && !call.arguments().isEmpty());
        var target = forwarded(workspace, call.method());
        verifyPlatform(workspace, caller, target);
        var first = call.arguments().getFirst();
        String receiver = workspace.argument(slots, first.slot(), first.type(), caller);
        var args = new ArrayList<String>();
        for (int i = 1; i < call.arguments().size(); i++) {
            var arg = call.arguments().get(i);
            args.add(workspace.argument(slots, arg.slot(), arg.type(), caller));
        }
        return receiver + "." + target.name() + "(" + String.join(", ", args) + ")";
    }

    // 允许同名不同原型的其他转发器, 不能有字段, 类初始化器或同步包装.
    private static DexCode.Method forwarded(DexWorkspace workspace, DexCode.Method bridge) {
        String owner = bridge.owner();
        require(bridge.name().equals("m") && !workspace.libraries().contains(owner));
        var definition = workspace.definition(owner).orElseThrow(IllegalArgumentException::new);
        require(definition.plainD8Header());
        var node = workspace.node(owner).orElseThrow(IllegalArgumentException::new);
        require(node.fields().isEmpty());
        var signatures = new HashSet<String>();
        for (var member : node.methods()) {
            require(member.accessFlags() == BRIDGE && member.name().equals("m") && signatures.add(member.descriptor()));
        }
        require(signatures.contains(bridge.descriptor()));
        var body = definition.read(owner, bridge.name() + bridge.descriptor()).orElseThrow(IllegalArgumentException::new);
        short[] words = body.units();
        require(body.accessFlags() == BRIDGE && body.handlers().isEmpty() && body.exceptions().isEmpty()
                && body.signature().isEmpty() && body.inputs() == body.registers() && words.length == 4
                && ((words[0] & 255) == 0x6e || (words[0] & 255) == 0x74) && words[3] == 0x0e);
        var invoke = DexTypedCall.read(body, words, 0);
        var target = invoke.method();
        require(invoke.receiver() == 0 && bridge.descriptor().equals("(" + invoke.receiverType()
                + target.descriptor().substring(1)));
        int slot = 1;
        for (var arg : invoke.arguments()) {
            require(arg.slot() == slot && arg.type().length() == 1);
            slot += DexTypedRegisters.width(arg.type());
        }
        require(slot == body.inputs());
        return target;
    }

    // 必须在接收者的真实库声明上解析, 不借用同名本地类或未绑定的泛型签名.
    private static void verifyPlatform(DexWorkspace workspace, String caller, DexCode.Method target) {
        String owner = target.owner();
        String key = target.name() + target.descriptor();
        var library = workspace.libraries();
        require(owner.startsWith("android/") && !owner.contains("$") && DexTypes.validName(target.name())
                && library.plainType(owner)
                && !library.genericMethod(owner, key) && library.exceptions(owner, key).isEmpty());
        var type = library.node(owner).orElseThrow(IllegalArgumentException::new);
        require(Modifier.isPublic(type.flags()) && !Modifier.isInterface(type.flags()));
        // 不用同名本地类或隐式 Object 补齐库层级, 每条实际访问的父边都要求唯一来源.
        var hierarchy = new DexHierarchy(name -> {
            require(workspace.definition(name).isEmpty());
            var declaration = library.node(name);
            require(declaration.isPresent() && name.equals("java/lang/Object") == (declaration.get().parent() == null));
            return declaration;
        });
        var resolved = hierarchy.method(owner, target.name(), target.descriptor(), caller, false)
                .orElseThrow(IllegalArgumentException::new);
        require(resolved.owner().equals(owner) && Modifier.isPublic(resolved.accessFlags())
                && (resolved.accessFlags() & (AccessFlags.ACC_BRIDGE | AccessFlags.ACC_SYNTHETIC)) == 0);
    }
}
