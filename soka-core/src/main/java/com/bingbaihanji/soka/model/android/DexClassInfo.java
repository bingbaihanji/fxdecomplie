package com.bingbaihanji.soka.model.android;

import com.bingbaihanji.soka.model.MemberIndexEntry;
import com.bingbaihanji.soka.bytecode.ClassFileMetadata.MemberInfo;

import java.util.List;
import java.util.Objects;
import java.util.stream.IntStream;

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
        String dexEntryName,
        int accessFlags,
        List<Integer> methodAccess,
        List<Integer> fieldAccess) {

    /** 兼容原有构造入口. 缺失访问标志的旧条目仍走 class 分析. */
    public DexClassInfo(String internalName, String fullPath, String simpleName, String superName,
                        List<String> interfaces, List<MemberIndexEntry> methods, List<MemberIndexEntry> fields,
                        String dexEntryName) {
        this(internalName, fullPath, simpleName, superName, interfaces, methods, fields, dexEntryName,
                -1, List.of(), List.of());
    }

    public DexClassInfo {
        Objects.requireNonNull(internalName, "internalName");
        Objects.requireNonNull(fullPath, "fullPath");
        Objects.requireNonNull(simpleName, "simpleName");
        superName = superName == null || superName.isBlank() ? null : superName;
        interfaces = List.copyOf(interfaces == null ? List.of() : interfaces);
        methods = List.copyOf(methods == null ? List.of() : methods);
        fields = List.copyOf(fields == null ? List.of() : fields);
        dexEntryName = Objects.requireNonNullElse(dexEntryName, "");
        methodAccess = List.copyOf(methodAccess);
        fieldAccess = List.copyOf(fieldAccess);
        if (accessFlags != -1 && (methodAccess.size() != methods.size() || fieldAccess.size() != fields.size())) {
            throw new IllegalArgumentException("DEX 成员与访问标志不匹配");
        }
    }

    /** 访问标志使用原始 DEX 值. 只在请求方法信息时组装, 不重复存储成员. */
    public List<MemberInfo> methodSignatures() {
        return signatures(methods, methodAccess);
    }

    /** 与原始 DEX 字段顺序一致. */
    public List<MemberInfo> fieldSignatures() {
        return signatures(fields, fieldAccess);
    }

    private static List<MemberInfo> signatures(List<MemberIndexEntry> members, List<Integer> access) {
        return IntStream.range(0, members.size()).mapToObj(i -> new MemberInfo(access.isEmpty() ? 0 : access.get(i),
                members.get(i).name(), members.get(i).descriptor())).toList();
    }
}
