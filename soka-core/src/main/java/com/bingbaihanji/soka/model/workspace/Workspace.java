package com.bingbaihanji.soka.model.workspace;

import com.bingbaihanji.soka.model.android.ApkInfo;
import com.bingbaihanji.soka.model.android.DexClassInfo;
import com.bingbaihanji.soka.model.android.DexInfo;
import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.api.util.ClassNameUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 工作区数据模型表示一个已打开的JAR/ZIP/目录,包含工作区身份 元数据和文件树,
 * 并委托 {@link WorkspaceIndexState} 管理索引状态、{@link WorkspaceResources} 管理资源生命周期
 *
 * @author bingbaihanji
 * @date 2026-06-17
 */
public class Workspace implements AutoCloseable {

    /** 工作区显示名称(如 demo.jar) */
    private final String name;

    /** 源文件或目录 */
    private final File sourceFile;

    /** 文件树根节点 */
    private final FileTreeModel treeRoot;

    /** 是否为归档文件(JAR/ZIP) */
    private final boolean isArchive;

    private static final Logger log = LoggerFactory.getLogger(Workspace.class);

    /** 工作区输入类型 */
    private final WorkspaceKind kind;

    /** APK 摘要信息 */
    private final Optional<ApkInfo> androidInfo;

    /** DEX 类元数据,用于 APK/DEX 索引;普通工作区为空 */
    private final List<DexClassInfo> androidClasses;

    /** 工作区加载时的内容指纹,用于反编译缓存键 */
    private final String contentStamp;

    /** 工作区索引状态(索引本体 异步构建结果 构建启动标记) */
    private final WorkspaceIndexState indexState;

    /** 工作区级资源生命周期(注册与关闭) */
    private final WorkspaceResources resources;

    // 与路径相等性无关的依赖代次, 不反向引用工作区或索引.
    private volatile Object dependencyRevision = new Object();

    /** 工作区是否已关闭 */
    private volatile boolean closed;

    /** 轻量路径索引,只保存文件树节点引用,不读取 class 字节 */
    private volatile Map<String, FileTreeNode> nodesByFullPath;

    /**
     * 构造工作区
     *
     * @param name       显示名称
     * @param sourceFile 源文件
     * @param treeRoot   文件树根节点
     * @param isArchive  是否为归档文件
     */
    public Workspace(String name, File sourceFile, FileTreeModel treeRoot, boolean isArchive) {
        this(name, sourceFile, treeRoot, isArchive, WorkspaceIndex.EMPTY, "",
                isArchive ? WorkspaceKind.ARCHIVE : WorkspaceKind.DIRECTORY, null, List.of());
    }

    public Workspace(String name, File sourceFile, FileTreeModel treeRoot,
                     boolean isArchive, WorkspaceIndex index) {
        this(name, sourceFile, treeRoot, isArchive, index, "",
                isArchive ? WorkspaceKind.ARCHIVE : WorkspaceKind.DIRECTORY, null, List.of());
    }

    public Workspace(String name, File sourceFile, FileTreeModel treeRoot,
                     boolean isArchive, WorkspaceIndex index, String contentStamp) {
        this(name, sourceFile, treeRoot, isArchive, index, contentStamp,
                isArchive ? WorkspaceKind.ARCHIVE : WorkspaceKind.DIRECTORY, null, List.of());
    }

    public Workspace(String name, File sourceFile, FileTreeModel treeRoot,
                     boolean isArchive, WorkspaceIndex index, String contentStamp,
                     WorkspaceKind kind, ApkInfo androidInfo, List<DexClassInfo> androidClasses) {
        this.name = Objects.requireNonNull(name, "name");
        this.sourceFile = Objects.requireNonNull(sourceFile, "sourceFile");
        this.treeRoot = Objects.requireNonNull(treeRoot, "treeRoot");
        this.isArchive = isArchive;
        this.kind = kind == null
                ? (isArchive ? WorkspaceKind.ARCHIVE : WorkspaceKind.DIRECTORY)
                : kind;
        this.androidInfo = Optional.ofNullable(androidInfo);
        this.androidClasses = List.copyOf(androidClasses == null ? List.of() : androidClasses);
        this.contentStamp = contentStamp == null || contentStamp.isBlank()
                ? sourceFile.lastModified() + "_" + (sourceFile.isFile() ? sourceFile.length() : 0L)
                : contentStamp;
        this.indexState = new WorkspaceIndexState(index);
        this.resources = new WorkspaceResources();
    }

