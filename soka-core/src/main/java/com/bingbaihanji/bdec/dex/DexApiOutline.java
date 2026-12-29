package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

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
        require(call.receiver() < 0 && matches(call.method().owner()) && !call.arguments().isEmpty());
        var target = forwarded(workspace, call.method());
        DexSdkCall.verify(workspace, caller, target, false);
        var first = call.arguments().getFirst();
        require(slots.generic(first.slot()).isEmpty());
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
        return forwardedBody(bridge.descriptor(), body);
    }

    // 按完整原型和输入字顺序证明转发, 不按方法名或参数列表合并返回类型不同的桥.
    static DexCode.Method forwardedBody(String descriptor, DexCode body) {
        short[] words = body.units();
        require(body.accessFlags() == BRIDGE && body.handlers().isEmpty() && body.exceptions().isEmpty()
                && body.signature().isEmpty() && body.inputs() == body.registers()
                && (words.length == 4 || words.length == 5) && ((words[0] & 255) == 0x6e || (words[0] & 255) == 0x74));
        var invoke = DexTypedCall.read(body, words, 0);
        DexConstructorPairs.checkPadding(words, 0);
        var target = invoke.method();
        require(invoke.receiver() == 0 && DexTypes.validName(target.name())
                && descriptor.equals("(" + invoke.receiverType() + target.descriptor().substring(1)));
        int slot = 1;
        for (var arg : invoke.arguments()) {
            require(arg.slot() == slot);
            slot += DexTypedRegisters.width(arg.type());
        }
        require(slot == body.inputs());
        if (invoke.result().equals("V")) {
            require(words.length == 4 && words[3] == 0x0e);
        } else {
            // 只折叠单槽基本类型, move-result 与 return 必须紧邻并使用同一有效槽.
            int result = Short.toUnsignedInt(words[3]) >>> 8;
            require(DexTypedRegisters.kind(invoke.result()) == 0 && words.length == 5
                    && (words[3] & 255) == 0x0a && result < body.registers()
                    && Short.toUnsignedInt(words[4]) == (result << 8 | 0x0f));
        }
        return target;
    }
}
