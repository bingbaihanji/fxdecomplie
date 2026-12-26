package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.FileTreeModel;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.model.workspace.WorkspaceKind;
import com.bingbaihanji.soka.model.android.DexClassInfo;
import com.bingbaihanji.soka.service.discovery.ClassDiscoverer;
import com.bingbaihanji.soka.service.discovery.FileTreeBuilder;
import com.bingbaihanji.soka.util.io.ByteUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger log = LoggerFactory.getLogger(DexWorkspaceLoader.class);

    private DexWorkspaceLoader() {
        throw new AssertionError("utility class");
    }

    public static Workspace load(File dexFile, String contentStamp) throws IOException {
        String workspaceId = ByteUtils.sha256Hex(
                dexFile.getAbsolutePath() + "|" + contentStamp).substring(0, 16);
        DexInput input = new DexInput(dexFile.getName(), dexFile.length(),
                () -> readDex(dexFile));
        DexClassProvider provider = new DexClassProvider(workspaceId, List.of(input));
        try {
            List<DexClassInfo> classes = provider.classes();
            if (!provider.warnings().isEmpty()) {
                log.warn("加载 DEX 时出现警告: {} ({})", dexFile.getName(),
                        provider.warnings());
            }
            if (classes.isEmpty() && !provider.warnings().isEmpty()) {
                throw new IOException("DEX 解析失败: "
                        + String.join("; ", provider.warnings()));
            }
            List<ClassDiscoverer.ClassEntry> entries = new ArrayList<>(classes.size() + 1);
            for (DexClassInfo info : classes) {
                entries.add(new ClassDiscoverer.ClassEntry(
                        info.simpleName() + ".class", info.fullPath(),
                        FileTreeNode.NodeTypeEnum.CLASS_FILE, null,
                        provider.loaderFor(info.internalName()), -1L, null, 1));
            }
            entries.add(new ClassDiscoverer.ClassEntry(
                    dexFile.getName(), dexFile.getName(), FileTreeNode.NodeTypeEnum.BINARY,
                    null, () -> readDex(dexFile), dexFile.length(), null, 1));
            FileTreeModel treeRoot = FileTreeBuilder.build(dexFile.getName(), entries);
            Workspace workspace = new Workspace(dexFile.getName(), dexFile, treeRoot, false,
                    WorkspaceIndex.EMPTY, contentStamp, WorkspaceKind.DEX, null, classes);
            workspace.registerCloseable(provider);
            workspace.bindDexInfo(provider.dexInfos(), provider::conversionWarnings, provider::readSmali,
                    provider::inputFor);
            // 访问 JVM 视图或 class 引擎时才按 DEX 转换, 避免原生浏览与索引触发全包转换.
            return workspace;
        } catch (IOException e) {
            provider.close();
            throw e;
        } catch (RuntimeException | Error e) {
            provider.close();
            throw e;
        }
    }

    private static byte[] readDex(File dexFile) throws IOException {
        long size = Files.size(dexFile.toPath());
        if (size > ApkLimits.MAX_DEX_BYTES) {
            throw new IOException("DEX 超过限额: " + dexFile.getName());
        }
        return Files.readAllBytes(dexFile.toPath());
    }
}
