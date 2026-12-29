package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 请求内的本地定义索引. 缺失也缓存, 但不把库声明或推测的平台父边写入本表. */
final class DexDefinitionIndex {
    private final Function<String, List<byte[]>> candidates;
    final boolean linked;
    private final boolean indexed;
    private final Map<String, Optional<DexCodeReader.Definition>> definitions = new HashMap<>();
    private final Map<String, DexCodeReader.Metadata> metadata = new HashMap<>();
    // 普通声明按两份额度计费, 仍然至多保留 32 份完整成员表. 紧凑接口和小型回调各占一份.
    private int metadataBudget = 64;

    // 匿名方法只继承输入源, 不共享父方法的解析状态和额度.
    DexDefinitionIndex(DexDefinitionIndex parent) {
        candidates = parent.candidates;
        linked = parent.linked;
        indexed = parent.indexed;
    }

    // 文件列表需要全量查重.
    DexDefinitionIndex(List<byte[]> files) {
        require(files != null && files.size() <= 64 && files.stream().noneMatch(java.util.Objects::isNull));
        var snapshot = List.copyOf(files);
        candidates = ignored -> snapshot;
        linked = !snapshot.isEmpty();
        indexed = false;
    }

    // 整类入口已经遍历全部文件并核对唯一性, 复用其读取器而不再次解析同一文件头.
    void remember(String owner, DexCodeReader.Definition definition) {
        require(!indexed && definitions.isEmpty());
        definitions.put(owner, Optional.of(definition));
    }

    // 索引必须返回包含目标定义的真实文件.
    DexDefinitionIndex(Function<String, Optional<byte[]>> index) {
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

    // 仅按需解析成员表. 每个本地定义最多读一次声明, 不重复扫描方法体.
    DexCodeReader.Metadata metadata(String owner) {
        return metadata.computeIfAbsent(owner, name -> {
            require(metadataBudget > 0);
            var def = definition(name).orElseThrow(IllegalArgumentException::new);
            var result = def.reader().metadata(def.entry());
            int cost = compactInterface(result.node()) || compactCallback(result.node()) ? 1 : 2;
            require(metadataBudget >= cost);
            metadataBudget -= cost;
            return result;
        });
    }

    // 检查的是完整解码后的声明. 不剪掉父接口, 不截断重载列表, 也不跳过层级图的独立预算.
    private static boolean compactInterface(DexHierarchy.Node node) {
        if (!Modifier.isInterface(node.flags()) || !node.fields().isEmpty()
                || node.interfaces().size() > 4 || node.methods().size() > 16) {
            return false;
        }
        int length = 0;
        for (var method : node.methods()) {
            length += method.name().length() + method.descriptor().length();
        }
        return length <= 4096;
    }

    // 无状态或少量捕获的单方法回调按实际成员表大小计费. 此处不代替创建点和捕获语义校验.
    static boolean compactCallback(DexHierarchy.Node node) {
        if ((node.flags() & ~Modifier.FINAL) != 0 || !"java/lang/Object".equals(node.parent())
                || node.interfaces().size() != 1 || node.fields().size() > 4 || node.methods().size() != 2) {
            return false;
        }
        int size = node.interfaces().getFirst().length();
        for (var field : node.fields()) {
            if (field.flags() != (Modifier.FINAL | AccessFlags.ACC_SYNTHETIC)) {
                return false;
            }
            size += field.name().length() + field.descriptor().length();
        }
        int constructors = 0;
        for (var method : node.methods()) {
            if (method.name().equals("<init>")) {
                constructors++;
            } else if (method.accessFlags() != Modifier.PUBLIC) {
                return false;
            }
            size += method.name().length() + method.descriptor().length();
        }
        return constructors == 1 && size <= 4096;
    }

    // 标记名不是合法的 Java 类型名, 必须独立核验空类结构, 不加入普通定义表.
    void verifyMarker(String marker) {
        boolean found = false;
        for (byte[] bytes : candidates.apply(marker)) {
            require(!Thread.currentThread().isInterrupted());
            var candidate = DexCodeReader.locate(bytes, marker);
            if (candidate.isPresent()) {
                require(!found && candidate.get().isEmptyD8Marker());
                found = true;
            }
        }
        require(found);
    }
}
