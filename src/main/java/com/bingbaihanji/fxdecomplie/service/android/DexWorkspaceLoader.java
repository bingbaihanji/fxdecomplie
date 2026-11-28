package com.bingbaihanji.fxdecomplie.service.android;

import com.bingbaihanji.fxdecomplie.model.FileTreeNode;
import com.bingbaihanji.fxdecomplie.model.FileTreeModel;
import com.bingbaihanji.fxdecomplie.model.Workspace;
import com.bingbaihanji.fxdecomplie.model.WorkspaceIndex;
import com.bingbaihanji.fxdecomplie.model.WorkspaceKind;
import com.bingbaihanji.fxdecomplie.model.android.DexClassInfo;
import com.bingbaihanji.fxdecomplie.service.ClassDiscoverer;
import com.bingbaihanji.fxdecomplie.service.FileTreeBuilder;
import com.bingbaihanji.fxdecomplie.util.io.ByteUtils;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 独立 .dex 工作区加载.
 *
 * @author bingbaihanji
 */
public final class DexWorkspaceLoader {

    private DexWorkspaceLoader() {
        throw new AssertionError("utility class");
    }

    public static Workspace load(File dexFile, String contentStamp) throws IOException {
        String workspaceId = ByteUtils.sha256Hex(
                dexFile.getAbsolutePath() + "|" + contentStamp).substring(0, 16);
        DexInput input = new DexInput(dexFile.getName(), dexFile.length(),
                () -> Files.readAllBytes(dexFile.toPath()));
        DexClassProvider provider = new DexClassProvider(workspaceId, List.of(input));
        try {
            List<ClassDiscoverer.ClassEntry> entries = new ArrayList<>();
            for (DexClassInfo info : provider.classes()) {
                entries.add(new ClassDiscoverer.ClassEntry(
                        info.simpleName() + ".class", info.fullPath(),
                        FileTreeNode.NodeTypeEnum.CLASS_FILE, null,
                        provider.loaderFor(info.internalName()), -1L, null, 1));
            }
            entries.add(new ClassDiscoverer.ClassEntry(
                    dexFile.getName(), dexFile.getName(), FileTreeNode.NodeTypeEnum.BINARY,
                    null, () -> Files.readAllBytes(dexFile.toPath()), dexFile.length(), null, 1));
            FileTreeModel treeRoot = FileTreeBuilder.build(dexFile.getName(), entries);
            Workspace workspace = new Workspace(dexFile.getName(), dexFile, treeRoot, false,
                    WorkspaceIndex.EMPTY, contentStamp, WorkspaceKind.DEX, null,
                    provider.classes());
            workspace.registerCloseable(provider);
            provider.prefetchAll();
            return workspace;
        } catch (RuntimeException e) {
            provider.close();
            throw e;
        }
    }
}
