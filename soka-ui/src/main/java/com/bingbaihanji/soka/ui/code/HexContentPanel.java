package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.ui.hex.ByteArrayProvider;
import com.bingbaihanji.soka.ui.hex.HexView;
import com.bingbaihanji.soka.ui.hex.HexViewController;
import com.bingbaihanji.soka.ui.hex.highlight.JavaBytecodeHighlighter;
import com.bingbaihanji.soka.ui.theme.VsCodeThemeLoader.ThemeData;
import javafx.scene.Node;

import java.util.concurrent.Callable;

/**
 * HEX 内容面板,使用 {@link HexView} 以十六进制表格展示类文件原始字节,
 * 支持选择,搜索,跳转,复制和 Java 字节码结构高亮
 *
 * @author bingbaihanji
 * @date 2026-06-30
 */
public class HexContentPanel extends AbstractCodeContentPanel {

    static {
        // 注册 Java 字节码结构高亮器
        HexViewController.getInstance().registerHighlighter(new JavaBytecodeHighlighter());
    }

    private final byte[] classBytes;
    private final Callable<byte[]> classReader;

    private HexView hexView;

    private volatile ThemeData theme;

    /**
     * 构造 HEX 内容面板
     *
     * @param classBytes 类文件原始字节码(内部会做防御性拷贝)
     * @param theme      编辑器主题数据
     */
    public HexContentPanel(byte[] classBytes, ThemeData theme) {
        this(classBytes, theme, null);
    }

    // 未预先转换的 Android 类由后台任务读取.
    HexContentPanel(byte[] classBytes, ThemeData theme, Callable<byte[]> reader) {
        this.classReader = reader;
        this.classBytes = classBytes == null ? null : classBytes.clone();
        this.theme = theme;
    }

    private static String hexColor(javafx.scene.paint.Color c) {
        return String.format("#%02X%02X%02X",
                (int) (c.getRed() * 255),
                (int) (c.getGreen() * 255),
                (int) (c.getBlue() * 255));
    }

    /** @return 内容类型标识 "hex" */
    @Override
    public String getContentType() {
        return "hex";
    }

    /** 仅在后台按需读取转换后的 class. */
    @Override
    protected Object buildContentAsync(Object cancelToken) throws Exception {
        return classBytes == null && classReader != null ? classReader.call() : classBytes;
    }

    /** 根据异步结果创建 HexView 作为显示节点 */
    @Override
    protected Node createContent(Object contentData) {
        HexView hex = new HexView();
        applyTheme(hex);
        if (contentData instanceof byte[] bytes) {
            hex.setProvider(new ByteArrayProvider(bytes));
            HexViewController.getInstance().attach(hex);
        }
        this.hexView = hex;
        return hex;
    }

    /** 重新应用编辑器主题 */
    public void reapplyTheme(ThemeData newTheme) {
        this.theme = newTheme;
        if (hexView != null) {
            applyTheme(hexView);
        }
    }

    private void applyTheme(HexView hex) {
        if (theme == null) {
            return;
        }
        String bg = hexColor(theme.editorBackground());
        String fg = hexColor(theme.editorForeground());
        hex.setStyle(String.format(
                "-fx-background-color: %s; -fx-text-fill: %s;", bg, fg));
    }

    /** @return HEX 视图组件 */
    public HexView getHexView() {
        return hexView;
    }

    /** 释放资源:停止 HexView 渲染计时器并清理引用,最后调用父类清理 */
    @Override
    public void dispose() {
        super.dispose();
        HexView view = hexView;
        if (view != null) {
            view.dispose();
        }
        hexView = null;
    }
}
