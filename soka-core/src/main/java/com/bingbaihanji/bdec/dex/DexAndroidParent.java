package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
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
        boolean thread = layout.parent().equals("java/lang/Thread");
        require(layout.header().signature().isEmpty() && layout.header().capturesOuter() == thread
                && !Modifier.isAbstract(layout.flags()) && !workspace.libraryContains(owner));
        var graph = new DexHierarchy(workspace::node).ancestry(layout.parent());
        require(!graph.containsKey(owner) && graph.containsKey("java/lang/Object"));
        if (thread) {
            verifyThread(owner, workspace, layout, graph);
        }
        boolean savedState = layout.parent().equals(DexSavedStateParent.BASE);
        if (savedState) {
            DexSavedStateParent.verifySdk(workspace.libraries(), name -> workspace.definition(name).isPresent());
        }
        boolean creator = savedState && DexSavedStateParent.hasCreator(owner, workspace, layout);
        // 抽象直接父类仅接受可逐项读取声明和方法注解的本地依赖.
        require(!Modifier.isAbstract(graph.get(layout.parent()).flags())
                || workspace.definition(layout.parent()).isPresent());
        var declared = new HashMap<String, DexClassLayout.Method>();
        var arities = new HashSet<String>();
        for (var method : layout.methods()) {
            String key = method.key();
            if (key.startsWith("<")) {
                require(method.annotations().equals(DexAnnotationReader.Annotations.EMPTY));
                if (creator && key.equals("<clinit>()V")) {
                    require(method.flags() == (DexMemberFlags.ACC_CONSTRUCTOR | Modifier.STATIC));
                    continue;
                }
                boolean bridge = (thread || savedState) && DexConstructorBridge.hasMarker(key);
                require(key.startsWith("<init>("));
                require(bridge ? method.flags() == (DexMemberFlags.ACC_CONSTRUCTOR | AccessFlags.ACC_SYNTHETIC)
                        : (method.flags() & SPECIAL) == 0);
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
        if (graph.containsKey(DexComparableParent.CONTRACT)) {
            require(!arities.contains("compareTo"));
            DexComparableParent.verify(workspace, graph);
        }
        var fields = new HashSet<String>();
        layout.fields().forEach(field -> fields.add(field.name()));
        var obligations = new HashSet<String>();
        for (var entry : graph.entrySet()) {
            String name = entry.getKey();
            var node = entry.getValue();
            if (name.equals(DexComparableParent.CONTRACT)) {
                continue;
            }
            verifyNode(workspace, name, node, thread);
            // 逐层检查同名声明, 近处的私有字段不能替更远的可见字段消除冲突.
            for (var field : node.fields()) {
                if (fields.contains(field.name()) && !(creator && DexSavedStateParent.hidesCreator(field))) {
                    require(!Modifier.isInterface(node.flags()) && privateField(field.flags()));
                }
            }
            if (!Modifier.isInterface(node.flags())) {
                require(!name.contains("$") || savedState && name.equals(layout.parent()));
            }
            verifyMethods(workspace, node, declared, arities, obligations);
        }
        // 已对照所有同原型父声明核对可见性和返回值, 由具体子类直接兑现的义务不再向上查找.
        declared.values().forEach(method -> obligations.remove(method.key()));
        verifyImplementations(graph, layout.parent(), obligations);
    }

    // 复用创建点的私有成员和双向外围声明证明, 不因没有调用点而省略校验.
    private static void verifyThread(String owner, DexWorkspace workspace, DexClassLayout layout,
                                     Map<String, DexHierarchy.Node> graph) {
        var member = layout.header().member();
        require(layout.contracts().isEmpty() && member.matches(owner, layout.flags())
                && workspace.innerMember(owner).filter(member::equals).isPresent());
        workspace.allocationType(owner, member.enclosing());
        // 只核准实际库中的 Thread -> Object + Runnable, 不向其他 Android 父链开放 java.lang 类型.
        var thread = graph.get(layout.parent());
        require("java/lang/Object".equals(thread.parent()) && thread.interfaces().equals(List.of("java/lang/Runnable"))
                && graph.get("java/lang/Object").interfaces().isEmpty());
        var runnable = graph.get("java/lang/Runnable");
        require("java/lang/Object".equals(runnable.parent()) && runnable.interfaces().isEmpty());
        var contract = new DexCode.Method("java/lang/Runnable", "run", "()V", Modifier.PUBLIC | Modifier.ABSTRACT);
        require(runnable.methods().contains(contract)
                && thread.methods().contains(new DexCode.Method(layout.parent(), "run", "()V", Modifier.PUBLIC)));
    }

    // 只有合法的普通私有字段不参与继承. 实际指令仍按符号所有者解析, 不授予父字段访问权.
    private static boolean privateField(int flags) {
        return (flags & DexMemberFlags.VISIBILITY) == Modifier.PRIVATE
                && (flags & ~Modifier.fieldModifiers()) == 0
                && !(Modifier.isFinal(flags) && Modifier.isVolatile(flags));
    }

    // 既不能以 APK 覆盖启动类路径, 也不能让回退的内置父边充当库声明.
    private static void verifyNode(DexWorkspace workspace, String name, DexHierarchy.Node node, boolean thread) {
        int flags = node.flags();
        require((flags & ~(Modifier.ABSTRACT | Modifier.INTERFACE | AccessFlags.ACC_SUPER)) == Modifier.PUBLIC
                && (!Modifier.isInterface(flags) || Modifier.isAbstract(flags))
                && name.equals("java/lang/Object") == (node.parent() == null));
        var local = workspace.definition(name);
        if (name.startsWith("androidx/")) {
            var def = local.orElseThrow(IllegalArgumentException::new);
            require(!workspace.libraryContains(name) && (def.reader().classSignature(def.entry()).isEmpty()
                    || node.interfaces().contains(DexComparableParent.CONTRACT)));
        } else {
            boolean platform = thread ? name.equals("java/lang/Thread") || name.equals("java/lang/Runnable")
                    : name.startsWith("android/");
            require((platform || name.equals("java/lang/Object")) && local.isEmpty()
                    && workspace.libraries().plainType(name));
        }
    }

    // 父链可能存在同名不同元数方法. 只允许精确覆盖, 拒绝可能竞争的重载和返回类型漂移.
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
                require(Modifier.isPublic(flags) || Modifier.isProtected(flags));
                obligations.add(key);
            }
            String signature = key.substring(0, key.indexOf(')') + 1);
            var child = declared.get(signature);
            if (child == null) {
                int count = MethodTypeDesc.ofDescriptor(method.descriptor()).parameterCount();
                require((flags & AccessFlags.ACC_VARARGS) == 0 || !arities.contains(method.name()));
                if (arities.contains(method.name() + "/" + count)) {
                    var proto = MethodTypeDesc.ofDescriptor(method.descriptor());
                    require((flags & SPECIAL) == 0 && declared.entrySet().stream()
                            .filter(e -> e.getKey().startsWith(method.name() + "("))
                            .allMatch(e -> DexHierarchy.separateArguments(e.getValue().proto(), proto)));
                }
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

    // 按最近的实际类声明核验抽象义务, 不用接口默认实现补洞.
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
