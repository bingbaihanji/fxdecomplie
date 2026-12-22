package com.bingbaihanji.fxdecomplie.model.android;

import com.bingbaihanji.fxdecomplie.model.workspace.MemberIndexEntry;

import java.util.List;
import java.util.Objects;

/**
 * DEX 中一个类的元数据,用于文件树和索引;不保存 class 字节.
 *
 * @author bingbaihanji
 */
public record DexClassInfo(
        String internalName,
        String fullPath,
        String simpleName,
        String superName,
        List<String> interfaces,
        List<MemberIndexEntry> methods,
        List<MemberIndexEntry> fields,
        String dexEntryName) {

    public DexClassInfo {
        Objects.requireNonNull(internalName, "internalName");
        Objects.requireNonNull(fullPath, "fullPath");
        Objects.requireNonNull(simpleName, "simpleName");
        superName = superName == null || superName.isBlank() ? null : superName;
        interfaces = List.copyOf(interfaces == null ? List.of() : interfaces);
        methods = List.copyOf(methods == null ? List.of() : methods);
        fields = List.copyOf(fields == null ? List.of() : fields);
        dexEntryName = Objects.requireNonNullElse(dexEntryName, "");
    }
}
