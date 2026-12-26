package com.bingbaihanji.soka.service.export;

import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.cache.CacheKeys;
import com.bingbaihanji.soka.service.cache.CodeCacheKey;
import com.bingbaihanji.soka.service.cache.DecompileCacheService;
import com.bingbaihanji.soka.api.util.ClassNameUtil;

import java.util.Map;
import java.util.Objects;

/**
 * 工作区导出只读缓存 — 只调用 {@link DecompileCacheService#load}，不写回.
 *
 * @author bingbaihanji
 * @date 2026-10-29
 */
public final class WorkspaceExportCache implements ExportSourceCache {

    private final Workspace workspace;

    private final DecompileCacheService cache;

    public WorkspaceExportCache(Workspace workspace, DecompileCacheService cache) {
        this.workspace = Objects.requireNonNull(workspace, "workspace");
        this.cache = Objects.requireNonNull(cache, "cache");
    }

    @Override
    public String loadDex(FileTreeNode node, DexDecompiler.Input dex,
                          DecompilerTypeEnum engine, Map<String, String> options) {
        String name = ClassNameUtil.normalizeInternalName(node.getFullPath());
        return cache.load(CacheKeys.forDex(workspace, dex.sha256(), name, engine, options)).orElse(null);
    }

    @Override
    public String load(FileTreeNode node, byte[] classBytes,
                       DecompilerTypeEnum engine, Map<String, String> options) {
        String internalName = ClassNameUtil.normalizeInternalName(node.getFullPath());
        CodeCacheKey key = CacheKeys.forClass(workspace, classBytes, internalName,
                engine, options);
        return cache.load(key).orElse(null);
    }
}
