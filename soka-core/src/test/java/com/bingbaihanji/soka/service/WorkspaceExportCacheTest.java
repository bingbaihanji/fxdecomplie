package com.bingbaihanji.soka.service;

import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.model.workspace.FileTreeModel;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.service.cache.CacheKeys;
import com.bingbaihanji.soka.service.cache.CodeCacheKey;
import com.bingbaihanji.soka.service.cache.DecompileCacheService;
import com.bingbaihanji.soka.service.cache.CacheLimits;
import com.bingbaihanji.soka.service.cache.DecompileCache;
import com.bingbaihanji.soka.service.cache.DiskCodeCache;
import com.bingbaihanji.soka.service.export.ExportSourceCache;
import com.bingbaihanji.soka.service.export.WorkspaceExportCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceExportCacheTest {

    private static final DecompilerTypeEnum CFR =
            DecompilerTypeEnum.of("CFR", "0.152");


    @TempDir
    Path tempDir;

    private Workspace workspace() {
        FileTreeModel root = new FileTreeModel(
                new FileTreeNode("root", "", FileTreeNode.NodeTypeEnum.PACKAGE));
        return new Workspace("demo", tempDir.resolve("demo.jar").toFile(),
                root, true, WorkspaceIndex.EMPTY, "stamp");
    }

    private FileTreeNode classNode() {
        return new FileTreeNode("Foo.class", "com/example/Foo.class",
                FileTreeNode.NodeTypeEnum.CLASS_FILE);
    }

    @Test
    void hitReturnsCachedSourceWithoutWriting() {
        Workspace workspace = workspace();
        byte[] bytes = {1, 2, 3};
        DecompileCache l2 = new DecompileCache();
        DiskCodeCache l3 = new DiskCodeCache(tempDir.resolve("decompile"), CacheLimits.L3_BYTES);
        DecompileCacheService cache = new DecompileCacheService(l2, l3, Runnable::run);
        CodeCacheKey key = CacheKeys.forClass(workspace, bytes, "com/example/Foo",
                CFR, Map.of());
        cache.save(key, "class Foo {}");

        WorkspaceExportCache exportCache = new WorkspaceExportCache(workspace, cache);

        assertEquals("class Foo {}", exportCache.load(classNode(), bytes,
                CFR, Map.of()));
    }

    @Test
    void missReturnsNullAndDoesNotWriteBack() {
        Workspace workspace = workspace();
        byte[] bytes = {4, 5, 6};
        DecompileCache l2 = new DecompileCache();
        DiskCodeCache l3 = new DiskCodeCache(tempDir.resolve("decompile"), CacheLimits.L3_BYTES);
        DecompileCacheService cache = new DecompileCacheService(l2, l3, Runnable::run);
        WorkspaceExportCache exportCache = new WorkspaceExportCache(workspace, cache);

        assertNull(exportCache.load(classNode(), bytes, CFR, Map.of()));

        CodeCacheKey key = CacheKeys.forClass(workspace, bytes, "com/example/Foo",
                CFR, Map.of());
        assertNull(cache.load(key).orElse(null));
    }

    @Test
    void noneNeverHits() {
        assertNull(ExportSourceCache.none().load(classNode(), new byte[]{1},
                CFR, Map.of()));
    }
}
