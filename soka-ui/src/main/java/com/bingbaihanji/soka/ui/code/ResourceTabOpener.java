package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.config.AppConfig;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.AndroidXmlService;
import com.bingbaihanji.soka.service.android.AndroidXmlLinks;
import com.bingbaihanji.soka.ui.CodeLinkHandler;
import com.bingbaihanji.soka.service.task.BackgroundTasks;
import com.bingbaihanji.soka.service.archive.WorkspaceByteReader;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.application.Platform;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.text.Font;
import jfx.incubator.scene.control.richtext.CodeArea;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.function.BiConsumer;

/**
 * 资源文件标签页打开逻辑:Hex / 图片 / 文本资源
 *
 * @author bingbaihanji
 * @date 2026-06-17
 */
final class ResourceTabOpener {

    private static final Logger log = LoggerFactory.getLogger(ResourceTabOpener.class);

    /** 应用配置 */
    private final AppConfig config;

    /** 状态栏引用 */
    private final StatusBar statusBar;

    /** 错误提示回调(由 ClassTabOpener 提供 owner 窗口解析) */
    private final BiConsumer<String, String> errorAlert;

    @FunctionalInterface
    interface OpenClass {
        void open(FileTreeNode node, Workspace workspace, TabPane pane);
    }

    private final OpenClass openClass;

    ResourceTabOpener(AppConfig config, StatusBar statusBar, BiConsumer<String, String> errorAlert,
                      OpenClass openClass) {
        this.openClass = openClass;
        this.config = config;
        this.statusBar = statusBar;
        this.errorAlert = errorAlert;
    }

    /** 以 Hex 视图打开任意文件(右键菜单入口,始终新建标签页) */
    void openFileInHexView(FileTreeNode node, Workspace workspace, TabPane codeTabPane) {
        openResource(ResourceKind.HEX, node, workspace, codeTabPane);
    }

    /** 打开图片文件标签页 */
    private void openImageFileTab(FileTreeNode node, Workspace workspace, TabPane codeTabPane) {
        if (selectOpenTab(codeTabPane, node.getFullPath())) {
            return;
        }
        openResource(ResourceKind.IMAGE, node, workspace, codeTabPane);
    }

    /** 打开文本文件标签页(XML/JSON/YML/properties/.java 等) */
    void openTextFileTab(FileTreeNode node, Workspace workspace, TabPane codeTabPane) {
        // 图片文件使用图片查看器打开
        if (node.isImageFile()) {
            openImageFileTab(node, workspace, codeTabPane);
            return;
        }
        // 去重检查:使用完整路径避免同名不同路径文件冲突
        if (selectOpenTab(codeTabPane, node.getFullPath())) {
            return;
        }
        openResource(ResourceKind.TEXT, node, workspace, codeTabPane);
    }

    /** 统一的资源读取后台任务:读取字节、错误提示与线程中断处理 */
    private void openResource(ResourceKind kind, FileTreeNode node, Workspace workspace,
                              TabPane codeTabPane) {
        statusBar.setFilePath(I18nUtil.getString("status.reading", node.getFullPath()));
        if (kind == ResourceKind.TEXT) {
            statusBar.setTask(I18nUtil.getString("task.reading"));
        }
        BackgroundTasks.run(kind.taskPrefix + node.getName(), () -> {
            try {
                byte[] bytes = readFileBytes(node, workspace);
                if (isMissing(kind, bytes)) {
                    handleMissing(kind, node);
                    return;
                }
                if (kind == ResourceKind.TEXT) {
                    boolean xml = AndroidXmlService.isResource(workspace, node);
                    String text = xml ? AndroidXmlService.decode(workspace, node, bytes) : decodeText(bytes);
                    var links = AndroidXmlLinks.build(workspace, node.getFullPath(), text);
                    Platform.runLater(() -> {
                        if (!workspace.isClosed()) {
                            if (text == null) {
                                showBinaryTab(ResourceKind.HEX, node, codeTabPane, bytes);
                            } else {
                                showTextTab(node, codeTabPane, text, workspace, links);
                            }
                        }
                    });
                } else {
                    Platform.runLater(() -> showBinaryTab(kind, node, codeTabPane, bytes));
                }
            } catch (Exception ex) {
                if (Thread.currentThread().isInterrupted()) {
                    if (kind == ResourceKind.TEXT) {
                        Thread.interrupted();
                    }
                    return;
                }
                log.error(kind.failureLog, node.getFullPath(), ex);
                Platform.runLater(() -> {
                    errorAlert.accept(I18nUtil.getString("dialog.error.title"),
                            I18nUtil.getString("dialog.read.failed",
                                    ClassTabOpener.errorReason(ex)));
                    statusBar.clearTask();
                });
            }
        });
    }

    private static boolean isMissing(ResourceKind kind, byte[] bytes) {
        return kind == ResourceKind.IMAGE ? bytes == null || bytes.length == 0 : bytes == null;
    }

