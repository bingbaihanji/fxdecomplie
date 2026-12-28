package com.bingbaihanji.soka.rename;

import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.constants.RenameTypes;
import com.bingbaihanji.soka.decompiler.BdecDecompiler;
import com.bingbaihanji.soka.model.workspace.CodeMetadata;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 重命名服务门面:校验 持久化 查询和应用重命名映射
 *
 * <p>具体实现按职责拆分在 {@link RenameStore}、{@link RenameRepository}、
 * {@link RenameNameResolver}、{@link RenameEntryMatcher}、{@link JavaSourceScanner}、
 * {@link RenameSourceApplier}、{@link RenameTargetResolver}、{@link RenameMappingCodec} 中</p>
 *
 * @author bingbaihanji
 * @date 2026-07-03
 */
public final class RenameService {

    // ---- 重命名类型常量 ----
    public static final String TYPE_CLASS = RenameTypes.CLASS;

    public static final String TYPE_METHOD = RenameTypes.METHOD;

    public static final String TYPE_FIELD = RenameTypes.FIELD;

    public static final String TYPE_PARAM = RenameTypes.PARAM;

    public static final String TYPE_IDENTIFIER = RenameTypes.IDENTIFIER;

    private RenameService() {
        throw new AssertionError("utility class");
    }

    public static void setRootDir(Path dir) {
        RenameStore.setRootDir(dir);
    }

    /**
     * 释放指定工作区占用的内存缓存与锁条目
     * <p>
     * 三个静态缓存均以 workspaceHash 为键,条目生命周期应与工作区一致
     * 工作区关闭时调用本方法,避免长会话中缓存随打开过的工作区数量单调增长
     *
     * @param workspaceHash 工作区 hash (与 load/save 使用的键一致)
     */
    public static void cleanupWorkspace(String workspaceHash) {
        RenameRepository.cleanupWorkspace(workspaceHash);
    }

    /** 校验 Java 标识符合法性 */
    public static boolean isValidName(String name) {
        return RenameNameResolver.isValidName(name);
    }

    /** 保存重命名 */
    public static boolean save(String workspaceHash, RenameEntry entry) {
        if (entry == null || workspaceHash == null || workspaceHash.isBlank()) {
            return false;
        }
        return saveAll(workspaceHash, List.of(entry)) == 1;
    }

    /** 批量保存重命名,单次加锁和落盘,避免批量反混淆时丢写或重复 I/O */
    public static int saveAll(String workspaceHash, List<RenameEntry> entries) {
        return saveAll(workspaceHash, entries, false);
    }

    /**
     * 批量保存重命名
     *
     * @param skipExisting 若为 true,已有 sameKey 条目保留不覆盖(用于反混淆等自动批量场景,
     *                     保护用户手动重命名不被反混淆建议覆盖)
     */
    public static int saveAll(String workspaceHash, List<RenameEntry> entries,
                              boolean skipExisting) {
        if (workspaceHash == null || workspaceHash.isBlank() || entries == null || entries.isEmpty()) {
            return 0;
        }
        return RenameRepository.saveAll(workspaceHash, entries, skipExisting);
    }

    /**
     * 加载工作区全部重命名条目
     *
     * <p>优先从内存缓存返回(避免滚动文件树时高频触发磁盘 I/O 导致卡顿),
     * 缓存未命中时才读取磁盘文件</p>
     */
    public static List<RenameEntry> loadAll(String workspaceHash) {
        return RenameRepository.loadAll(workspaceHash);
    }

    /** 根据旧名称查找重命名 */
    public static String findNewName(String workspaceHash, String className, String oldName) {
        return RenameNameResolver.findNewName(className, oldName,
                RenameRepository.loadAll(workspaceHash));
    }

    /** 删除重命名 */
    public static void delete(String workspaceHash, RenameEntry entry) {
        if (entry == null || workspaceHash == null || workspaceHash.isBlank()) {
            return;
        }
        RenameRepository.delete(workspaceHash, entry);
    }

    /** 恢复最近一次保存前快照 */
    public static boolean restoreLatestBackup(String workspaceHash) {
        if (workspaceHash == null || workspaceHash.isBlank()) {
            return false;
        }
        return RenameRepository.restoreLatestBackup(workspaceHash);
    }

    /**
     * 将已保存的重命名应用到源码文本
     *
     * @param sourceCode 原始反编译源码
     * @param wsHash     工作区哈希
     * @param className  类内部名
     * @return 替换后的源码
     */
    public static String applyRenames(String sourceCode, String wsHash, String className) {
        return applyRenames(sourceCode, wsHash, className, null);
    }

    /** 仅对实际使用 bdec 的源码转换匹配名称, 不修改存储键和字节码元数据. */
    public static String applyRenames(String sourceCode, String wsHash, String className,
                                      DecompilerTypeEnum engine) {
        if (sourceCode == null || wsHash == null || wsHash.isBlank()) {
            return sourceCode;
        }
        return applySourceRenames(sourceCode, RenameRepository.loadAll(wsHash), className, engine);
    }

