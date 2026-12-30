package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.api.decompiler.ApkManifestDecoder;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceKind;
import com.bingbaihanji.soka.plugin.SokaPlugins;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

/** 按需解码 APK 资源, Hex 和导出始终读取未替换的原始资源字节. */
public final class AndroidXmlService {
    private static final Logger log = LoggerFactory.getLogger(AndroidXmlService.class);

    private static final Set<String> XML_TYPES = Set.of("layout", "xml", "menu", "anim", "animator", "navigation",
            "transition", "interpolator", "color");

    private AndroidXmlService() {
        throw new AssertionError("utility class");
    }

    /** 只处理已由工作区识别的 res XML 节点. */
    public static boolean isResource(Workspace workspace, FileTreeNode node) {
        if (workspace == null || workspace.kind() != WorkspaceKind.APK || node == null || node.isClassFile()) {
            return false;
        }
        String path = node.getFullPath();
        return node.isBinaryFile() && path.startsWith("res/") && path.toLowerCase(Locale.ROOT).endsWith(".xml")
                || AndroidResourceService.available(workspace) && XML_TYPES.stream()
                .anyMatch(type -> AndroidResourceService.hasFileType(workspace, path, type));
    }

    /** 必须在后台调用. 无可用解码器或解码失败时返回 null 供调用方回退到二进制视图. */
    public static String decode(Workspace workspace, FileTreeNode node, byte[] bytes) {
        if (!isResource(workspace, node) || workspace.isClosed() || bytes == null || bytes.length < 4
                || bytes.length > ApkLimits.MAX_MANIFEST_BYTES) {
            return null;
        }
        if (bytes[0] != 3 || bytes[1] != 0 || bytes[2] != 8 || bytes[3] != 0) {
            String text = new String(bytes, StandardCharsets.UTF_8);
            return text.stripLeading().startsWith("<") ? text : null;
        }
        if (AndroidResourceService.available(workspace)) {
            try {
                return AndroidResourceService.table(workspace).xml(bytes);
            } catch (IOException e) {
                log.debug("安卓资源插件解码失败: {}", node.getFullPath(), e);
            }
        }
        for (var decoder : SokaPlugins.extensions(ApkManifestDecoder.class)) {
            try {
                String xml = decoder.decodeXml(workspace.getSourceFile(), node.getFullPath());
                if (xml != null && !xml.isBlank() && xml.length() <= ApkLimits.MAX_RESOURCE_BYTES) {
                    return xml;
                }
            } catch (IOException | RuntimeException e) {
                log.debug("APK 资源解码失败: {}", node.getFullPath(), e);
            }
        }
        return null;
    }
}
