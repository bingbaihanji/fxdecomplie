package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 请求内按需解析类声明. 只有输入集合中唯一的定义才能为类型转换或成员访问提供证明. */
final class DexWorkspace {
    // APK 不含启动类路径. 仅补充本地 Android 35 android.jar 核对过的直接父类边, 不虚构成员.
    private static final Map<String, String> PLATFORM_PARENTS = Map.of(
            "android/webkit/WebView", "android/widget/AbsoluteLayout",
            "android/widget/AbsoluteLayout", "android/view/ViewGroup",
            "android/view/ViewGroup", "android/view/View",
            "android/view/View", "java/lang/Object",
            "java/lang/RuntimeException", "java/lang/Exception",
            "java/lang/Exception", "java/lang/Throwable",
            "java/lang/Throwable", "java/lang/Object");
    // 即使没有平台类路径, 也不能把 Object 的同名重载或覆盖当作唯一泛型候选.
    private static final Set<String> OBJECT_METHOD_NAMES = Set.of("getClass", "hashCode", "equals", "clone",
            "toString", "notify", "notifyAll", "wait", "finalize");
    // 可跨请求共享的外部类声明, 独立于工作区字节和寄存器状态.
    private final DexClassPath libraries;
    private final Function<String, List<byte[]>> candidates;
    private final boolean linked;
    private final boolean indexed;
    private final Map<String, Optional<DexCodeReader.Definition>> definitions = new HashMap<>();
    private final Map<String, DexCodeReader.Metadata> metadata = new HashMap<>();
    private final DexHierarchy hierarchy = new DexHierarchy(this::node);

    // 空输入仅供已解码的单方法验证使用.
    DexWorkspace(List<byte[]> files) {
        this(files, DexClassPath.empty());
    }

    // 文件列表只在本次解码期间持有.
    DexWorkspace(List<byte[]> files, DexClassPath libraries) {
        this.libraries = libraries;
        require(files != null && files.size() <= 64 && files.stream().noneMatch(java.util.Objects::isNull));
        var snapshot = List.copyOf(files);
        candidates = ignored -> snapshot;
        linked = !snapshot.isEmpty();
        indexed = false;
    }

    // 宿主有完整且无重复的工作区索引时仅加载命中条目, 仍由本库检查真实类定义.
    DexWorkspace(Function<String, Optional<byte[]>> index, DexClassPath libraries) {
        this.libraries = libraries;
        require(index != null);
        candidates = name -> index.apply(name).map(List::of).orElseGet(List::of);
        linked = true;
        indexed = true;
    }

    // 不能从重复类中任选一份, 包括仅作为继承链中间节点的类.
    Optional<DexCodeReader.Definition> definition(String owner) {
        return definitions.computeIfAbsent(owner, name -> {
            require(definitions.size() < 128 && DexTypes.validOwner(name));
            Optional<DexCodeReader.Definition> found = Optional.empty();
            require(!Thread.currentThread().isInterrupted());
            for (var bytes : candidates.apply(name)) {
                require(!Thread.currentThread().isInterrupted());
                var match = DexCodeReader.locate(bytes, name);
                require(!indexed || match.isPresent());
                if (match.isPresent()) {
                    require(found.isEmpty());
                    found = match;
                }
            }
            return found;
        });
    }

    // 外部库可能不在 APK 中, 不能因缺失而捏造声明或未知的继承边.
    private Optional<DexHierarchy.Node> node(String owner) {
        var def = definition(owner);
        if (def.isPresent()) {
            return Optional.of(metadata.computeIfAbsent(owner, key -> {
                require(metadata.size() < 32);
                return def.get().reader().metadata(def.get().entry());
            }).node());
        }
        return libraries.node(owner).or(() -> platformType(owner));
    }

    // 泛型实参可能仅存在于注解中, 不能用方法本身的可见性代替它的可见性.
    void verifySignatureType(String owner, String caller) {
        if (owner.equals(caller) || DexGenericSignature.publicPlatformType(owner)) {
            return;
        }
        require(owner.contains("/") || !caller.contains("/"));
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        require(DexHierarchy.visibleType(owner, caller, type.flags()));
    }

    // 限定为工作区内直接继承 Object 的普通类, 不从平台或继承链猜测泛型实参.
    private DexCodeReader.Definition genericDefinition(String owner) {
        var def = definition(owner).orElseThrow(IllegalArgumentException::new);
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        require((type.flags() & ~(Modifier.PUBLIC | Modifier.FINAL)) == 0
                && "java/lang/Object".equals(type.parent()) && type.interfaces().isEmpty());
        return def;
    }

