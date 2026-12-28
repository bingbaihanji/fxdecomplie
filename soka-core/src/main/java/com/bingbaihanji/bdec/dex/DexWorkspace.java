package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
    private final Function<String, List<byte[]>> candidates;
    private final boolean linked;
    private final boolean indexed;
    private final Map<String, Optional<DexCodeReader.Definition>> definitions = new HashMap<>();
    private final Map<String, DexCodeReader.Metadata> metadata = new HashMap<>();
    private final DexHierarchy hierarchy = new DexHierarchy(this::node);

    // 空输入仅供已解码的单方法验证使用.
    DexWorkspace(List<byte[]> files) {
        require(files != null && files.size() <= 64 && files.stream().noneMatch(java.util.Objects::isNull));
        var snapshot = List.copyOf(files);
        candidates = ignored -> snapshot;
        linked = !snapshot.isEmpty();
        indexed = false;
    }

    // 宿主有完整且无重复的工作区索引时仅加载命中条目, 仍由本库检查真实类定义.
    DexWorkspace(Function<String, Optional<byte[]>> index) {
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
        return platformType(owner);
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

    // 显式向上转型固定 Java 重载选择, 禁止用向下强转掩盖未知类型.
    String argument(DexTypedRegisters slots, int slot, String expected) {
        String actual = slots.descriptor(slot);
        String value = slots.read(slot, actual);
        if (actual.equals(expected)) {
            return value;
        }
        require(linked && hierarchy.assignable(actual, expected));
        return "((" + DexTypedMethod.type(expected) + ") " + value + ")";
    }

    // 不跨过同名隐藏字段, 限定符仍然是 DEX 引用的接收者类型.
    DexCode.Field field(DexCode.FieldRef ref, String caller) {
        require(ref != null && !ref.owner().contains("$") && DexTypes.validName(ref.name()));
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

    // 仅接受同一外部类下的匿名 Runnable, 无其他字段, 初始化逻辑或可覆盖方法.
    String action(DexCode.Method constructor, String caller, String descriptor, String expression) {
        String owner = constructor.owner();
        require(owner.startsWith(caller + "$") && owner.substring(caller.length() + 1).matches("[1-9][0-9]*"));
        var type = node(owner).orElseThrow(IllegalArgumentException::new);
        require((type.flags() & ~Modifier.FINAL) == 0 && "java/lang/Object".equals(type.parent())
                && type.interfaces().equals(List.of("java/lang/Runnable")) && type.methods().size() == 2);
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
        }
        return DexCapturedAction.render(owner, init, run, id, descriptor, expression);
    }
}
