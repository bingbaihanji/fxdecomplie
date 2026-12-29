package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.api.decompiler.ApkManifestDecoder;
import com.bingbaihanji.soka.plugin.SokaPlugins;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.FileTreeModel;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.model.workspace.WorkspaceKind;
import com.bingbaihanji.soka.model.android.DexClassInfo;
import com.bingbaihanji.soka.service.discovery.ClassDiscoverer;
import com.bingbaihanji.soka.service.discovery.FileTreeBuilder;
import com.bingbaihanji.soka.util.io.ByteUtils;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * APK 工作区加载：类来自 DEX，清单解码为文本节点，其余条目保留原始资源.
 *
 * @author bingbaihanji
 */
public final class ApkWorkspaceLoader {

    private ApkWorkspaceLoader() {
        throw new AssertionError("utility class");
    }

    public static Workspace load(File apk, String contentStamp) throws IOException {
        String workspaceId = ByteUtils.sha256Hex(
                apk.getAbsolutePath() + "|" + contentStamp).substring(0, 16);
        ApkArchive archive = new ApkArchive(apk);
        DexClassProvider provider = null;
        try {
            List<ApkArchive.EntryInfo> entries = archive.entries();
            List<DexInput> dexInputs = new ArrayList<>();
            boolean truncated = false;
            for (ApkArchive.EntryInfo entry : entries) {
                if (!AndroidInputDetector.isDexEntryName(entry.name())) {
                    continue;
                }
                if (dexInputs.size() >= ApkLimits.MAX_DEX_COUNT) {
                    truncated = true;
                    break;
                }
                dexInputs.add(new DexInput(entry.name(), entry.size(),
                        () -> archive.read(entry.name(), ApkLimits.MAX_DEX_BYTES)));
            }
            dexInputs.sort(Comparator.comparingInt(
                    (DexInput input) -> dexOrder(input.entryName())));
            provider = new DexClassProvider(workspaceId, dexInputs);
            List<DexClassInfo> classInfos = provider.classes();
            List<ClassDiscoverer.ClassEntry> treeEntries =
                    new ArrayList<>(classInfos.size() + entries.size());
            for (DexClassInfo info : classInfos) {
                treeEntries.add(new ClassDiscoverer.ClassEntry(
                        info.simpleName() + ".class", info.fullPath(),
                        FileTreeNode.NodeTypeEnum.CLASS_FILE, null,
                        provider.loaderFor(info.internalName()), -1L, null, 1));
            }

            List<String> warnings = new ArrayList<>(provider.warnings());
            if (truncated) {
                warnings.add("DEX 数量超过限额, 已跳过部分文件");
            }
            String manifestXml = null;
            ApkArchive.EntryInfo manifestEntry = archive.entry("AndroidManifest.xml");
            if (manifestEntry != null) {
                try {
                    manifestXml = SokaPlugins.firstExtension(ApkManifestDecoder.class)
                            .map(decoder -> {
                                try {
                                    return decoder.decode(apk);
                                } catch (IOException ex) {
                                    throw new RuntimeException(ex);
                                }
                            })
                            .orElse(null);
                    if (manifestXml == null) {
                        warnings.add("AndroidManifest.xml 解码需要 jadx 插件");
                    }
                } catch (Exception e) {
                    warnings.add("AndroidManifest.xml 解码失败: "
                            + (e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage()));
                }
            }
            if (manifestXml != null && !manifestXml.isBlank()) {
                byte[] decoded = manifestXml.getBytes(StandardCharsets.UTF_8);
                treeEntries.add(new ClassDiscoverer.ClassEntry(
                        "AndroidManifest.xml", "AndroidManifest.xml",
                        FileTreeNode.NodeTypeEnum.RESOURCE, decoded,
                        () -> decoded, decoded.length, null, 1));
            } else if (manifestEntry != null) {
                treeEntries.add(new ClassDiscoverer.ClassEntry(
                        "AndroidManifest.xml", "AndroidManifest.xml",
                        FileTreeNode.NodeTypeEnum.BINARY, null,
                        () -> archive.read("AndroidManifest.xml", ApkLimits.MAX_MANIFEST_BYTES),
                        manifestEntry.size(), null, 1));
            }

            for (ApkArchive.EntryInfo entry : entries) {
                String name = entry.name();
                if (entry.directory()
                        || name.equals("AndroidManifest.xml")
                        || AndroidInputDetector.isDexEntryName(name)) {
                    continue;
                }
                FileTreeNode.NodeTypeEnum type = ClassDiscoverer.nodeTypeFor(name);
                if (type == FileTreeNode.NodeTypeEnum.RESOURCE
                        && name.startsWith("res/")
                        && !name.startsWith("res/raw/")
                        && name.toLowerCase().endsWith(".xml")) {
                    type = FileTreeNode.NodeTypeEnum.BINARY;
                }
                treeEntries.add(new ClassDiscoverer.ClassEntry(
                        name.substring(name.lastIndexOf('/') + 1), name, type, null,
                        () -> archive.read(name, ApkLimits.MAX_RESOURCE_BYTES),
                        entry.size() < 0 ? -1L : entry.size(), null, 1));
            }
            for (ApkArchive.EntryInfo entry : entries) {
                if (AndroidInputDetector.isDexEntryName(entry.name())) {
                    treeEntries.add(new ClassDiscoverer.ClassEntry(
                            entry.name(), entry.name(), FileTreeNode.NodeTypeEnum.BINARY,
                            null, () -> archive.read(entry.name(), ApkLimits.MAX_DEX_BYTES),
                            entry.size(), null, 1));
                }
            }

            FileTreeModel treeRoot = FileTreeBuilder.build(apk.getName(), treeEntries);
            var info = ApkInfoBuilder.build(manifestXml, classInfos.size(),
                    provider.dexInfos(), provider.duplicateClasses(), warnings);
            Workspace workspace = new Workspace(apk.getName(), apk, treeRoot, true,
                    WorkspaceIndex.EMPTY, contentStamp, WorkspaceKind.APK, info,
                    classInfos);
            workspace.registerCloseable(provider);
            workspace.bindDexInfo(provider.dexInfos(), provider::conversionWarnings, provider::readSmali,
                    provider::inputFor, !truncated && provider.warnings().isEmpty());
            workspace.registerCloseable(archive);
            // 访问 JVM 视图或 class 引擎时才按 DEX 转换, 避免原生浏览与索引触发全包转换.
            return workspace;
        } catch (RuntimeException e) {
            if (provider != null) {
                provider.close();
            }
            try {
                archive.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
    }

    private static int dexOrder(String name) {
        if (name.equals("classes.dex")) {
            return 1;
        }
        String digits = name.substring("classes".length(), name.length() - 4);
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }
}
