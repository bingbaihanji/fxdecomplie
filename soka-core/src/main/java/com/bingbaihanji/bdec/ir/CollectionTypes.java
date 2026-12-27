package com.bingbaihanji.bdec.ir;

import com.bingbaihanji.bdec.bytecode.parser.SignatureParser;
import com.bingbaihanji.bdec.semantic.SemanticTag;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.type.TypeKind;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/** 无 LVTT 时从新建集合的全部写入和返回签名恢复不变类型参数. 逃逸或证据冲突则保留擦除类型. */
final class CollectionTypes {
    private static final Set<String> ELEMENTS = Set.of("java/util/ArrayList", "java/util/LinkedList",
            "java/util/Vector", "java/util/HashSet", "java/util/LinkedHashSet", "java/util/ArrayDeque");
    private static final Set<String> MAPS = Set.of("java/util/HashMap", "java/util/LinkedHashMap",
            "java/util/TreeMap", "java/util/concurrent/ConcurrentHashMap");
    private static final Set<String> READ_ONLY = Set.of("size", "isEmpty", "contains", "containsKey",
            "containsValue", "clear", "toArray", "hashCode", "toString", "equals");

    private final JavaType[] arguments;
    private boolean valid = true;

    // 单参数集合与键值映射分别建立独立约束槽.
    private CollectionTypes(int count) {
        arguments = new JavaType[count];
    }

