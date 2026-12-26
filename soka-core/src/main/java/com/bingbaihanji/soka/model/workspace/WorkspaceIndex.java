package com.bingbaihanji.soka.model.workspace;

import com.bingbaihanji.soka.api.util.ClassNameUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作区全局索引:仅承载不可变数据与查询,构建逻辑见
 * {@code com.bingbaihanji.soka.service.index.WorkspaceIndexBuilder}
 *
 * @author bingbaihanji
 * @date 2026-06-18
 */
public final class WorkspaceIndex {

    /** 空占位索引,用于 Workspace 异步索引构建完成前的过渡期 */
    public static final WorkspaceIndex EMPTY = new WorkspaceIndex(
            List.of(), List.of(), Map.of());

    private final List<ClassIndexEntry> classes;

    private final List<ResourceIndexEntry> resources;

    private final Map<String, ClassIndexEntry> classesByInternalName;

    private volatile Map<String, byte[]> resourceBytesByPathCache;

    private volatile Map<String, List<String>> subclassesByParentCache;

    private volatile Map<String, List<ClassIndexEntry>> classesByPackage;

    /** 按包延迟建立只读视图, 避免每次点击都为整个 APK 创建编译器文件对象. */
    public Map<String, List<ClassIndexEntry>> classesByPackage() {
        var cached = classesByPackage;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (classesByPackage == null) {
                Map<String, List<ClassIndexEntry>> packages = new LinkedHashMap<>();
                for (var entry : classes) {
                    String name = entry.internalName();
                    if (name == null || name.isBlank() || findClass(name) != entry) {
                        continue;
                    }
                    String pkg = name.substring(0, Math.max(0, name.lastIndexOf('/'))).replace('/', '.');
                    packages.computeIfAbsent(pkg, ignored -> new ArrayList<>()).add(entry);
                }
                packages.replaceAll((name, entries) -> List.copyOf(entries));
                classesByPackage = Collections.unmodifiableMap(packages);
            }
            return classesByPackage;
        }
    }

    private WorkspaceIndex(List<ClassIndexEntry> classes, List<ResourceIndexEntry> resources,
                           Map<String, ClassIndexEntry> classesByInternalName) {
        this.classes = List.copyOf(classes);
        this.resources = List.copyOf(resources);
        this.classesByInternalName = Collections.unmodifiableMap(new LinkedHashMap<>(classesByInternalName));
    }

    /**
     * 从缓存数据构建索引(不读取字节码,不含 ByteLoader)
     *
     * @param classes 缓存的 class 索引条目
     * @return 重建的索引(资源列表为空,需从文件树重新索引)
     */
    public static WorkspaceIndex buildFromCache(List<ClassIndexEntry> classes) {
        Map<String, ClassIndexEntry> classEntries = new LinkedHashMap<>();
        for (ClassIndexEntry entry : classes) {
            putClassEntry(classEntries, entry);
        }
        return new WorkspaceIndex(classes, List.of(), classEntries);
    }

    public static WorkspaceIndex buildFromCache(List<ClassIndexEntry> classes,
                                                List<ResourceIndexEntry> resources) {
        Map<String, ClassIndexEntry> classEntries = new LinkedHashMap<>();
        List<ClassIndexEntry> safeClasses = classes == null ? List.of() : classes;
        for (ClassIndexEntry entry : safeClasses) {
            if (entry != null) {
                putClassEntry(classEntries, entry);
            }
        }
        List<ClassIndexEntry> validClasses = safeClasses.stream()
                .filter(java.util.Objects::nonNull)
                .toList();
        return new WorkspaceIndex(validClasses,
                resources == null ? List.of() : resources, classEntries);
    }

    /**
     * 合并两个索引,返回合并后的新索引(this 的条目在前,other 的条目在后)
     */
    public static WorkspaceIndex merge(WorkspaceIndex a, WorkspaceIndex b) {
        List<ClassIndexEntry> mergedClasses = new ArrayList<>(a.classes());
        mergedClasses.addAll(b.classes());
        List<ResourceIndexEntry> mergedResources = new ArrayList<>(a.resources());
        mergedResources.addAll(b.resources());
        Map<String, ClassIndexEntry> mergedMap = new LinkedHashMap<>(a.classesByInternalName);
        mergedMap.putAll(b.classesByInternalName);
        return new WorkspaceIndex(mergedClasses, mergedResources, mergedMap);
    }

    private static void putClassEntry(Map<String, ClassIndexEntry> classEntries,
                                      ClassIndexEntry entry) {
        putClassEntryAlias(classEntries, entry.internalName(), entry);
        putClassEntryAlias(classEntries, entry.fullPath(), entry);
        putClassEntryAlias(classEntries,
                ClassNameUtil.stripContainerClassPrefix(entry.fullPath()), entry);
    }

    private static void putClassEntryAlias(Map<String, ClassIndexEntry> classEntries,
                                           String className, ClassIndexEntry entry) {
        String normalized = ClassNameUtil.normalizeInternalName(className);
        if (!normalized.isBlank()) {
            classEntries.putIfAbsent(normalized, entry);
            String stripped = ClassNameUtil.stripContainerClassPrefix(normalized);
            if (!stripped.isBlank()) {
                classEntries.putIfAbsent(stripped, entry);
            }
        }
    }

    private static void addSubclass(Map<String, List<String>> map,
                                    String parentName, String childName) {
        if (parentName == null || parentName.isBlank()
                || childName == null || childName.isBlank()
                || parentName.equals(childName)) {
            return;
        }
        List<String> children = map.computeIfAbsent(parentName, key -> new ArrayList<>());
        if (!children.contains(childName)) {
            children.add(childName);
        }
    }

    /** @return 该工作区中所有类的索引条目(不可变列表) */
    public List<ClassIndexEntry> classes() {
        return classes;
    }

    /** @return 该工作区中所有资源的索引条目(不可变列表) */
    public List<ResourceIndexEntry> resources() {
        return resources;
    }

    /**
     * 根据内部名称获取类的字节码数据
     *
     * @param internalName 类的内部名称
     * @return 该类对应的字节码字节数组,若未找到则返回 null
     */
    public byte[] getClassBytes(String internalName) {
        ClassIndexEntry entry = findClass(internalName);
        return entry == null ? null : entry.bytes();
    }

    /**
     * 根据内部名称获取类索引条目,支持容器前缀和 nested jar 前缀剥离后的别名
     *
     * @param internalName 类内部名称或完整 class 路径
     * @return 匹配的类索引条目,未找到返回 null
     */
    public ClassIndexEntry findClass(String internalName) {
        String normalized = ClassNameUtil.normalizeInternalName(internalName);
        ClassIndexEntry entry = classesByInternalName.get(normalized);
        if (entry == null) {
            entry = classesByInternalName.get(ClassNameUtil.stripContainerClassPrefix(normalized));
        }
        return entry;
    }

    /** @return 该工作区中所有类的完整路径列表 */
    public List<String> classPaths() {
        return classes.stream().map(ClassIndexEntry::fullPath).toList();
    }

    /**
     * 延迟懒加载并返回按路径索引的资源字节数据
     * 首次调用时构建缓存,后续调用直接返回不可变缓存
     *
     * @return 资源路径到字节数组的不可变映射
     */
    public Map<String, byte[]> resourceBytesByPath() {
        Map<String, byte[]> cached = resourceBytesByPathCache;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (resourceBytesByPathCache == null) {
                Map<String, byte[]> map = new LinkedHashMap<>();
                for (ResourceIndexEntry resource : resources) {
                    map.put(resource.fullPath(), resource.bytes());
                }
                resourceBytesByPathCache = Collections.unmodifiableMap(map);
            }
            return resourceBytesByPathCache;
        }
    }

    /**
     * 懒构建父类/接口到子类的反向映射,继承视图多次打开时可复用
     *
     * @return parent internal name -> child internal names
     */
    public Map<String, List<String>> subclassesByParent() {
        Map<String, List<String>> cached = subclassesByParentCache;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (subclassesByParentCache == null) {
                Map<String, List<String>> map = new LinkedHashMap<>();
                for (ClassIndexEntry cls : classes) {
                    addSubclass(map, cls.superName(), cls.internalName());
                    for (String itf : cls.interfaces()) {
                        addSubclass(map, itf, cls.internalName());
                    }
                }
                Map<String, List<String>> frozen = new LinkedHashMap<>();
                for (Map.Entry<String, List<String>> entry : map.entrySet()) {
                    frozen.put(entry.getKey(), List.copyOf(entry.getValue()));
                }
                subclassesByParentCache = Collections.unmodifiableMap(frozen);
            }
            return subclassesByParentCache;
        }
    }

    public record BuildProgress(int processed, int total, String phase) {

        public double progress() {
            if (total <= 0) {
                return 1.0;
            }
            return Math.min(1.0, Math.max(0.0, processed / (double) total));
        }
    }
}
