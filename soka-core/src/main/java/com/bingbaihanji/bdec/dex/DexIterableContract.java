package com.bingbaihanji.bdec.dex;

import java.lang.constant.ClassDesc;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 将唯一的可迭代接口实参投影到具体实现的迭代器返回类型, 不把擦除相同当成实现证据. */
final class DexIterableContract {
    // 接口的类型变量独立声明, 不能假设两边使用同一个名称.
    private static final String ITERABLE = "java/lang/Iterable";
    private static final String ITERATOR = "java/util/Iterator";
    private static final String ITERATE = "iterator()Ljava/util/Iterator;";
    private static final String PREFIX = "Ljava/lang/Object;Ljava/lang/Iterable<";

    // 不保存工作区或方法状态.
    private DexIterableContract() {
        throw new AssertionError();
    }

    // 只选择带有完整签名的普通类, 原始类型和多接口仍由其他路径核准.
    static boolean matches(DexClassLayout layout) {
        return !Modifier.isInterface(layout.flags()) && layout.contracts().equals(List.of(ITERABLE))
                && layout.header().signature().startsWith(PREFIX);
    }

    // 抽象类可延后实现, 具体类须自行兑现完整契约.
    static DexClassProjection project(String owner, DexWorkspace workspace, DexClassLayout layout) {
        String element = element(owner, workspace, layout);
        verifyMethods(layout, element, Modifier.isAbstract(layout.flags()));
        String source = DexGenericSignature.field("L" + ITERABLE + "<" + element + ">;",
                ClassDesc.ofInternalName(ITERABLE), DexClassVariables.EMPTY);
        return new DexClassProjection(List.of(), source);
    }

    // 静态成员继承外围的确定实参, 不从 next 的擦除桥反推接口类型.
    static void verifyChild(String owner, DexWorkspace workspace, DexClassLayout base, DexClassLayout child) {
        require(Modifier.isAbstract(base.flags()));
        verifyMethods(child, element(owner, workspace, base), false);
    }

    // 首轮仅接纳无类型变量的顶层引用实参. 通配符, 数组, 嵌套参数化实参均不能降级.
    private static String element(String owner, DexWorkspace workspace, DexClassLayout layout) {
        String signature = layout.header().signature();
        require(matches(layout) && layout.parent().equals("java/lang/Object") && signature.endsWith(";>;")
                && signature.length() > PREFIX.length() + 4 && signature.length() <= 8192);
        String element = signature.substring(PREFIX.length(), signature.length() - 2);
        String type = element.substring(1, element.length() - 1);
        require(element.startsWith("L") && DexTypes.validOwner(type) && !type.contains("$")
                && workspace.definition(type).isEmpty() && workspace.libraryContains(type)
                && !workspace.libraries().classSignature(type).startsWith("<"));
        require(workspace.definition("java/lang/Object").isEmpty() && !workspace.libraryContains(owner));
        var root = workspace.libraries().node("java/lang/Object").orElseThrow(IllegalArgumentException::new);
        require(root.parent() == null && root.interfaces().isEmpty() && Modifier.isPublic(root.flags())
                && !Modifier.isInterface(root.flags()) && !Modifier.isFinal(root.flags()));
        var declared = workspace.libraries().node(type).orElseThrow(IllegalArgumentException::new);
        require(Modifier.isPublic(declared.flags()) && !Modifier.isInterface(declared.flags())
                && DexGenericSignature.publicPlatformType(type));
        workspace.verifySignatureType(type, owner);
        workspace.verifyPackageRoot(type, owner);
        workspace.verifyPackageRoot(ITERABLE, owner);
        verifyProtocol(workspace, ITERABLE, Set.of(ITERATE));
        verifyProtocol(workspace, ITERATOR, Set.of("hasNext()Z", "next()Ljava/lang/Object;"));
        return element;
    }