    // 只对同一族的标准实现建立候选. 副本, 未知工厂, 用户子类及有来源集合的构造器不参与猜测.
    static void refine(LinearIr ir, Map<Variable, List<Variable>> webs, Map<Variable, IrInstruction> stores,
                       Set<Variable> named, Map<Variable, JavaType> types, UnaryOperator<Variable> root) {
        Map<Variable, CollectionTypes> candidates = new HashMap<>();
        for (var entry : webs.entrySet()) {
            var key = entry.getKey();
            var type = types.get(key);
            if (type == null || type.kind() != TypeKind.CLASS || !type.typeArguments().isEmpty()
                    || named.contains(key) || type.internalName() == null
                    || !type.internalName().startsWith("java/util/")) {
                continue;
            }
            int count = arity(entry.getValue(), stores);
            if (count != 0) {
                candidates.put(key, new CollectionTypes(count));
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        var returned = genericReturn(ir);
        Set<Integer> unsafe = new HashSet<>();
        for (var i : ir.instructions()) {
            var operands = i.operands();
            if (i.opcode() == IrOpcode.INVOKE && "<init>".equals(i.nameHint()) && operands.size() > 1
                    && operands.getFirst() instanceof InstructionRef ref
                    && operands.stream().skip(1).anyMatch(v -> PhiTypes.reference(v.type()))) {
                unsafe.add(ref.instruction().id());
            }
            for (int n = 0; n < operands.size(); n++) {
                if (operands.get(n) instanceof InstructionRef ref) {
                    checkRead(ref.instruction(), i, candidates, root);
                } else if (operands.get(n) instanceof Variable v) {
                    var candidate = candidates.get(root.apply(v));
                    if (candidate != null && candidate.valid) {
                        candidate.accept(i, n, returned, types, root);
                    }
                }
            }
        }
        candidates.forEach((key, candidate) -> {
            for (var v : webs.get(key)) {
                var init = (InstructionRef) stores.get(v).operands().getLast();
                if (unsafe.contains(init.instruction().id())) {
                    return;
                }
            }
            if (candidate.valid && Arrays.stream(candidate.arguments).allMatch(Objects::nonNull)) {
                var raw = types.get(key);
                types.put(key, new JavaType(TypeKind.CLASS, raw.internalName(), raw.descriptor(),
                        List.of(candidate.arguments), 0));
            }
        });
    }

    // 擦除后的 Object 直接参与重载选择时, 收窄 get/put/set 的返回类型会改变目标方法.
    // 只接受原字节码已经检查过的类型, 且该类型须与写入及返回签名一致.
    private static void checkRead(IrInstruction call, IrInstruction user, Map<Variable, CollectionTypes> candidates,
                                  UnaryOperator<Variable> root) {
        if (call.opcode() != IrOpcode.INVOKE || call.operands().isEmpty()
                || !(call.operands().getFirst() instanceof Variable receiver)
                || !("get".equals(call.nameHint()) || "put".equals(call.nameHint()) || "set".equals(call.nameHint()))) {
            return;
        }
        var candidate = candidates.get(root.apply(receiver));
        if (candidate != null) {
            if (user.opcode() == IrOpcode.CAST) {
                candidate.constrain(candidate.arguments.length - 1, user.resultType());
            } else {
                candidate.valid = false;
            }
        }
    }

    // 所有 PHI 前驱都必须来自相同参数个数的全新实例.
    private static int arity(List<Variable> web, Map<Variable, IrInstruction> stores) {
        int count = 0;
        for (var v : web) {
            var store = stores.get(v);
            if (store == null || !(store.operands().getLast() instanceof InstructionRef ref)
                    || ref.instruction().opcode() != IrOpcode.NEW) {
                return 0;
            }
            var owner = ref.type().internalName();
            int current = ELEMENTS.contains(owner) ? 1 : MAPS.contains(owner) ? 2 : 0;
            if (current == 0 || count != 0 && count != current) {
                return 0;
            }
            count = current;
        }
        return count;
    }

    // 返回签名可以为没有写入的空集合提供精确的目标类型.
    private static List<JavaType> genericReturn(LinearIr ir) {
        if (ir.method().signature() != null) {
            try {
                var parts = SignatureParser.parseMethodSignature(ir.method().signature());
                if (parts != null && parts.length > 0) {
                    return parts[parts.length - 1].typeArguments();
                }
            } catch (RuntimeException ignored) {
                // 损坏或不支持的签名不能作为约束.
            }
        }
        return List.of();
    }

    // 只有集合本身是接收者时才识别 add/set/put, 不能将同名静态方法的首个参数当接收者.
    private void accept(IrInstruction i, int index, List<JavaType> returned, Map<Variable, JavaType> types,
                        UnaryOperator<Variable> root) {
        if (i.opcode() == IrOpcode.LOAD || i.opcode() == IrOpcode.STORE && index == 0) {
            return;
        }
        if (i.opcode() == IrOpcode.RETURN && returned.size() == arguments.length) {
            for (int n = 0; n < arguments.length; n++) {
                constrainReturn(n, returned.get(n));
            }
            return;
        }
        if (index != 0 || i.opcode() != IrOpcode.INVOKE || i.hasTag(SemanticTag.DECLARING_CLASS)
                || i.hasTag(SemanticTag.INDY) || i.nameHint() == null) {
            valid = false;
            return;
        }
        var args = i.operands();
        var name = i.nameHint();
        if (READ_ONLY.contains(name) || "get".equals(name)) {
            return;
        }
        if (arguments.length == 2 && "put".equals(name) && args.size() == 3
                || arguments.length == 1 && ("add".equals(name) || "set".equals(name)) && args.size() >= 2) {
            for (int n = 0; n < arguments.length; n++) {
                var arg = args.get(args.size() - arguments.length + n);
                if (!PhiTypes.isNull(arg)) {
                    constrain(n, arg instanceof Variable v ? types.get(root.apply(v)) : arg.type());
                }
            }
        } else {
            valid = false;
        }
    }

    /** 返回签名是嵌套实参的证据. 写入和读回仍需独立校验, 不从单次写入猜测嵌套类型. */
    private void constrainReturn(int index, JavaType type) {
        if (!concrete(type) || arguments[index] != null && !arguments[index].equals(type)) {
            valid = false;
        } else {
            arguments[index] = type;
        }
    }

    /** 任一层含通配符或未绑定类型变量时保留擦除类型. */
    private static boolean concrete(JavaType type) {
        return type != null && type.kind() == TypeKind.CLASS
                && type.typeArguments().stream().allMatch(CollectionTypes::concrete);
    }

    // 不引入原字节码没有保证的类型变量, 通配符或隐式数值转换.
    private void constrain(int index, JavaType type) {
        if (type == null || type.kind() != TypeKind.CLASS || !type.typeArguments().isEmpty()
                || arguments[index] != null && !arguments[index].equals(type)) {
            valid = false;
        } else {
            arguments[index] = type;
        }
    }
}
