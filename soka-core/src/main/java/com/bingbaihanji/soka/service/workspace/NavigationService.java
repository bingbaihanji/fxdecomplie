package com.bingbaihanji.soka.service.workspace;

import com.bingbaihanji.soka.model.workspace.ClassPathNode;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.PathNode;
import com.bingbaihanji.soka.model.workspace.ResourcePathNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspacePathNode;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.BiConsumer;

/**
 * 基于路径的最小导航服务,支持线性的前进/后退历史记录
 *
 * @author bingbaihanji
 * @date 2026-06-18
 */
public final class NavigationService {

    /** 后退导航历史(LIFO 栈) */
    private final Deque<Location> backStack = new ArrayDeque<>();

    /** 前进导航历史(新导航时清空) */
    private final Deque<Location> forwardStack = new ArrayDeque<>();

    /** 当前活跃的导航路径 */
    private Location currentPath;

    /** 行 0 表示仅打开文件, 不移动该页已有光标. */
    public record Location(PathNode<?> path, int line, int column) { }

    /** 返回当前历史条目. */
    public synchronized Location currentLocation() {
        return currentPath;
    }

    /** 仅在目标定位成功时记录跳转, 同文件的不同位置也是独立条目. */
    public synchronized void recordJump(Workspace workspace, FileTreeNode from, int line, int column,
                                        FileTreeNode to, int targetLine, int targetColumn) {
        if (workspace == null || workspace.isClosed() || from == null || to == null) {
            return;
        }
        backStack.push(new Location(classPath(workspace, from), line, column));
        if (backStack.size() > 100) {
            backStack.removeLast();
        }
        forwardStack.clear();
        currentPath = new Location(classPath(workspace, to), targetLine, targetColumn);
    }

    /** 释放两侧历史中的工作区和文件节点. */
    public synchronized void clear() {
        backStack.clear();
        forwardStack.clear();
        currentPath = null;
    }

    /** @return 包装工作区和类文件的路径节点链,用于导航跟踪 */
    public PathNode<?> classPath(Workspace workspace, FileTreeNode node) {
        return new ClassPathNode(new WorkspacePathNode(workspace), node);
    }

    /** @return 包装工作区和资源文件的路径节点链,用于导航跟踪 */
    public PathNode<?> resourcePath(Workspace workspace, FileTreeNode node) {
        return new ResourcePathNode(new WorkspacePathNode(workspace), node);
    }

    /**
     * 导航到路径节点,记录当前在历史中的位置
     *
     * @param path          目标路径节点
     * @param workspace     当前工作区
     * @param codeTabTarget   代码标签页容器
     * @param classOpener   打开类文件的回调
     * @param resourceOpener 打开资源文件的回调
     */
    public synchronized <T> void openPath(PathNode<?> path, Workspace workspace, T codeTabTarget,
                                          BiConsumer<FileTreeNode, T> classOpener,
                                          BiConsumer<FileTreeNode, T> resourceOpener) {
        openPath(new Location(path, 0, 0), workspace, codeTabTarget, classOpener, resourceOpener, true);
    }

    /**
     * 在历史中向后导航
     */
    public synchronized <T> void goBack(Workspace workspace, T codeTabTarget,
                                        BiConsumer<FileTreeNode, T> classOpener,
                                        BiConsumer<FileTreeNode, T> resourceOpener) {
        if (backStack.isEmpty() || currentPath == null) {
            return;
        }
        forwardStack.push(currentPath);
        Location target = backStack.pop();
        openPath(target, workspace, codeTabTarget, classOpener, resourceOpener, false);
    }

    /**
     * 在历史中向前导航
     */
    public synchronized <T> void goForward(Workspace workspace, T codeTabTarget,
                                           BiConsumer<FileTreeNode, T> classOpener,
                                           BiConsumer<FileTreeNode, T> resourceOpener) {
        if (forwardStack.isEmpty() || currentPath == null) {
            return;
        }
        backStack.push(currentPath);
        Location target = forwardStack.pop();
        openPath(target, workspace, codeTabTarget, classOpener, resourceOpener, false);
    }

    /** @return 如果后退栈中存在上一个路径则返回 true */
    public synchronized boolean canGoBack() {
        return !backStack.isEmpty();
    }

    /** @return 如果前进栈中存在下一个路径则返回 true */
    public synchronized boolean canGoForward() {
        return !forwardStack.isEmpty();
    }

    /**
     * 核心导航方法:解析路径节点并打开对应的类/资源文件
     * 在锁内更新状态,在锁外调用回调,避免回调重入导致死锁或状态不一致
     *
     * @param path           目标路径节点
     * @param workspace      当前工作区
     * @param codeTabTarget    代码标签页容器
     * @param classOpener    打开类文件的回调
     * @param resourceOpener 打开资源文件的回调
     * @param recordHistory  是否将当前路径记录到导航历史中(手动导航时为 true,历史前进/后退时为 false)
     */
    private <T> void openPath(Location path, Workspace workspace, T codeTabTarget,
                              BiConsumer<FileTreeNode, T> classOpener,
                              BiConsumer<FileTreeNode, T> resourceOpener,
                              boolean recordHistory) {
        FileTreeNode node;
        synchronized (this) {
            // ---- 路径解析: 从路径链中提取 FileTreeNode ----
            node = path.path().getValueOfType(FileTreeNode.class);
            if (node == null) {
                return;
            }
            // ---- 历史记录: 将当前位置推入 backStack,清空 forward ----
            if (recordHistory && currentPath != null) {
                backStack.push(currentPath);
                forwardStack.clear();
                // 限制历史记录防止无限内存增长
                while (backStack.size() > 100) {
                    backStack.removeLast();
                }
                while (forwardStack.size() > 100) {
                    forwardStack.removeLast();
                }
            }
            currentPath = path;
        }
        // ---- 分发: 在锁外调用回调,避免回调重入 ----
        if (node.isClassFile()) {
            classOpener.accept(node, codeTabTarget);
        } else if (node.isTextFile() || node.isBinaryFile()) {
            resourceOpener.accept(node, codeTabTarget);
        }
    }
}
