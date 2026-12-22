package com.bingbaihanji.fxdecomplie.model.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 工作区级可关闭资源的注册与关闭.
 * <p>
 * 关闭操作幂等:只有第一次调用会真正关闭已注册资源,后续注册在关闭后立即执行关闭.
 * </p>
 *
 * @author bingbaihanji
 * @date 2026-11-29
 */
public final class WorkspaceResources {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceResources.class);

    /** 工作区级可关闭资源;在节点 cleanup 之后关闭 */
    private final List<AutoCloseable> closeables = new CopyOnWriteArrayList<>();

    /** 资源是否已关闭 */
    private volatile boolean closed;

    /**
     * 注册工作区级资源,关闭工作区时在节点 cleanup 之后关闭
     *
     * @param closeable 待关闭资源;null 忽略
     */
    public void register(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        synchronized (this) {
            if (!closed) {
                closeables.add(closeable);
                return;
            }
        }
        close(closeable);
    }

    /** 关闭全部已注册资源;幂等,锁内标记并快照,锁外逐个关闭 */
    public void closeAll() {
        List<AutoCloseable> toClose;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            toClose = new ArrayList<>(closeables);
            closeables.clear();
        }
        for (AutoCloseable closeable : toClose) {
            close(closeable);
        }
    }

    /** @return 资源是否已关闭 */
    public boolean isClosed() {
        return closed;
    }

    private void close(AutoCloseable closeable) {
        try {
            closeable.close();
        } catch (Exception e) {
            log.warn("关闭工作区资源失败: {}", closeable.getClass().getName(), e);
        }
    }
}
