package com.bingbaihanji.soka.service.cache;

import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.util.cache.LruCache;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.HashMap;

/**
 * 全局全文搜索快照缓存 — 保存重命名后的显示源码.
 *
 * <p>键为 workspaceId + 引擎 + 选项 hash + 工作区代数；值不可变. 工作区代数用于拒绝
 * 重命名/反混淆期间构造的陈旧快照写回. 预算按源码字符数 × 2 估算，全局 LRU 淘汰.</p>
 *
 * @author bingbaihanji
 * @date 2026-10-29
 */
public final class SourceSnapshotCache {

    private static final String STATS_NAME = "source-snapshots";

    private final LruCache<String, Snapshot> cache;

    /** 发布前计算权重, 避免在淘汰或失效时持锁遍历整个工作区. */
    private record Snapshot(Map<String, String> sources, int weight) { }

    // 仅保留活动工作区, 单调令牌防止同一路径重新打开时接受上一会话的结果.
    private final Map<String, Long> generations = new HashMap<>();
    private long sequence;

    public SourceSnapshotCache() {
        this((int) CacheLimits.SNAPSHOT_BYTES);
    }

    public SourceSnapshotCache(int maxBytes) {
        this.cache = new LruCache<String, Snapshot>(maxBytes) {
            @Override
            protected int sizeOf(String key, Snapshot value) {
                return value.weight();
            }
        };
    }

    /** 当前工作区代数；每次失效递增 */
    public synchronized long generation(Workspace workspace) {
        return workspace.isClosed() ? -1
                : generations.computeIfAbsent(CacheKeys.workspaceId(workspace), k -> ++sequence);
    }

    /** 读取当前代数下的快照 */
    public Map<String, String> get(Workspace workspace, DecompilerTypeEnum engine,
                                   Map<String, String> options) {
        return get(workspace, engine, options, generation(workspace));
    }

    /** 读取指定代数下的快照；代数已变化时返回 null */
    public Map<String, String> get(Workspace workspace, DecompilerTypeEnum engine,
                                   Map<String, String> options, long expectedGeneration) {
        // 外部库的文件状态查询不能占用快照锁, 锁内重新检查工作区代次.
        String key = key(workspace, engine, options, expectedGeneration);
        synchronized (this) {
            if (!current(workspace, expectedGeneration)) {
                return null;
            }
            Snapshot snapshot = cache.get(key);
            return snapshot == null ? null : snapshot.sources();
        }
    }

    /** 仅当代数未变时发布快照；返回是否发布 */
    public boolean putIfCurrent(Workspace workspace, DecompilerTypeEnum engine,
                                Map<String, String> options, long expectedGeneration,
                                Map<String, String> snapshot) {
        if (snapshot == null || snapshot.isEmpty() || workspace.isClosed()) {
            return false;
        }
        // 在锁外拷贝和估算, 单个超预算工作区不应清空其它工作区的热数据.
        Map<String, String> immutable = Collections.unmodifiableMap(new LinkedHashMap<>(snapshot));
        long bytes = 0;
        for (var entry : immutable.entrySet()) {
            bytes += (entry.getKey().length() + (long) entry.getValue().length()) * 2L;
            if (bytes > cache.maxSize()) {
                return false;
            }
        }
        String key = key(workspace, engine, options, expectedGeneration);
        synchronized (this) {
            if (!current(workspace, expectedGeneration)) {
                return false;
            }
            cache.put(key, new Snapshot(immutable, (int) Math.max(1L, bytes)));
            return true;
        }
    }

    // 校验不创建新令牌, 失效和最终发布由同一把锁串行化.
    private boolean current(Workspace workspace, long expected) {
        return !workspace.isClosed() && expected > 0
                && generations.getOrDefault(CacheKeys.workspaceId(workspace), 0L) == expected;
    }

    /** 失效一个工作区的全部快照并递增其代数 */
    public synchronized void invalidateWorkspace(Workspace workspace) {
        String workspaceId = CacheKeys.workspaceId(workspace);
        generations.remove(workspaceId);
        String prefix = workspaceId + "|";
        cache.snapshot().keySet().stream()
                .filter(key -> key.startsWith(prefix))
                .forEach(cache::remove);
    }

    /** 失效全部快照；递增所有已知工作区代数，使在途写回失效 */
    public synchronized void invalidateAll() {
        generations.clear();
        cache.evictAll();
    }

    /** 应用关闭时释放快照和令牌. */
    public void clear() {
        invalidateAll();
    }

    public CacheStats stats() {
        return new CacheStats(STATS_NAME, cache.snapshot().size(), cache.size(),
                cache.hitCount(), cache.missCount());
    }

    private String key(Workspace workspace, DecompilerTypeEnum engine,
                       Map<String, String> options, long generation) {
        return CacheKeys.workspaceId(workspace) + "|" + engine.name() + "|"
                + CacheKeys.versionedOptions(engine, options) + "|" + generation
                + CacheKeys.dependencies(workspace, engine);
    }
}
