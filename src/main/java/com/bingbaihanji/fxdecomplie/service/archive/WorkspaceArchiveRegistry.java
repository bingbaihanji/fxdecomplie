package com.bingbaihanji.fxdecomplie.service.archive;

import com.bingbaihanji.fxdecomplie.model.workspace.Workspace;

import java.io.IOException;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * 工作区级共享归档注册表
 *
 * <p>以 {@link Workspace} 实例身份为键缓存 {@link SharedArchiveAccess},同一工作区内的
 * 字节读取共享同一个归档句柄.归档句柄通过 {@link Workspace#registerCloseable(AutoCloseable)}
 * 随工作区关闭而关闭并移出注册表,不提供全局生命周期.</p>
 *
 * @author bingbaihanji
 * @date 2026-11-29
 */
public final class WorkspaceArchiveRegistry {

    private static final Map<Workspace, SharedArchiveAccess> ARCHIVES = new IdentityHashMap<>();

    private WorkspaceArchiveRegistry() {
        throw new AssertionError("utility class");
    }

    /**
     * 获取工作区共享归档
     *
     * @param workspace 工作区
     * @return 共享归档;workspace 为 null 或非归档工作区时返回 null
     * @throws IOException 工作区已关闭或归档无法打开
     */
    public static SharedArchiveAccess get(Workspace workspace) throws IOException {
        if (workspace == null || !workspace.isArchive()) {
            return null;
        }
        if (workspace.isClosed()) {
            throw new IOException("工作区已关闭: " + workspace.getName());
        }
        synchronized (ARCHIVES) {
            if (workspace.isClosed()) {
                throw new IOException("工作区已关闭: " + workspace.getName());
            }
            SharedArchiveAccess archive = ARCHIVES.get(workspace);
            if (archive != null) {
                return archive;
            }
            archive = new SharedArchiveAccess(workspace.getSourceFile());
            SharedArchiveAccess created = archive;
            ARCHIVES.put(workspace, created);
            workspace.registerCloseable(() -> {
                synchronized (ARCHIVES) {
                    ARCHIVES.remove(workspace, created);
                }
                created.close();
            });
            return created;
        }
    }
}
