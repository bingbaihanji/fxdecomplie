package com.bingbaihanji.soka.ui.android;

import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceKind;
import javafx.embed.swing.SwingFXUtils;
import javafx.scene.image.Image;
import javafx.scene.paint.Color;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** 资源浏览器和编辑器悬浮卡片共用的只读预览. */
public final class ResourcePreview {
    // 预览失败不影响其他资源信息
    private static final Logger LOG = LoggerFactory.getLogger(ResourcePreview.class);
    // 限制输入文件大小
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    // 解码前限制源像素总数
    private static final int MAX_PIXELS = 16 * 1024 * 1024;
    // 限制极窄长图的单行解码开销
    private static final int MAX_EDGE = 16_384;
    // 缩略图最长边
    private static final int IMAGE_SIZE = 88;
    // 只接受 Android 颜色字面量
    private static final Pattern COLOR = Pattern.compile("#(?:[0-9a-fA-F]{3,4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})");

    // 禁止实例化
    private ResourcePreview() {
        throw new AssertionError();
    }

    /** 在后台读取当前 APK 内路径完全匹配的图片资源, 不可用或超限时返回 null. */
    public static Image readImage(Workspace workspace, String path) {
        if (workspace == null || workspace.kind() != WorkspaceKind.APK || stopped(workspace)
                || path == null || path.isBlank() || path.startsWith("/") || path.contains("..")
                || path.contains("\\") || path.contains(":")) {
            return null;
        }
        try {
            // 不接受工作区的类名别名匹配, 也不将路径交给文件系统或 URL 加载器
            FileTreeNode node = workspace.findNodeByPath(path);
            if (node == null || !path.equals(node.getFullPath()) || !node.isImageFile()
                    || (!node.isBinaryFile() && node.getNodeType() != FileTreeNode.NodeTypeEnum.RESOURCE)
                    || node.getSize() <= 0 || node.getSize() > MAX_BYTES || stopped(workspace)) {
                return null;
            }
            byte[] bytes = node.readBytes();
            if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES || stopped(workspace)) {
                return null;
            }
            return thumbnail(bytes);
        } catch (IOException | RuntimeException failure) {
            LOG.debug("资源缩略图不可用", failure);
            return null;
        }
    }

    /** 解析 RGB, ARGB, RRGGBB 或 AARRGGBB, 不把资源别名或任意 CSS 当作颜色. */
    public static Optional<Color> color(String value) {
        if (value == null || !COLOR.matcher(value).matches()) {
            return Optional.empty();
        }
        // JavaFX 使用 RGBA 顺序, 透明度需移至末尾
        int alpha = switch (value.length()) {
            case 5 -> 1;
            case 9 -> 2;
            default -> 0;
        };
        return Optional.of(Color.web("#" + value.substring(1 + alpha) + value.substring(1, 1 + alpha)));
    }

    // 资源读取和解码之间再次响应工作区关闭及任务中断
    private static boolean stopped(Workspace workspace) {
        return workspace.isClosed() || Thread.currentThread().isInterrupted();
    }

    // 使用内存流避免外部临时文件, 先校验尺寸再采样首帧
    private static Image thumbnail(byte[] bytes) throws IOException {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                return null;
            }
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > MAX_EDGE || height > MAX_EDGE
                        || (long) width * height > MAX_PIXELS || Thread.currentThread().isInterrupted()) {
                    return null;
                }
                int step = Math.ceilDiv(Math.max(width, height), IMAGE_SIZE);
                var params = reader.getDefaultReadParam();
                params.setSourceSubsampling(step, step, 0, 0);
                return SwingFXUtils.toFXImage(reader.read(0, params), null);
            } finally {
                reader.dispose();
            }
        }
    }
}
