package com.bingbaihanji.bdec.ir;

import com.bingbaihanji.bdec.DecompileContext;
import com.bingbaihanji.bdec.bytecode.model.ClassFileModel;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.type.TypeConstraints;
import com.bingbaihanji.bdec.type.TypeKind;
import com.bingbaihanji.bdec.type.TypeResolver;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.ClassEntry;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 方法内共享的 PHI 类型合并器. 仅读取类头, 不加载或初始化待反编译的类. */
final class PhiTypes {
    private static final JavaType OBJECT = JavaType.classType("java/lang/Object");
    private final DecompileContext context;
    private final Map<String, Parents> cache = new HashMap<>();

    // 类头中的直接父类和接口.
    private record Parents(String base, List<String> interfaces, boolean visible) {}

    // 保留读快照, 待回边和异常边绑定完成后再按实际定义收集消费约束.
    record Use(Variable read, JavaType expected) {}
    private final List<Use> uses = new ArrayList<>();
    private final String ownerPackage;

    // 记录引用上界以及布尔和整数的消费约束, 防止同一个 0/1 同时用于算术时误收窄.
    void expect(Value value, JavaType type) {
        if (value instanceof Variable read && type != null && !OBJECT.equals(type)) {
            uses.add(new Use(read, type));
        }
    }

    // 消费者顺序与原始 IR 顺序一致.
    List<Use> uses() {return uses;}

    // 比较内部类名所在的包, 不将其他包不可访问的基类写进源码.
    private static String packageName(String name) {
        return name.substring(0, name.lastIndexOf('/') + 1);
    }

    // 优先使用当前类, 避免经外部提供器重复读取自己.
    PhiTypes(DecompileContext context, ClassFileModel self) {
        this.context = context;
        ownerPackage = self == null ? null : packageName(self.internalName());
        if (self != null) {
            cache.put(self.internalName(), new Parents(self.superInternalName(), self.interfaceInternalNames(), true));
        }
    }

    // 排除确切的 null, 不能把静态类型为 Object 的普通值当成空值.
    static boolean isNull(Value value) {
        if (value instanceof InstructionRef ref && ref.instruction().opcode() == IrOpcode.CONST) {
            value = ref.instruction().operands().getFirst();
        }
        return value instanceof ConstantValue constant && constant.value() == null;
    }

    // 所有前驱同时求交, 避免先合并两臂后丢失第三臂需要的公共接口.
    JavaType merge(Collection<JavaType> inputs, JavaType expected) {
        return solve(inputs, expected == null ? Set.of() : Set.of(expected));
    }

    // 输入是所有到达定义的下界, 消费者是声明的上界. 不能由遍历顺序决定选取哪个接口.
    JavaType solve(Collection<JavaType> inputs, Set<JavaType> expected) {
        var evidence = new TypeConstraints();
        for (var input : inputs) {
            evidence.requireExact(input);
            if (evidence.state() == TypeConstraints.State.CONFLICT) {
                break;
            }
        }
        if (evidence.state() == TypeConstraints.State.UNKNOWN) {
            return OBJECT;
        }
        if (evidence.state() == TypeConstraints.State.EXACT) {
            return evidence.exactType();
        }
        // 精确类型冲突时只允许从全部前驱求公共类型, 不能用消费者类型补齐缺失的定义.
        var types = new LinkedHashSet<>(inputs);
        if (types.contains(null)) {
            return null;
        }
        if (types.stream().allMatch(t -> t.kind() == TypeKind.ARRAY)) {
            var components = types.stream().map(PhiTypes::component).toList();
            if (components.stream().allMatch(PhiTypes::reference)) {
                Set<JavaType> bounds = new LinkedHashSet<>();
                for (var bound : expected) {
                    if (bound.kind() == TypeKind.ARRAY) {
                        bounds.add(component(bound));
                    }
                }
                var element = solve(components, bounds);
                return element.kind() == TypeKind.ARRAY
                        ? JavaType.array(JavaType.elementOf(element), element.arrayDimensions() + 1)
                        : JavaType.array(element, 1);
            }
            return OBJECT;
        }
        if (types.stream().allMatch(PhiTypes::reference)) {
            if (types.stream().anyMatch(t -> t.kind() != TypeKind.CLASS || t.internalName() == null)) {
                return OBJECT;
            }
            return commonReference(types, expected);
        }
        // boolean 与 JVM 整型常量不直接互转, 不兼容的计算类型由调用方保留原值.
        if (types.stream().allMatch(t -> switch (t.kind()) {
            case BYTE, SHORT, CHAR, INT -> true;
            default -> false;
        })) {
            return JavaType.INT;
        }
        return null;
    }

