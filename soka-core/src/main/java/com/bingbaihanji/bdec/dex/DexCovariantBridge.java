package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_BRIDGE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_SYNTHETIC;
import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;

/** 只合并 javac 可根据父声明再生的协变桥. 单方法预览没有覆盖关系证据, 仍拒绝桥接方法. */
final class DexCovariantBridge {
    // 不持有类或方法的状态.
    private DexCovariantBridge() {
        throw new AssertionError();
    }

    // 桥接声明单独判重, 后续必须与唯一真实方法及父方法配对.
    static boolean bridge(int flags) {
        return (flags & ACC_BRIDGE) != 0;
    }

    // 返回真实方法键到桥方法键的映射. 只接受无参分派, 不推断参数转换及重载选择.
    static Map<String, String> verify(String owner, DexWorkspace workspace, DexClassLayout layout) {
        var result = new HashMap<String, String>();
        for (var bridge : layout.methods()) {
            String name = bridge.key().substring(0, bridge.key().indexOf('('));
            if (!bridge(bridge.flags()) || DexNestAccessor.matches(name)) {
                continue;
            }
            require(layout.contracts().isEmpty() && layout.header().signature().isEmpty());
            require(bridge.flags() == (Modifier.PUBLIC | ACC_BRIDGE | ACC_SYNTHETIC)
                    && bridge.proto().parameterCount() == 0 && bridge.annotations().signature().isEmpty()
                    && bridge.annotations().exceptions().isEmpty());
            var code = layout.reader().apply(bridge);
            var words = code.units();
            require(code.inputs() == 1 && code.outputs() >= 1 && code.handlers().isEmpty() && words.length == 5);
            // invoke-virtual {this}, move-result-object vA, return-object vA.
            require(words[0] == 0x106e && words[2] == code.registers() - 1 && code.registers() <= 16);
            require((words[3] & 255) == 0x0c && words[4] == (short) (words[3] + 5)
                    && (Short.toUnsignedInt(words[3]) >>> 8) < code.registers());
            var target = code.methods().get(Short.toUnsignedInt(words[1]));
            require(target != null && owner.equals(target.owner()) && bridge.key().startsWith(target.name() + "()")
                    && target.descriptor().startsWith("()L") && target.accessFlags() == Modifier.PUBLIC);
            String parent = bridge.proto().returnType().descriptorString();
            String actual = target.descriptor().substring(2);
            require(parent.startsWith("L") && !actual.equals(parent) && workspace.accepts(actual, parent));
            require(result.put(target.name() + target.descriptor(), bridge.key()) == null);
        }
        return Map.copyOf(result);
    }
}
