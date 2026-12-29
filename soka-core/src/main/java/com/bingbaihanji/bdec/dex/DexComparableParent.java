package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 核对普通父类已兑现的 Comparable<Self> 契约. 不为子类推断泛型或生成新桥. */
final class DexComparableParent {
    // 只认外部平台的公开比较接口及其唯一擦除原型.
    static final String CONTRACT = "java/lang/Comparable";
    private static final String ERASED = "compareTo(Ljava/lang/Object;)I";
    private static final int BRIDGE = Modifier.PUBLIC | AccessFlags.ACC_SYNTHETIC | AccessFlags.ACC_BRIDGE;

    private DexComparableParent() {
        throw new AssertionError();
    }

    // 只在实际继承图包含该接口时核对签名, 不接受中间类另行重载或改写比较方法.
    static void verify(DexWorkspace workspace, Map<String, DexHierarchy.Node> graph) {
        var api = graph.get(CONTRACT);
        var lib = workspace.libraries();
        require(workspace.definition(CONTRACT).isEmpty() && lib.node(CONTRACT).orElseThrow(
                IllegalArgumentException::new).equals(api));
        require(api.interfaces().isEmpty() && api.fields().isEmpty() && api.methods().size() == 1
                && api.flags() == (Modifier.PUBLIC | Modifier.ABSTRACT | Modifier.INTERFACE)
                && "java/lang/Object".equals(api.parent()));
        var erased = api.methods().getFirst();
        require(ERASED.equals(erased.name() + erased.descriptor())
                && erased.accessFlags() == (Modifier.PUBLIC | Modifier.ABSTRACT)
                && lib.classSignature(CONTRACT).equals("<T:Ljava/lang/Object;>Ljava/lang/Object;")
                && lib.methodSignature(CONTRACT, ERASED).equals("(TT;)I") && lib.exceptions(CONTRACT, ERASED).isEmpty());
        int providers = 0;
        for (var entry : graph.entrySet()) {
            if (entry.getKey().equals(CONTRACT)) {
                continue;
            }
            var node = entry.getValue();
            if (node.interfaces().contains(CONTRACT)) {
                verifyProvider(workspace, entry.getKey(), node);
                providers++;
            } else {
                require(node.methods().stream().noneMatch(m -> m.name().equals("compareTo")));
            }
        }
        require(providers == 1);
    }

    // 必须有具体实现和原样转发的合成桥, 不能只靠擦除方法名满足抽象义务.
    private static void verifyProvider(DexWorkspace workspace, String name, DexHierarchy.Node node) {
        var def = workspace.definition(name).orElseThrow(IllegalArgumentException::new);
        require(name.startsWith("androidx/") && node.interfaces().equals(List.of(CONTRACT))
                && "java/lang/Object".equals(node.parent()) && def.reader().classSignature(def.entry())
                .equals("Ljava/lang/Object;Ljava/lang/Comparable<L" + name + ";>;"));
        String typed = "compareTo(L" + name + ";)I";
        var methods = node.methods().stream().filter(m -> m.name().equals("compareTo")).toList();
        require(methods.size() == 2);
        var impl = methods.stream().filter(m -> typed.equals(m.name() + m.descriptor())).findFirst()
                .orElseThrow(IllegalArgumentException::new);
        require(impl.accessFlags() == Modifier.PUBLIC && def.reader().methodAnnotations(def.entry(),
                workspace.metadata(name), impl).equals(DexAnnotationReader.Annotations.EMPTY));
        var code = def.read(name, ERASED).orElseThrow(IllegalArgumentException::new);
        short[] words = code.units();
        require(code.accessFlags() == BRIDGE && code.signature().isEmpty() && code.exceptions().isEmpty()
                && code.handlers().isEmpty() && code.registers() == 2 && code.inputs() == 2 && words.length == 7);
        require(words[0] == 0x11f && name.equals(code.types().get(Short.toUnsignedInt(words[1])))
                && words[2] == 0x206e && words[4] == 0x10 && (words[5] == 0x10a || words[5] == 0xa)
                && words[6] == words[5] + 5 && DexTypedCall.read(code, words, 2).method().equals(impl));
    }
}