    private static String applySourceRenames(String source, List<RenameEntry> entries, String className,
                                             DecompilerTypeEnum engine) {
        if (entries.isEmpty()) {
            return source;
        }
        String currentClass = RenameNameResolver.normalizeInternalName(className);
        if (DecompilerTypeEnum.BDEC.equals(engine)) {
            currentClass = BdecDecompiler.sourceInternalName(currentClass);
            entries = entries.stream().map(RenameService::bdecSourceEntry).toList();
        }
        return RenameSourceApplier.applyRenames(source, entries, currentClass);
    }

    private static RenameEntry bdecSourceEntry(RenameEntry entry) {
        String owner = BdecDecompiler.sourceInternalName(entry.className());
        if (owner.equals(entry.className())) {
            return entry;
        }
        // 单次重命名可能已携带可见名, 只转换以原始类名为键的条目.
        String oldName = entry.oldName();
        if (TYPE_CLASS.equals(entry.type()) && oldName.equals(RenameNameResolver.visibleClassLeaf(entry.className()))) {
            oldName = RenameNameResolver.simpleClassName(owner);
        }
        return new RenameEntry(entry.type(), owner, oldName, entry.newName(), entry.desc());
    }

    /**
     * 将重命名映射应用到代码元数据的引用目标类名
     *
     * <p>保留引用的行号和列位置不变,仅将 targetClass 中的旧类名替换为新类名
     * 用于在 {@link #applyRenames(String, String, String)} 修改源码后,
     * 同步更新 Ctrl+Click 导航的引用目标 </p>
     *
     * @param metadata 原始代码元数据(可能包含字节码泛型增强的引用)
     * @param wsHash   工作区哈希(用于加载重命名条目)
     * @return 应用重命名后的新元数据
     */
    public static CodeMetadata applyRenamesToMetadata(CodeMetadata metadata, String wsHash) {
        if (metadata == null || metadata.isEmpty() || wsHash == null || wsHash.isBlank()) {
            return metadata;
        }
        List<RenameEntry> entries = RenameRepository.loadAll(wsHash);
        if (entries.isEmpty()) {
            return metadata;
        }
        return RenameSourceApplier.applyRenamesToMetadata(entries, metadata);
    }

    /** 返回应用类重命名后的 .java 导出路径 */
    public static String renamedJavaPath(String classPath, String workspaceHash) {
        String internalName = RenameNameResolver.normalizeInternalName(classPath);
        String renamed = renamedInternalName(internalName, workspaceHash);
        return renamed + ".java";
    }

    /** 返回应用类重命名后的内部名 */
    public static String renamedInternalName(String className, String workspaceHash) {
        String internalName = RenameNameResolver.normalizeInternalName(className);
        if (internalName.isBlank() || workspaceHash == null || workspaceHash.isBlank()) {
            return internalName;
        }
        List<RenameEntry> entries = RenameRepository.loadAll(workspaceHash);
        return RenameNameResolver.renamedInternalName(internalName, entries);
    }

    /** 将显示出来的反混淆类名反查回真实 class 内部名 */
    public static String originalInternalName(String className, String workspaceHash) {
        String internalName = RenameNameResolver.normalizeInternalName(className);
        if (internalName.isBlank() || workspaceHash == null || workspaceHash.isBlank()) {
            return internalName;
        }
        List<String> candidates = RenameNameResolver.originalInternalNameCandidates(
                internalName, RenameRepository.originalClassNameCandidatesByDisplay(workspaceHash));
        if (!candidates.isEmpty()) {
            return candidates.getFirst();
        }
        return internalName;
    }

    public static Map<String, String> originalClassNamesByDisplay(String workspaceHash) {
        if (workspaceHash == null || workspaceHash.isBlank()) {
            return Map.of();
        }
        Map<String, List<String>> candidates =
                RenameRepository.originalClassNameCandidatesByDisplay(workspaceHash);
        return RenameNameResolver.firstOriginalNamesByDisplay(candidates);
    }

    /** 返回显示类名可能对应的真实 class 内部名,短名冲突时保留所有候选 */
    public static List<String> originalInternalNameCandidates(String className, String workspaceHash) {
        String internalName = RenameNameResolver.normalizeInternalName(className);
        if (internalName.isBlank() || workspaceHash == null || workspaceHash.isBlank()) {
            return List.of();
        }
        return RenameNameResolver.originalInternalNameCandidates(
                internalName, RenameRepository.originalClassNameCandidatesByDisplay(workspaceHash));
    }

    /** 返回编辑器标题使用的类短名 */
    public static String displayClassName(String classPath, String workspaceHash) {
        String renamed = renamedInternalName(classPath, workspaceHash);
        String simple = RenameNameResolver.simpleClassName(renamed);
        int dollar = simple.lastIndexOf('$');
        return dollar >= 0 ? simple.substring(dollar + 1) : simple;
    }