    // 核对实际类路径上的两个接口. 只接受唯一无界变量和已知抽象义务, 不合并额外父接口.
    private static void verifyProtocol(DexWorkspace workspace, String owner, Set<String> required) {
        var library = workspace.libraries();
        var node = library.node(owner).orElseThrow(IllegalArgumentException::new);
        int flags = Modifier.PUBLIC | Modifier.ABSTRACT | Modifier.INTERFACE;
        require(workspace.definition(owner).isEmpty() && node.flags() == flags && node.interfaces().isEmpty()
                && "java/lang/Object".equals(node.parent()) && node.fields().isEmpty() && node.methods().size() <= 16);
        var variables = DexGenericSignature.classVariables(library.classSignature(owner));
        require(variables.size() == 1);
        String variable = "T" + variables.getFirst() + ";";
        var remaining = new HashSet<>(required);
        var defaults = new HashSet<>(owner.equals(ITERABLE)
                ? Set.of("forEach(Ljava/util/function/Consumer;)V", "spliterator()Ljava/util/Spliterator;")
                : Set.of("forEachRemaining(Ljava/util/function/Consumer;)V", "remove()V"));
        for (var method : node.methods()) {
            String key = method.name() + method.descriptor();
            if (method.accessFlags() == Modifier.PUBLIC) {
                String expected = switch (key) {
                    case "spliterator()Ljava/util/Spliterator;" -> "()Ljava/util/Spliterator<" + variable + ">;";
                    case "remove()V" -> "";
                    default -> "(Ljava/util/function/Consumer<-" + variable + ">;)V";
                };
                require(defaults.remove(key) && library.exceptions(owner, key).isEmpty()
                        && library.methodSignature(owner, key).equals(expected));
                continue;
            }
            require(method.accessFlags() == (Modifier.PUBLIC | Modifier.ABSTRACT) && remaining.remove(key)
                    && library.exceptions(owner, key).isEmpty());
            String signature = switch (key) {
                case ITERATE -> "()Ljava/util/Iterator<" + variable + ">;";
                case "next()Ljava/lang/Object;" -> "()" + variable;
                default -> "";
            };
            require(library.methodSignature(owner, key).equals(signature));
        }
        require(remaining.isEmpty() && defaults.isEmpty());
    }

    // 只沿接收者自己声明的确定接口投影, 不从外层方法返回类型倒推被捕获迭代器的元素类型.
    static String invocation(DexWorkspace workspace, DexTypedCall call, DexTypedRegisters slots, int op) {
        var target = call.method();
        String owner = target.owner();
        if (op != 0x6e && op != 0x74 || !target.name().equals("iterator")
                || !target.descriptor().equals("()Ljava/util/Iterator;")
                || !slots.descriptor(call.receiver()).equals(call.receiverType())
                || !workspace.libraryContains(ITERABLE) || workspace.definition(owner).isEmpty()) {
            return "";
        }
        var definition = workspace.definition(owner).orElseThrow(IllegalArgumentException::new);
        if (!definition.reader().classSignature(definition.entry()).startsWith(PREFIX)) {
            return "";
        }
        var layout = workspace.analysis(owner).layout;
        String element = element(owner, workspace, layout);
        verifyMethods(layout, element, Modifier.isAbstract(layout.flags()));
        return DexGenericSignature.field("L" + ITERATOR + "<" + element + ">;",
                ClassDesc.ofInternalName(ITERATOR), DexClassVariables.EMPTY);
    }

    // 不允许与默认方法冲突, 或用原始 Iterator 和不一致的显式实参兑现契约.
    private static void verifyMethods(DexClassLayout layout, String element, boolean deferred) {
        boolean found = false;
        for (var method : layout.methods()) {
            String key = method.key();
            DexClassLayout.Method.inheritedKey(key);
            require(!key.startsWith("forEach(") && !key.startsWith("spliterator("));
            if (key.startsWith("iterator(")) {
                require(!found && key.equals(ITERATE) && (method.flags() & ~Modifier.FINAL) == Modifier.PUBLIC
                        && method.annotations().exceptions().isEmpty()
                        && method.annotations().signature().equals("()Ljava/util/Iterator<" + element + ">;"));
                found = true;
            }
        }
        require(deferred || found);
    }
}
