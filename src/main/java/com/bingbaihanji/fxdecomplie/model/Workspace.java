package com.bingbaihanji.fxdecomplie.model;

import com.bingbaihanji.fxdecomplie.model.android.ApkInfo;
import com.bingbaihanji.fxdecomplie.model.android.DexClassInfo;
import com.bingbaihanji.fxdecomplie.util.jvm.ClassNameUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 工作区数据模型表示一个已打开的JAR/ZIP/目录,包含名称 源文件 树根节点和是否为归档文件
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

    /** 工作区级可关闭资源;在节点 cleanup 之后关闭 */
    private final List<AutoCloseable> closeables = new CopyOnWriteArrayList<>();

    /** 工作区加载时的内容指纹,用于反编译缓存键 */
    private final String contentStamp;

    /** 完整索引是否已经被显式请求构建 */
    private final AtomicBoolean indexBuildStarted = new AtomicBoolean();

    /** 工作区是否已关闭 */
    private volatile boolean closed;

    /** 工作区索引,用于全局搜索 字节码搜索和后续分析 */
    private volatile WorkspaceIndex index;

    /** 异步索引构建结果,供 UI 等待,避免在 JavaFX 线程兜底同步构建 */
    private volatile CompletableFuture<WorkspaceIndex> indexFuture = new CompletableFuture<>();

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
        this.index = index == null ? WorkspaceIndex.EMPTY : index;
        if (this.index != WorkspaceIndex.EMPTY) {
            indexFuture.complete(this.index);
        }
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

    /** 注册工作区级资源,关闭工作区时在节点 cleanup 之后关闭. */
    public void registerCloseable(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        synchronized (this) {
            if (!closed) {
                closeables.add(closeable);
                return;
            }
        }
        try {
            closeable.close();
        } catch (Exception e) {
            log.warn("关闭已关闭工作区的资源失败: {}", closeable.getClass().getName(), e);
        }
    }

    public String getContentStamp() {
        return contentStamp;
    }

    /** @return 工作区索引 */
    public WorkspaceIndex getIndex() {
        return index;
    }

    /** 更新工作区索引(用于异步构建完成后替换) */
    public synchronized void setIndex(WorkspaceIndex index) {
        WorkspaceIndex next = index == null ? WorkspaceIndex.EMPTY : index;
        this.index = next;
        if (next != WorkspaceIndex.EMPTY) {
            if (indexFuture.isDone()) {
                indexFuture = CompletableFuture.completedFuture(next);
            } else {
                indexFuture.complete(next);
            }
            indexBuildStarted.set(false);
        }
    }

    /** @return 工作区是否已关闭 */
    public boolean isClosed() {
        return closed;
    }

    public CompletableFuture<WorkspaceIndex> getIndexFuture() {
        return indexFuture;
    }

    public boolean isIndexReady() {
        return index != WorkspaceIndex.EMPTY;
    }

    public boolean isIndexBuildStarted() {
        return indexBuildStarted.get();
    }

    public synchronized boolean markIndexBuildStarted() {
        if (index != WorkspaceIndex.EMPTY || indexBuildStarted.get()) {
            return false;
        }
        if (indexFuture.isDone()) {
            indexFuture = new CompletableFuture<>();
        }
        return indexBuildStarted.compareAndSet(false, true);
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
    public synchronized void failIndex(Throwable error) {
        if (!indexFuture.isDone()) {
            indexFuture.completeExceptionally(error);
        }
        indexBuildStarted.set(false);
    }

    @Override
    public void close() {
        List<AutoCloseable> toClose;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            indexFuture.cancel(true);
            toClose = new ArrayList<>(closeables);
            closeables.clear();
        }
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
        for (AutoCloseable closeable : toClose) {
            try {
                closeable.close();
            } catch (Exception e) {
                log.warn("关闭工作区资源失败: {} ({})", sourceFile.getAbsolutePath(),
                        closeable.getClass().getName(), e);
            }
        }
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