    // 多维数组每次只去掉一层, 原始类型数组不能按数值提升规则合并.
    private static JavaType component(JavaType array) {
        if (array.element() == null) {
            return TypeResolver.parseFieldDescriptor(array.descriptor().substring(1));
        }
        return array.arrayDimensions() == 1 ? JavaType.elementOf(array)
                : JavaType.array(JavaType.elementOf(array), array.arrayDimensions() - 1);
    }

    // 判断是否为引用计算类型.
    static boolean reference(JavaType type) {
        return TypeConstraints.isReference(type);
    }

    // 优先最近公共父类, 仅当接口上界唯一时选接口, 无法证明时保留 Object.
    private JavaType commonReference(Set<JavaType> types, Set<JavaType> expected) {
        Set<String> common = null;
        for (var type : types) {
            var supers = hierarchy(type.internalName());
            if (common == null) {
                common = supers;
            } else {
                common.retainAll(supers);
            }
            if (common.isEmpty()) {
                return OBJECT;
            }
        }
        common.removeIf(name -> !cache.get(name).visible());
        // 只有确实属于全部输入的上界才能收窄. 先筛选同时满足所有使用位置的候选.
        Set<String> required = new LinkedHashSet<>();
        for (var bound : expected) {
            if (bound.kind() == TypeKind.CLASS && common.contains(bound.internalName())) {
                required.add(bound.internalName());
            }
        }
        if (!required.isEmpty()) {
            common.removeIf(name -> !hierarchy(name).containsAll(required));
        }
        String current = types.iterator().next().internalName();
        for (int i = 0; current != null && i <= cache.size(); i++) {
            if (common.contains(current)) {
                return JavaType.classType(current);
            }
            var parents = cache.get(current);
            current = parents == null ? null : parents.base();
        }
        if (required.size() == 1) {
            return JavaType.classType(required.iterator().next());
        }
        var minimal = new LinkedHashSet<>(common);
        for (String name : common) {
            var ancestors = hierarchy(name);
            ancestors.remove(name);
            minimal.removeAll(ancestors);
        }
        return minimal.size() == 1 ? JavaType.classType(minimal.getFirst()) : OBJECT;
    }

    // 以访问集截断循环继承, 限制异常输入引起的依赖展开.
    private Set<String> hierarchy(String name) {
        Set<String> seen = new LinkedHashSet<>();
        var queue = new ArrayDeque<String>();
        queue.add(name);
        while (!queue.isEmpty()) {
            var next = queue.remove();
            if ("java/lang/Object".equals(next) || !seen.add(next)) {
                continue;
            }
            if (seen.size() > 256) {
                return new LinkedHashSet<>();
            }
            var parents = cache.computeIfAbsent(next, this::parents);
            if (parents.base() != null) {
                queue.add(parents.base());
            }
            queue.addAll(parents.interfaces());
        }
        return seen;
    }

    // 平台类读取运行时模块资源, 用户类只走当前工作区的字节码提供器.
    private Parents parents(String name) {
        try {
            byte[] bytes;
            if (name.startsWith("java/")) {
                try (var stream = ClassLoader.getPlatformClassLoader().getResourceAsStream(name + ".class")) {
                    bytes = stream == null ? null : stream.readAllBytes();
                }
            } else {
                bytes = context == null ? null : context.loadClassBytes(name);
            }
            if (bytes != null) {
                var file = ClassFile.of().parse(bytes);
                if (name.equals(file.thisClass().asInternalName())) {
                    return new Parents(file.superclass().map(ClassEntry::asInternalName).orElse(null),
                            file.interfaces().stream().map(ClassEntry::asInternalName).toList(),
                            (file.flags().flagsMask() & ClassFile.ACC_PUBLIC) != 0
                                    || packageName(name).equals(ownerPackage));
                }
            }
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw cancelled;
        } catch (IOException | RuntimeException ignored) {
            // 缺少依赖或类头不完整时不推测继承关系.
        }
        return new Parents(null, List.of(), false);
    }
}
