package com.bingbaihanji.soka.model.workspace;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 工作区索引状态:管理索引本体、异步构建结果与构建启动标记.
 * <p>
 * 由 {@link Workspace} 委托持有,调用方仍通过 Workspace 的公开方法访问,
 * 空索引使用 {@link WorkspaceIndex#EMPTY} 表示.
 * </p>
 *
 * @author bingbaihanji
 * @date 2026-11-29
 */
public final class WorkspaceIndexState {

    /** 工作区索引,用于全局搜索 字节码搜索和后续分析 */
    private volatile WorkspaceIndex index;

    // 关闭后不允许迟到的后台结果重新持有类索引.
    private boolean closed;

    /** 异步索引构建结果,供 UI 等待,避免在 JavaFX 线程兜底同步构建 */
    private volatile CompletableFuture<WorkspaceIndex> indexFuture = new CompletableFuture<>();

    /** 完整索引是否已经被显式请求构建 */
    private final AtomicBoolean indexBuildStarted = new AtomicBoolean();

    /**
     * 构造索引状态
     *
     * @param index 初始索引;null 或 {@link WorkspaceIndex#EMPTY} 视为空索引
     */
    public WorkspaceIndexState(WorkspaceIndex index) {
        this.index = index == null ? WorkspaceIndex.EMPTY : index;
        if (this.index != WorkspaceIndex.EMPTY) {
            indexFuture.complete(this.index);
        }
    }

    /** @return 工作区索引 */
    public WorkspaceIndex index() {
        return index;
    }

    /** 更新工作区索引(用于异步构建完成后替换) */
    public synchronized void setIndex(WorkspaceIndex index) {
        if (closed) {
            return;
        }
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

    /** @return 异步索引构建结果 */
    public CompletableFuture<WorkspaceIndex> future() {
        return indexFuture;
    }

    /** @return 索引是否已就绪(存在非空索引) */
    public boolean isReady() {
        return index != WorkspaceIndex.EMPTY;
    }

    /** @return 完整索引构建是否已开始 */
    public boolean isBuildStarted() {
        return indexBuildStarted.get();
    }

    /**
     * 标记完整索引构建开始
     *
     * @return 是否成功标记;已有非空索引或已开始构建时返回 false
     */
    public synchronized boolean markBuildStarted() {
        if (closed || index != WorkspaceIndex.EMPTY || indexBuildStarted.get()) {
            return false;
        }
        if (indexFuture.isDone()) {
            indexFuture = new CompletableFuture<>();
        }
        return indexBuildStarted.compareAndSet(false, true);
    }

    /** 标记异步索引构建失败 */
    public synchronized void fail(Throwable error) {
        if (!indexFuture.isDone()) {
            indexFuture.completeExceptionally(error);
        }
        indexBuildStarted.set(false);
    }

    /** 取消异步索引构建,用于工作区关闭 */
    public synchronized void cancel() {
        closed = true;
        index = WorkspaceIndex.EMPTY;
        indexBuildStarted.set(false);
        // 已完成的 future 无法通过 cancel 清除结果, 必须同时解除对它的引用.
        if (!indexFuture.cancel(true)) {
            indexFuture = new CompletableFuture<>();
            indexFuture.cancel(false);
        }
    }
}
