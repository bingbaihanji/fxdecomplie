package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** Android 创建器的类签名, 字段实参和擦除桥共用一份 SDK 契约. */
record DexParcelableCreator(String type, Map<String, String> bridges) {
    private static final String CONTRACT = "android/os/Parcelable$Creator";
    static final String DESCRIPTOR = "L" + CONTRACT + ";";
    private static final String OBJECT = "Ljava/lang/Object;";
    private static final String CREATE = "createFromParcel(Landroid/os/Parcel;)";
    private static final String ARRAY = "newArray(I)[";

    // 仅识别直接实现 Creator<外围类> 的静态成员, 不从简单名称或字段名推测类型.
    static boolean matches(List<String> contracts, DexClassHeader header) {
        var member = header.member();
        return member != null && Modifier.isStatic(member.accessFlags()) && contracts.equals(List.of(CONTRACT))
                && header.signature().equals(OBJECT + signature(member.enclosing()));
    }

    private static String signature(String state) {
        return "L" + CONTRACT + "<L" + state + ";>;";
    }

    // 对照 SDK 原始声明和两个方法的泛型签名, 擦除类型相同并不表示实现了相同契约.
    static String field(DexWorkspace workspace, String state, String raw) {
        require(raw.equals(signature(state)) && !workspace.libraryContains(state));
        var sdk = workspace.libraries();
        require(workspace.definition(CONTRACT).isEmpty() && workspace.definition("android/os/Parcelable").isEmpty()
                && workspace.definition("android/os/Parcel").isEmpty() && sdk.plainType("android/os/Parcel")
                && sdk.publicMemberInterface(CONTRACT) && sdk.classSignature(CONTRACT).equals("<T:" + OBJECT + ">" + OBJECT));
        var node = sdk.node(CONTRACT).orElseThrow(IllegalArgumentException::new);
        require("java/lang/Object".equals(node.parent())
                && node.flags() == (Modifier.INTERFACE | Modifier.PUBLIC | Modifier.ABSTRACT)
                && node.interfaces().isEmpty() && node.methods().size() == 2 && node.fields().isEmpty());
        for (var prefix : List.of(CREATE, ARRAY)) {
            String key = prefix + OBJECT;
            require(node.methods().stream().anyMatch(m -> (m.name() + m.descriptor()).equals(key)
                    && m.accessFlags() == (Modifier.PUBLIC | Modifier.ABSTRACT)));
            require(sdk.methodSignature(CONTRACT, key).equals(prefix.substring(prefix.indexOf('(')) + "TT;")
                    && sdk.exceptions(CONTRACT, key).isEmpty());
        }
        workspace.verifyPackageRoot(CONTRACT, state);
        require(workspace.accepts("L" + state + ";", "Landroid/os/Parcelable;"));
        return sdk.sourceName(CONTRACT).orElseThrow(IllegalArgumentException::new) + "<"
                + workspace.type("L" + state + ";", state) + ">";
    }

    // 泛型字段不能用原始接口强转绕开实参检查. 仅允许直接声明的成员实现, 其桥由整类递归组装核准.
    static void verifyAssignment(DexWorkspace workspace, String state, String actual) {
        require(actual.startsWith("L") && workspace.accepts(actual, DESCRIPTOR));
        String creator = actual.substring(1, actual.length() - 1);
        require(!workspace.libraryContains(creator) && workspace.analysis(state).layout.header().members().contains(creator));
        var implementation = workspace.analysis(creator).layout;
        require(matches(implementation.contracts(), implementation.header())
                && state.equals(implementation.header().member().enclosing()));
    }

    // 只有两个真实方法和两个逐条验证的桥才允许交由 javac 再生. 不按名称跳过其他合成方法.
    static DexParcelableCreator verify(DexWorkspace workspace, String owner, DexClassLayout layout) {
        var header = layout.header();
        require(matches(layout.contracts(), header) && header.member().matches(owner, layout.flags())
                && layout.parent().equals("java/lang/Object")
                && !Modifier.isInterface(layout.flags()) && !Modifier.isAbstract(layout.flags())
                && layout.methods().size() == 5 && layout.fields().isEmpty() && header.members().isEmpty());
        String state = header.member().enclosing();
        String source = field(workspace, state, header.signature().substring(OBJECT.length()));
        var bridges = new HashMap<String, String>();
        for (var prefix : List.of(CREATE, ARRAY)) {
            String real = prefix + "L" + state + ";";
            String erased = prefix + OBJECT;
            var target = method(layout, real);
            require(target.flags() == Modifier.PUBLIC && target.annotations().equals(DexAnnotationReader.Annotations.EMPTY));
            var bridge = method(layout, erased);
            require(bridge.flags() == (Modifier.PUBLIC | AccessFlags.ACC_BRIDGE | AccessFlags.ACC_SYNTHETIC)
                    && bridge.annotations().signature().isEmpty() && bridge.annotations().exceptions().isEmpty());
            verifyBody(layout.reader().apply(bridge), owner, real);
            bridges.put(real, erased);
        }
        return new DexParcelableCreator(source, Map.copyOf(bridges));
    }

    private static DexClassLayout.Method method(DexClassLayout layout, String key) {
        return layout.methods().stream().filter(m -> m.key().equals(key)).findFirst()
                .orElseThrow(IllegalArgumentException::new);
    }

    // 只允许 invoke-virtual {this, p1}, move-result-object, return-object. 返回槽可复用参数槽.
    private static void verifyBody(DexCode code, String owner, String key) {
        var words = code.units();
        require(code.inputs() == 2 && code.handlers().isEmpty() && words.length == 5 && words[0] == 0x206e);
        DexConstructorPairs.checkPadding(words, 0);
        var call = DexTypedCall.read(code, words, 0);
        var method = call.method();
        require(owner.equals(method.owner()) && method.accessFlags() == Modifier.PUBLIC
                && key.equals(method.name() + method.descriptor()) && call.receiver() == code.registers() - 2
                && call.arguments().getFirst().slot() == code.registers() - 1);
        require((words[3] & 255) == 0x0c && words[4] == (short) (words[3] + 5)
                && Short.toUnsignedInt(words[3]) >>> 8 < code.registers());
    }
}
