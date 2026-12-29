package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 每个匿名方法独享捕获作用域. 绑定不可变, 外围实例的验证结果只在当前方法内复用. */
final class DexCaptureScope {
    static final int MAX_DEPTH = 8;
    private final DexWorkspace workspace;
    private final Map<DexCode.FieldRef, String> captures = new HashMap<>();
    // 每个匿名方法独立持有其创建点的只读绑定, 不污染其他方法的解析缓存.
    private final Map<DexCode.FieldRef, Binding> bound;

    /** 捕获值和该定义的源码泛型不可拆开传递, 跨层重新绑定时仍按原字段描述符校验. */
    record Binding(String name, String generic) {}
    // 每进入一个已验证创建点递增一次, 不用捕获字段数量推测嵌套深度.
    private final int callbackDepth;

    // 同一命名空间用于创建点快照与跨层透传, 不允许用普通形参伪装已绑定的捕获值.
    static boolean reserved(String name) {
        return name.matches("capture[0-9]+_[0-9]+");
    }

    // 顶层作用域不继承任何匿名方法的名称.
    DexCaptureScope(DexWorkspace workspace) {
        this.workspace = workspace;
        bound = Map.of();
        callbackDepth = 0;
    }

    // 嵌套回调可以沿用已核准的上层绑定, 但不能重绑已有字段.
    DexCaptureScope(DexWorkspace workspace, DexCaptureScope parent, Map<DexCode.FieldRef, Binding> bindings) {
        this.workspace = workspace;
        require(parent.callbackDepth < MAX_DEPTH && parent.bound.size() + bindings.size() <= 64);
        callbackDepth = parent.callbackDepth + 1;
        var scope = new HashMap<>(parent.bound);
        bindings.forEach((field, value) -> require(scope.putIfAbsent(field, value) == null));
        bound = Map.copyOf(scope);
    }

    // 只有创建点验证过的回调可以沿用上层不可变绑定.
    boolean inCallback() {
        return callbackDepth != 0;
    }

    // 跨层透传仅允许已经绑定且不可变的同型局部变量.
    boolean capturedLocal(String value, String type) {
        return reserved(value) && bound.entrySet().stream()
                .anyMatch(e -> e.getKey().descriptor().equals(type) && e.getValue().name().equals(value));
    }

    // 仅已核准的捕获字段可以绕过普通成员查找.
    String captured(DexCode.FieldRef ref) {
        var binding = bound.get(ref);
        return binding == null ? null : binding.name();
    }

    // 只有实际创建点提供的类型才能进入回调寄存器.
    String generic(DexCode.FieldRef ref) {
        var binding = bound.get(ref);
        return binding == null ? "" : binding.generic();
    }

    // 构造器声明与回调中的外围读取必须使用同一个字段.
    DexCode.FieldRef captureField(String owner, DexCode code, String descriptor) {
        var words = code.units();
        int self = code.registers() - code.inputs();
        require(words.length >= 6 && self >= 0 && self < 15 && (words[0] & 255) == 0x5b
                && (Short.toUnsignedInt(words[0]) >>> 12) == self && (words[0] >>> 8 & 15) == self + 1);
        var ref = code.fieldRefs().get(Short.toUnsignedInt(words[1]));
        require(ref != null && owner.equals(ref.owner()) && ref.name().matches("this\\$[0-9]+")
                && descriptor.equals(ref.descriptor()));
        var fields = workspace.node(owner).orElseThrow(IllegalArgumentException::new).fields().stream()
                .filter(f -> f.name().equals(ref.name()) || (f.flags() & AccessFlags.ACC_SYNTHETIC) != 0).toList();
        require(fields.size() == 1 && fields.getFirst().name().equals(ref.name())
                && fields.getFirst().descriptor().equals(descriptor)
                && fields.getFirst().flags() == (Modifier.FINAL | AccessFlags.ACC_SYNTHETIC));
        return ref;
    }

    // 只消除唯一构造器中保存的外围实例. 方法内匿名类还要核对声明方法不是静态方法.
    String outerReceiver(DexCode.FieldRef ref) {
        return captures.computeIfAbsent(ref, this::verifyCapture);
    }

    // 注解, 保存指令和实际创建点须同时成立.
    private String verifyCapture(DexCode.FieldRef ref) {
        String owner = ref.owner();
        var def = workspace.definition(owner).orElseThrow(IllegalArgumentException::new);
        String outer = def.enclosingOwner(owner).orElseThrow(IllegalArgumentException::new);
        require(owner.startsWith(outer + "$") && ref.descriptor().equals("L" + outer + ";"));
        require(workspace.definition(outer).isPresent());
        var parent = workspace.node(outer).orElseThrow(IllegalArgumentException::new);
        require(DexMemberClass.validClassFlags(parent.flags()) && !workspace.libraryContains(outer));
        var type = workspace.node(owner).orElseThrow(IllegalArgumentException::new);
        var constructors = type.methods().stream()
                .filter(m -> m.name().equals("<init>")).toList();
        var original = constructors.stream().filter(m -> !DexConstructorBridge.hasMarker(m.descriptor())).toList();
        require(original.size() == 1 && original.getFirst().descriptor().startsWith("(" + ref.descriptor()));
        var constructor = original.getFirst();
        if (constructors.size() > 1) {
            require(constructors.size() == 2 && def.memberClass(owner).filter(m -> !Modifier.isStatic(m.accessFlags())
                    && m.enclosing().equals(outer)).isPresent());
            var bridge = constructors.stream().filter(m -> m != constructor).findFirst().orElseThrow();
            var target = new DexCode.Method(owner, "<init>", bridge.descriptor(), -1);
            require(workspace.bridgeDelegate(def, target).equals(constructor));
        }
        var init = def.read(owner, "<init>" + constructor.descriptor()).orElseThrow(IllegalArgumentException::new);
        require(ref.equals(captureField(owner, init, ref.descriptor())));
        boolean namedMember = def.memberClass(owner).filter(m -> !Modifier.isStatic(m.accessFlags())
                && m.enclosing().equals(outer)).isPresent();
        if (namedMember && "java/lang/Thread".equals(type.parent())) {
            require(constructor.descriptor().equals("(" + ref.descriptor() + ")V"));
            workspace.allocationType(owner, outer);
            DexConstructorBridge.verifyThreadParent(workspace, owner, init);
            DexNestAccessor.verifyCapture(init, constructor.descriptor(), true, type.parent());
        } else {
            DexNestAccessor.verifyCapture(init, constructor.descriptor(), namedMember);
        }
        def.enclosingMethod(owner).ifPresent(method -> {
            DexNestAccessor.verifyEnclosingMethod(parent, method);
            var creation = workspace.definition(outer).orElseThrow(IllegalArgumentException::new)
                    .read(outer, method.name() + method.descriptor()).orElseThrow(IllegalArgumentException::new);
            DexCaptureSite.verify(creation, constructor);
        });
        // 匿名外围对象没有合法源码名, 只能作为下一条合成字段读取的接收者.
        if (workspace.definition(outer).flatMap(d -> d.enclosingMethod(outer)).isPresent()) {
            return "";
        }
        return workspace.type(ref.descriptor(), outer) + ".this";
    }
}