    private void handleMissing(ResourceKind kind, FileTreeNode node) {
        if (kind == ResourceKind.IMAGE) {
            Platform.runLater(() -> {
                errorAlert.accept(I18nUtil.getString("dialog.error.title"),
                        "Cannot read: " + node.getFullPath());
                statusBar.clearTask();
            });
            return;
        }
        Platform.runLater(() -> errorAlert.accept(I18nUtil.getString("dialog.error.title"),
                I18nUtil.getString("dialog.read.unable", node.getFullPath())));
        Platform.runLater(statusBar::clearTask);
    }

    private void showBinaryTab(ResourceKind kind, FileTreeNode node, TabPane codeTabPane, byte[] bytes) {
        if (kind == ResourceKind.HEX) {
            com.bingbaihanji.soka.ui.hex.HexView hexView =
                    new com.bingbaihanji.soka.ui.hex.HexView();
            hexView.setProvider(
                    new com.bingbaihanji.soka.ui.hex.ByteArrayProvider(bytes));
            Tab tab = new Tab(node.getName() + " [Hex]", hexView);
            tab.setOnClosed(_ -> hexView.dispose());
            tab.setUserData(node.getFullPath());
            codeTabPane.getTabs().add(tab);
            codeTabPane.getSelectionModel().select(tab);
            statusBar.setFilePath(node.getFullPath());
            statusBar.clearTask();
            return;
        }
        com.bingbaihanji.soka.ui.view.ImageViewer viewer =
                new com.bingbaihanji.soka.ui.view.ImageViewer();
        viewer.loadImage(bytes);
        viewer.requestFocus();
        Tab tab = new Tab(node.getName(), viewer);
        tab.setUserData(node.getFullPath());
        codeTabPane.getTabs().add(tab);
        codeTabPane.getSelectionModel().select(tab);
        statusBar.setFilePath(node.getFullPath());
        statusBar.clearTask();
    }

    private void showTextTab(FileTreeNode node, TabPane codeTabPane, String text, Workspace workspace,
                             AndroidXmlLinks links) {
        CodeArea codeArea = new CodeArea();
        codeArea.getStyleClass().add("code-editor");
        codeArea.setSyntaxDecorator(TextFileDecorator.instance());
        codeArea.setEditable(false);
        codeArea.setWrapText(config.decompiler().wrapText());
        LineNumberGutter.setEnabled(codeArea, true);
        codeArea.setText(text);
        codeArea.setFont(Font.font(config.theme().fontFamily(), config.theme().fontSize()));

        Tab tab = new Tab(node.getName(), codeArea);
        tab.setUserData(node.getFullPath());
        if (!links.isEmpty()) {
            CodeLinkHandler.installOffsets(codeArea, text, offset -> {
                var target = links.at(offset);
                if (target != null && !workspace.isClosed()) {
                    openClass.open(target, workspace, codeTabPane);
                }
            });
            tab.setOnClosed(e -> CodeLinkHandler.uninstall(codeArea));
        }
        codeTabPane.getTabs().add(tab);
        codeTabPane.getSelectionModel().select(tab);

        statusBar.setFilePath(node.getFullPath());
        statusBar.setEncoding("UTF-8");
        statusBar.clearTask();
    }

    /** 按完整路径查找已打开标签并切换选中 */
    private static boolean selectOpenTab(TabPane codeTabPane, String fullPath) {
        for (Tab tab : codeTabPane.getTabs()) {
            if (fullPath.equals(tab.getUserData())) {
                codeTabPane.getSelectionModel().select(tab);
                return true;
            }
        }
        return false;
    }

    /** 读取文件字节码(与 readClassBytes 逻辑一致,但不查 class 索引) */
    private byte[] readFileBytes(FileTreeNode node, Workspace workspace) throws IOException {
        byte[] bytes = WorkspaceByteReader.readNodeBytes(workspace, node, false);
        if (bytes != null) {
            return bytes;
        }
        bytes = node.resolveBytes();
        if (bytes != null) {
            return bytes;
        }
        if (!workspace.isArchive()) {
            File source = workspace.getSourceFile();
            return Files.readAllBytes(new File(source, node.getFullPath()).toPath());
        }
        return null;
    }

    /** 检测字节数组的文本编码并解码为字符串(支持 BOM UTF-8 UTF-16 ISO-8859-1 回退) */
    private static String decodeText(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF
                && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        if (bytes.length >= 2) {
            if ((bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
                return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16);
            }
            if ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
                return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
            }
        }
        try {
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.debug("UTF-8 解码失败,回退到 ISO-8859-1", e);
            return new String(bytes, StandardCharsets.ISO_8859_1);
        }
    }

    /** 资源类型对应的后台任务名与失败日志 */
    private enum ResourceKind {
        HEX("HexView-", "Hex 视图打开失败: {}"),
        IMAGE("ImageView-", "图片加载失败: {}"),
        TEXT("TextFile-", "读取文本资源失败: {}");

        private final String taskPrefix;
        private final String failureLog;

        ResourceKind(String taskPrefix, String failureLog) {
            this.taskPrefix = taskPrefix;
            this.failureLog = failureLog;
        }
    }
}