    private static Map<String, FileTreeNode> buildPathIndex(FileTreeModel root) {
        if (root == null) {
            return Map.of();
        }
        Map<String, FileTreeNode> result = new LinkedHashMap<>();
        ArrayDeque<FileTreeModel> queue = new ArrayDeque<>();
        queue.add(root);
        while (!queue.isEmpty()) {
            FileTreeModel item = queue.removeFirst();
            FileTreeNode node = item.getValue();
            if (node != null && node.getFullPath() != null && !node.getFullPath().isBlank()) {
                String fullPath = node.getFullPath().replace('\\', '/');
                result.putIfAbsent(fullPath, node);
                if (node.isClassFile()) {
                    for (String candidate : ClassNameUtil.classFilePathCandidates(fullPath)) {
                        result.putIfAbsent(candidate, node);
                    }
                    int nestedSourceIndex = fullPath.lastIndexOf(':');
                    if (nestedSourceIndex >= 0 && nestedSourceIndex + 1 < fullPath.length()) {
                        String nestedClassPath = fullPath.substring(nestedSourceIndex + 1);
                        result.putIfAbsent(nestedClassPath, node);
                        for (String candidate : ClassNameUtil.classFilePathCandidates(nestedClassPath)) {
                            result.putIfAbsent(candidate, node);
                        }
                    }
                    String stripped = ClassNameUtil.stripContainerClassPrefix(fullPath);
                    if (!stripped.isBlank()) {
                        result.putIfAbsent(stripped + ".class", node);
                    }
                }
            }
            queue.addAll(item.getChildren());
        }
        return Collections.unmodifiableMap(result);
    }

    /** @return 显示名称 */
    public String getName() {
        return name;
    }

    /** @return 源文件 */
    public File getSourceFile() {
        return sourceFile;
    }

    /** @return 文件树根节点 */
    public FileTreeModel getTreeRoot() {
        return treeRoot;
    }

    /** @return 是否为归档文件 */
    public boolean isArchive() {
        return isArchive;
    }

    /** @return 工作区输入类型 */
    public WorkspaceKind kind() {
        return kind;
    }

    /** @return APK 摘要信息;非 APK 工作区为空 */
    public Optional<ApkInfo> androidInfo() {
        return androidInfo;
    }

    /** @return DEX 类元数据;普通工作区为空 */
    public List<DexClassInfo> androidClasses() {
        return androidClasses;
    }

    private List<DexInfo> dexInfos = List.of();
    private volatile Supplier<List<String>> conversionWarnings = List::of;

    private volatile SmaliReader smaliReader;
    private volatile Function<String, DexDecompiler.Input> dexInputs;
    // 有文件被跳过或存在重复定义时不允许用残缺的集合做闭世界推断.
    private volatile boolean completeDexIndex;

    /** 是否具有完整且无重复的 DEX 声明集合. */
    public boolean completeDexIndex() {
        return !closed && completeDexIndex;
    }

    /** Android 工作区的原始指令读取入口. */
    @FunctionalInterface
    public interface SmaliReader {
        /** 按内部名读取指定类的 Smali. */
        String read(String internalName) throws IOException;
    }

    /** 在工作区发布前绑定只读 DEX 摘要与运行期转换诊断. */
    public void bindDexInfo(List<DexInfo> infos, Supplier<List<String>> warnings, SmaliReader reader,
                            Function<String, DexDecompiler.Input> inputs) {
        bindDexInfo(infos, warnings, reader, inputs, true);
    }

    /** 加载器显式传递归档限额和解析失败造成的不完整状态. */
    public void bindDexInfo(List<DexInfo> infos, Supplier<List<String>> warnings, SmaliReader reader,
                            Function<String, DexDecompiler.Input> inputs, boolean complete) {
        dexInfos = List.copyOf(infos);
        completeDexIndex = complete && !infos.isEmpty()
                && infos.stream().mapToLong(DexInfo::classCount).sum() == androidClasses.size()
                && androidInfo.map(info -> info.duplicateClasses().isEmpty()).orElse(true);
        conversionWarnings = Objects.requireNonNull(warnings);
        smaliReader = Objects.requireNonNull(reader);
        dexInputs = Objects.requireNonNull(inputs);
        // Android 索引仅引用同一批 DEX 节点, 构建完成不换代. 替换原始输入才改变依赖.
        dependencyRevision = new Object();
    }