    /** 解析光标处符号对应的重命名目标 */
    public static Optional<RenameTarget> resolveTarget(String sourceCode, int offset,
                                                       String classInternalName, byte[] classBytes,
                                                       WorkspaceIndex index) {
        return resolveTarget(sourceCode, offset, classInternalName, classBytes, index, null);
    }

    /** 解析光标处符号对应的重命名目标,识别已保存别名 */
    public static Optional<RenameTarget> resolveTarget(String sourceCode, int offset,
                                                       String classInternalName, byte[] classBytes,
                                                       WorkspaceIndex index, String workspaceHash) {
        return RenameTargetResolver.resolveTarget(sourceCode, offset, classInternalName,
                classBytes, index, workspaceHash);
    }

    /** 对当前已显示的别名源码做一次直接替换 */
    public static String applySingleRename(String sourceCode, RenameEntry entry, String className) {
        if (sourceCode == null || entry == null) {
            return sourceCode;
        }
        String currentClass = RenameNameResolver.normalizeInternalName(className);
        List<RenameEntry> entries = List.of(RenameRepository.normalize(entry));
        return RenameSourceApplier.applyRenames(sourceCode, entries, currentClass);
    }

    /** 对当前已显示的别名源码做一次直接替换,并使用已保存映射辅助方法作用域匹配 */
    public static String applySingleRename(String sourceCode, RenameEntry entry,
                                           String className, String workspaceHash) {
        return applySingleRename(sourceCode, entry, className, workspaceHash, null);
    }

    /** 在当前引擎的可见名称空间内刷新已打开的源码. */
    public static String applySingleRename(String sourceCode, RenameEntry entry, String className,
                                           String workspaceHash, DecompilerTypeEnum engine) {
        if (sourceCode == null || entry == null) {
            return sourceCode;
        }
        List<RenameEntry> entries = new ArrayList<>(RenameRepository.loadAll(workspaceHash));
        entries.add(RenameRepository.normalize(entry));
        return applySourceRenames(sourceCode, entries, className, engine);
    }

    /** 按 Java 标识符边界强制替换源码中的可见名称,跳过注释和字符串 */
    public static String replaceVisibleIdentifier(String sourceCode, String oldName, String newName) {
        if (sourceCode == null || oldName == null || oldName.isBlank()
                || newName == null || newName.isBlank() || oldName.equals(newName)) {
            return sourceCode;
        }
        return RenameSourceApplier.replaceVisibleIdentifiers(sourceCode, List.of(new RenameEntry(
                TYPE_IDENTIFIER, "", oldName, newName, "")));
    }

    /** 只替换源码中的 class/interface/enum/record 声明名,跳过注释和字符串 */
    public static String replaceVisibleClassDeclaration(String sourceCode, String oldName, String newName) {
        if (sourceCode == null || oldName == null || oldName.isBlank()
                || newName == null || newName.isBlank() || oldName.equals(newName)) {
            return sourceCode;
        }
        return RenameSourceApplier.replaceDeclaredClassName(sourceCode, oldName, newName);
    }

    /** 返回源码 offset 处的 Java 标识符 offset 位于标识符末尾后一位时也能识别 */
    public static String identifierAt(String sourceCode, int offset) {
        return JavaSourceScanner.identifierAt(sourceCode, offset);
    }

    /** 导出为 Simple 格式 */
    public static String exportSimple(String workspaceHash) {
        return RenameMappingCodec.exportSimple(RenameRepository.loadAll(workspaceHash));
    }

    /** 解析 ProGuard/R8 mapping.txt,方向转换为当前工具使用的 混淆名 -> 新名 */
    public static List<RenameEntry> parseProGuardMapping(String text) {
        return RenameMappingCodec.parseProGuardMapping(text);
    }

    /** 导出为 ProGuard/R8 mapping.txt 方向:新名 -> 混淆名 */
    public static String exportProGuard(String workspaceHash) {
        return RenameMappingCodec.exportProGuard(RenameRepository.loadAll(workspaceHash));
    }

    static int descriptorParamCount(String descriptor) {
        return RenameMappingCodec.descriptorParamCount(descriptor);
    }

    /**
     * 重命名目标:封装光标处的符号解析结果
     *
     * @param entry       对应的 RenameEntry
     * @param kind        重命名类型(class/method/field/param/identifier)
     * @param currentName 当前显示名称
     */
    public record RenameTarget(RenameEntry entry, String kind, String currentName) {

        public RenameTarget {
            Objects.requireNonNull(entry, "entry");
            kind = kind == null || kind.isBlank() ? entry.type() : kind;
            currentName = currentName == null || currentName.isBlank()
                    ? entry.oldName() : currentName;
        }

        public RenameTarget(RenameEntry entry, String kind) {
            this(entry, kind, entry == null ? "" : entry.oldName());
        }
    }
}
