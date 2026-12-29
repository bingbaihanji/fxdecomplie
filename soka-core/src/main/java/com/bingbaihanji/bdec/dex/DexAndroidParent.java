package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 只从实际 SDK 和本地依赖声明核准普通 Android 父边, 不要求依赖自身也能整类反编译. */
final class DexAndroidParent {
    // 擦除方法不足以证明桥接, 合成或可变参数方法的绑定.
    private static final int SPECIAL = AccessFlags.ACC_SYNTHETIC | AccessFlags.ACC_BRIDGE | AccessFlags.ACC_VARARGS;

    // 不持有工作区或解析状态.
    private DexAndroidParent() {
        throw new AssertionError();
    }

    // 仅选择验证策略, 包名不提供类型证据.
    static boolean supports(String parent) {
        return parent.startsWith("android/") || parent.startsWith("androidx/");
    }

    // 普通具体子类不得隐藏字段或遗漏抽象义务. 直接新增的接口另由契约校验器核验.
    static void verify(String owner, DexWorkspace workspace, DexClassLayout layout) {
        require(layout.header().signature().isEmpty() && !layout.header().capturesOuter()
                && !Modifier.isAbstract(layout.flags()) && !workspace.libraryContains(owner));
        require(!workspace.libraries().genericMethod(layout.parent(), "<init>()V"));
        var graph = new DexHierarchy(workspace::node).ancestry(layout.parent());
        require(!graph.containsKey(owner) && graph.containsKey("java/lang/Object")
                && !Modifier.isAbstract(graph.get(layout.parent()).flags()));
        var declared = new HashMap<String, DexClassLayout.Method>();
        var arities = new HashSet<String>();
        for (var method : layout.methods()) {
            String key = method.key();
            if (key.startsWith("<")) {
                require(key.equals("<init>()V") && method.annotations().equals(DexAnnotationReader.Annotations.EMPTY));
                continue;
            }
            String name = key.substring(0, key.indexOf('('));
            if (DexNestAccessor.matches(name)) {
                name = workspace.accessorName(owner, name, method.proto().descriptorString(), method.flags());
            } else {
                require((method.flags() & SPECIAL) == 0);
            }
            require(method.annotations().equals(DexAnnotationReader.Annotations.EMPTY));
            String signature = DexClassLayout.Method.inheritedKey(name + method.proto().descriptorString());
            require(declared.put(signature, method) == null);
            arities.add(name + "/" + method.proto().parameterCount());
            arities.add(name);
        }
        var fields = new HashSet<String>();
        layout.fields().forEach(field -> fields.add(field.name()));
        var obligations = new HashSet<String>();
        for (var entry : graph.entrySet()) {
            String name = entry.getKey();
            var node = entry.getValue();
            verifyNode(workspace, name, node);
            require(node.fields().stream().noneMatch(field -> fields.contains(field.name())));
            if (!Modifier.isInterface(node.flags())) {
                require(!name.contains("$"));
            }
            verifyMethods(workspace, node, declared, arities, obligations);
        }
        verifyImplementations(graph, layout.parent(), obligations);
    }

    // 既不能以 APK 覆盖启动类路径, 也不能让回退的内置父边充当库声明.
    private static void verifyNode(DexWorkspace workspace, String name, DexHierarchy.Node node) {
        int flags = node.flags();
        require((flags & ~(Modifier.ABSTRACT | Modifier.INTERFACE | AccessFlags.ACC_SUPER)) == Modifier.PUBLIC
                && (!Modifier.isInterface(flags) || Modifier.isAbstract(flags))
                && name.equals("java/lang/Object") == (node.parent() == null));
        var local = workspace.definition(name);
        if (name.startsWith("androidx/")) {
            var def = local.orElseThrow(IllegalArgumentException::new);
            require(!workspace.libraryContains(name) && def.reader().classSignature(def.entry()).isEmpty());
        } else {
            require((name.startsWith("android/") || name.equals("java/lang/Object")) && local.isEmpty()
                    && workspace.libraries().plainType(name));
        }
    }

    // 父链可能存在同名不同元数方法. 只允许精确覆盖, 不允许同元数重载或返回类型漂移.
    private static void verifyMethods(DexWorkspace workspace, DexHierarchy.Node node,
                                      Map<String, DexClassLayout.Method> declared, Set<String> arities,
                                      Set<String> obligations) {
        var seen = new HashSet<String>();
        for (var method : node.methods()) {
            String key = method.name() + method.descriptor();
            require(seen.add(key));
            if (method.name().startsWith("<")) {
                continue;
            }
            int flags = method.accessFlags();
            require(!method.name().startsWith("access$") || !arities.contains(method.name()));
            if (Modifier.isAbstract(flags)) {
                obligations.add(key);
            }
            String signature = key.substring(0, key.indexOf(')') + 1);
            var child = declared.get(signature);
            if (child == null) {
                int count = MethodTypeDesc.ofDescriptor(method.descriptor()).parameterCount();
                require(!arities.contains(method.name() + "/" + count)
                        && ((flags & AccessFlags.ACC_VARARGS) == 0 || !arities.contains(method.name())));
                continue;
            }
            require(child.key().equals(key) && (child.flags() & (SPECIAL | Modifier.STATIC)) == 0
                    && (flags & (SPECIAL | Modifier.STATIC | Modifier.FINAL)) == 0
                    && (Modifier.isPublic(flags) || Modifier.isProtected(flags))
                    && DexClassParent.visibility(child.flags()) >= DexClassParent.visibility(flags));
            var local = workspace.definition(method.owner());
            if (local.isPresent()) {
                var def = local.get();
                require(def.reader().methodAnnotations(def.entry(), workspace.metadata(method.owner()), method)
                        .signature().isEmpty());
            } else {
                require(!workspace.libraries().genericMethod(method.owner(), key));
            }
        }
    }

    // 直接父类已声明为具体类. 按最近的实际类声明核验抽象义务, 不用接口默认实现补洞.
    private static void verifyImplementations(Map<String, DexHierarchy.Node> graph, String parent, Set<String> required) {
        for (String current = parent; current != null; current = graph.get(current).parent()) {
            for (var method : graph.get(current).methods()) {
                if (required.remove(method.name() + method.descriptor())) {
                    int flags = method.accessFlags();
                    require((flags & SPECIAL) == 0 && !Modifier.isAbstract(flags)
                            && !Modifier.isStatic(flags) && Modifier.isPublic(flags));
                }
            }
        }
        require(required.isEmpty());
    }
}