    /** 使用与类树相同的 MultiDex 去重顺序定位 DEX, 不触发 class 转换. */
    public Optional<DexDecompiler.Input> dexInput(String path) {
        var inputs = dexInputs;
        return closed || inputs == null ? Optional.empty()
                : Optional.ofNullable(inputs.apply(ClassNameUtil.normalizeInternalName(path)));
    }

    /** 只提供原始 DEX 的反汇编, 不以 JVM 指令替代. */
    public String readSmali(String internalName) throws IOException {
        SmaliReader reader = smaliReader;
        if (closed || reader == null) {
            throw new IOException("工作区无可用的 DEX");
        }
        return reader.read(internalName);
    }

    public List<DexInfo> dexInfos() {
        return dexInfos;
    }

    public List<String> conversionWarnings() {
        return List.copyOf(conversionWarnings.get());
    }

    /** 注册工作区级资源,关闭工作区时在节点 cleanup 之后关闭. */
    public void registerCloseable(AutoCloseable closeable) {
        resources.register(closeable);
    }

    public String getContentStamp() {
        return contentStamp;
    }

    /** @return 工作区索引 */
    public WorkspaceIndex getIndex() {
        return indexState.index();
    }

    /** 更新工作区索引(用于异步构建完成后替换) */
    public void setIndex(WorkspaceIndex index) {
        indexState.setIndex(index);
    }

    /** 同一工作区、同一依赖视图的身份标记. 不用于磁盘持久化. */
    public Object dependencyRevision() {
        return dependencyRevision;
    }

    /** @return 工作区是否已关闭 */
    public boolean isClosed() {
        return closed;
    }

    public CompletableFuture<WorkspaceIndex> getIndexFuture() {
        return indexState.future();
    }

    public boolean isIndexReady() {
        return indexState.isReady();
    }

    public boolean isIndexBuildStarted() {
        return indexState.isBuildStarted();
    }

    public boolean markIndexBuildStarted() {
        return indexState.markBuildStarted();
    }

    /**
     * 按完整路径定位文件树节点该索引只遍历树结构,不读取文件内容,
     * 用于反编译器依赖解析和 UI 导航,避免每次查找都扫描整棵树
     */
    public FileTreeNode findNodeByPath(String fullPath) {
        if (fullPath == null || fullPath.isBlank()) {
            return null;
        }
        Map<String, FileTreeNode> index = pathIndex();
        String normalized = fullPath.replace('\\', '/');
        FileTreeNode exact = index.get(normalized);
        if (exact != null) {
            return exact;
        }
        for (String candidate : ClassNameUtil.classFilePathCandidates(normalized)) {
            FileTreeNode match = index.get(candidate);
            if (match != null) {
                return match;
            }
        }
        return null;
    }

    private Map<String, FileTreeNode> pathIndex() {
        Map<String, FileTreeNode> current = nodesByFullPath;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (nodesByFullPath == null) {
                nodesByFullPath = buildPathIndex(treeRoot);
            }
            return nodesByFullPath;
        }
    }

    /** 标记异步索引构建失败 */
    public void failIndex(Throwable error) {
        indexState.fail(error);
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            smaliReader = null;
            dexInputs = null;
            conversionWarnings = List::of;
        }
        indexState.cancel();
        if (treeRoot != null) {
            ArrayDeque<FileTreeModel> queue = new ArrayDeque<>();
            queue.add(treeRoot);
            while (!queue.isEmpty()) {
                FileTreeModel item = queue.removeFirst();
                FileTreeNode node = item.getValue();
                if (node != null) {
                    try {
                        node.close();
                    } catch (RuntimeException e) {
                        log.warn("关闭工作区节点失败: {}", node.getFullPath(), e);
                    }
                }
                queue.addAll(item.getChildren());
            }
        }
        resources.closeAll();
    }

    /**
     * 基于 sourceFile 比较工作区实例
     * <p>
     * <b>设计意图</b>:同一源文件的多个 Workspace 实例在集合中视为相等,
     * 仅在 {@link #hashCode()} 和 {@link #equals(Object)} 中使用 sourceFile
     * 此设计基于"一个源头文件 = 一个工作区"的语义约定
     * </p>
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Workspace other)) {
            return false;
        }
        return Objects.equals(sourceFile, other.sourceFile);
    }

    @Override
    public int hashCode() {
        return Objects.hash(sourceFile);
    }

    @Override
    public String toString() {
        return "Workspace{name='" + name + "', source=" + sourceFile + "}";
    }
}