    // 已确认的普通类没有 Signature 时返回空串, 缺失或重复的类不能视为无类型变量.
    String classSignature(String owner) {
        try {
            var def = definition(owner).orElseThrow(IllegalArgumentException::new);
            String signature = def.reader().classSignature(def.entry());
            if (!signature.isEmpty()) {
                genericDefinition(owner);
            }
            return signature;
        } catch (IndexOutOfBoundsException | java.nio.BufferUnderflowException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    // 先按完整原型核对声明可见性和静态性, 再从同一份工作区定义中读取原始方法签名.
    String methodSignature(DexCode.Method target, String caller, int op) {
        require(target != null && DexTypes.validName(target.name()) && !OBJECT_METHOD_NAMES.contains(target.name()));
        String owner = target.owner();
        try {
            var def = genericDefinition(owner);
            boolean stat = op == 0x71 || op == 0x77;
            var declaration = hierarchy.method(owner, target.name(), target.descriptor(), caller, stat)
                    .orElseThrow(IllegalArgumentException::new);
            require(owner.equals(declaration.owner()) && (target.accessFlags() == -1
                    || target.accessFlags() == declaration.accessFlags()));
            return def.reader().methodSignature(def.entry(), metadata.get(owner), declaration, op);
        } catch (IndexOutOfBoundsException | java.nio.BufferUnderflowException invalid) {
            throw new IllegalArgumentException(invalid);
        }
    }

    // 仅当 DEX 中没有定义时补充已核对的平台继承边.
    static Optional<DexHierarchy.Node> platformType(String owner) {
        // 只补接口的种类和父边. 没有泛型替换信息时不提供擦除后的 compareTo(Object).
        if (owner.equals("java/lang/Comparable") || owner.equals("java/lang/Cloneable")
                || owner.equals("java/io/Serializable")) {
            return Optional.of(new DexHierarchy.Node(Modifier.PUBLIC | Modifier.INTERFACE | Modifier.ABSTRACT,
                    "java/lang/Object", List.of(), List.of(), List.of()));
        }
        return Optional.ofNullable(PLATFORM_PARENTS.get(owner))
                .map(parent -> new DexHierarchy.Node(Modifier.PUBLIC, parent, List.of(), List.of(), List.of()));
    }

    // 只有实际声明能证明成员类名称, 不从匿名类编号或任意美元符号推测嵌套关系.
    String type(String descriptor) {
        if (descriptor.contains("$")) {
            require(DexTypes.validType(descriptor));
            int dims = descriptor.lastIndexOf('[') + 1;
            String name = descriptor.substring(dims + 1, descriptor.length() - 1);
            if (libraries.contains(name) && definition(name).isEmpty()) {
                return libraries.sourceName(name).orElseThrow(IllegalArgumentException::new) + "[]".repeat(dims);
            }
        }
        return DexTypedMethod.type(descriptor);
    }

    // 发布前只复核已解码的调用地址, 也覆盖整数和异常结构化路径.
    void verifyExternal(DexCode code, String caller, Set<Integer> addresses) {
        if (libraries == DexClassPath.empty() || code.methods().isEmpty()) {
            return;
        }
        short[] words = code.units();
        for (int pc : addresses) {
            int op = words[pc] & 255;
            if (DexInvokeDecoder.width(op) == 3) {
                var target = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
                require(target != null);
                verifyExternalCall(code, caller, target, op, pc);
            }
        }
    }

    // 外部方法的实际声明可能在父类中. 检查分派种类和可见性后再使用声明的异常表.
    private void verifyExternalCall(DexCode code, String caller, DexCode.Method target, int op, int pc) {
        String owner = target.owner();
        if (target.accessFlags() != -1 || !libraries.contains(owner) || definition(owner).isPresent()) {
            return;
        }
        boolean stat = op == 0x71 || op == 0x77;
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        if (target.name().equals("<init>")) {
            require((op == 0x70 || op == 0x76) && !Modifier.isAbstract(type.flags()));
        } else {
            require(op != 0x70 && op != 0x76);
            require(stat || Modifier.isInterface(type.flags()) == (op == 0x72 || op == 0x78));
        }
        var method = hierarchy.method(owner, target.name(), target.descriptor(), caller, stat)
                .orElseThrow(IllegalArgumentException::new);
        require(libraries.contains(method.owner()) && definition(method.owner()).isEmpty());
        for (String thrown : libraries.exceptions(method.owner(), method.name() + method.descriptor())) {
            require(handled(code, pc, thrown));
        }
    }

    // catch-all 可能只是 finally 的清理和重抛, 不能视为消费了受检异常.
    private boolean handled(DexCode code, int pc, String thrown) {
        String actual = "L" + thrown + ";";
        if (hierarchy.assignable(actual, "Ljava/lang/RuntimeException;")
                || hierarchy.assignable(actual, "Ljava/lang/Error;")) {
            return true;
        }
        return code.exceptions().stream().anyMatch(t -> hierarchy.assignable(actual, "L" + t + ";"))
                || code.handlers().stream().anyMatch(h -> h.start() <= pc && pc < h.end() && h.type() != null
                && hierarchy.assignable(actual, "L" + h.type() + ";"));
    }

    // SSA 使用点和源码实参采用同一条可赋值规则.
    boolean accepts(String actual, String expected) {
        return actual.equals(expected) || linked && hierarchy.assignable(actual, expected);
    }

    // 仅在工作区内合并不同的来源. 即使未提供平台声明, Object 根上界仍可由描述符证明.
    String joinReferences(Set<String> types, String expected, String caller) {
        require(linked && types.size() > 1);
        if (expected.equals("Ljava/lang/Object;") && types.contains(expected)) {
            return expected;
        }
        return hierarchy.joinReferences(List.copyOf(types), expected, caller).orElseThrow(IllegalArgumentException::new);
    }

    // 显式向上转型固定 Java 重载选择, 禁止用向下强转掩盖未知类型.
    String argument(DexTypedRegisters slots, int slot, String expected) {
        String actual = slots.descriptor(slot);
        String value = slots.read(slot, actual);
        if (actual.equals(expected)) {
            return value;
        }
        require(accepts(actual, expected));
        return "((" + type(expected) + ") " + value + ")";
    }

    // 不跨过同名隐藏字段, 限定符仍然是 DEX 引用的接收者类型.
    DexCode.Field field(DexCode.FieldRef ref, String caller) {
        require(ref != null && DexTypes.validName(ref.name()));
        if (ref.owner().contains("$")) {
            type("L" + ref.owner() + ";");
        }
        var member = hierarchy.field(ref.owner(), ref.name(), ref.descriptor(), caller, false)
                .orElseThrow(IllegalArgumentException::new);
        require((member.flags() & AccessFlags.ACC_SYNTHETIC) == 0);
        return new DexCode.Field(member.name(), member.descriptor(), Modifier.isFinal(member.flags()));
    }

    // 已有声明时必须核对分派, 不允许把缺失或私有方法当成外部 API.
    void verifyCall(DexCode.Method target, String caller, int op) {
        if (target.accessFlags() != -1 || definition(target.owner()).isEmpty()) {
            return;
        }
        boolean stat = op == 0x71 || op == 0x77;
        var type = node(target.owner()).orElseThrow(IllegalArgumentException::new);
        require(stat || Modifier.isInterface(type.flags()) == (op == 0x72 || op == 0x78));
        var method = hierarchy.method(target.owner(), target.name(), target.descriptor(), caller, stat)
                .orElseThrow(IllegalArgumentException::new);
        require((method.accessFlags() & (AccessFlags.ACC_SYNTHETIC | AccessFlags.ACC_BRIDGE)) == 0);
    }

    // 构造器不能继承. 调用方和声明类不同的情况下只接受可访问的直接构造器.
    void verifyConstructor(DexCode.Method target, String caller) {
        if (definition(target.owner()).isEmpty()) {
            return;
        }
        var type = node(target.owner()).orElseThrow(IllegalArgumentException::new);
        require(!Modifier.isAbstract(type.flags()) && !Modifier.isInterface(type.flags()));
        require(hierarchy.method(target.owner(), "<init>", target.descriptor(), caller, false).isPresent());
    }

    // 匿名类不能直接用二进制名作为局部声明. 先确认接口, 发射前再验证捕获和回调实现.
    String allocationType(String owner, String caller) {
        if (!owner.contains("$")) {
            return "L" + owner + ";";
        }
        require(owner.startsWith(caller + "$") && owner.substring(caller.length() + 1).matches("[1-9][0-9]*"));
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        require((type.flags() & ~Modifier.FINAL) == 0 && "java/lang/Object".equals(type.parent())
                && type.interfaces().equals(List.of("java/lang/Runnable")) && type.methods().size() == 2);
        require(metadata.containsKey(owner));
        return "Ljava/lang/Runnable;";
    }

    // 仅接受同一外部类下的匿名 Runnable, 无其他字段, 初始化逻辑或可覆盖方法.
    String action(DexCode.Method constructor, String caller, String descriptor, String expression) {
        String owner = constructor.owner();
        require(allocationType(owner, caller).equals("Ljava/lang/Runnable;") && metadata.containsKey(owner));
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        int id = metadata.get(owner).singleField();
        require(id >= 0 && type.fields().size() == 1);
        var field = type.fields().getFirst();
        require(field.flags() == (Modifier.FINAL | AccessFlags.ACC_SYNTHETIC) && field.descriptor().equals(descriptor));
        var def = definition(owner).orElseThrow(IllegalArgumentException::new);
        var init = def.reader().callback(def.entry(), "<init>", constructor.descriptor());
        var run = def.reader().callback(def.entry(), "run", "()V");
        require(init.accessFlags() == 0x10000 && run.accessFlags() == Modifier.PUBLIC);
        require(init.exceptions().isEmpty() && run.exceptions().isEmpty());
        for (var call : run.methods().values()) {
            verifyCall(call, owner, 0x6e);
            verifyExternalCall(run, owner, call, 0x6e, -1);
        }
        return DexCapturedAction.render(owner, init, run, id, descriptor, expression);
    }
}
