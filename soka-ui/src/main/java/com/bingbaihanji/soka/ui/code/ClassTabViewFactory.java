package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.config.AppConfig;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.model.workspace.CodeMetadata;
import com.bingbaihanji.soka.model.comment.CommentScope;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.OpenFile;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.service.task.BackgroundTasks;
import com.bingbaihanji.soka.service.comment.CommentExportDecorator;
import com.bingbaihanji.soka.config.DecompilerOptions;
import com.bingbaihanji.soka.ui.workspace.WorkspaceTabManager;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.application.Platform;
import javafx.beans.value.ChangeListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.layout.VBox;
import jfx.incubator.scene.control.richtext.TextPos;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 代码标签页 UI 构建:加载/占位/真实标签创建、右键菜单、光标绑定与标签替换/移除
 *
 * @author bingbaihanji
 * @date 2026-06-17
 */
final class ClassTabViewFactory {

    /** 所属打开器,仅借用其配置/回调和状态清理方法,不重复持有标签页状态 */
    private final ClassTabOpener opener;

    ClassTabViewFactory(ClassTabOpener opener) {
        this.opener = opener;
    }

    /** 在 CodeEditorTab 上安装右键上下文菜单 */
    void installContextMenu(CodeEditorTab codeTab, FileTreeNode node, Workspace workspace,
                            OpenFile openFile, byte[] classBytes, CodeMetadata metadata) {
        CodeActionHandler handler = opener.codeActionHandler();
        if (handler == null) {
            return;
        }
        WorkspaceIndex index = workspace.getIndex();
        String workspaceHash = CommentScope.workspaceHash(workspace);
        String sourceHash = CommentExportDecorator.sourceHash(openFile.sourceCode());
        String optionsHash = DecompilerOptions.hash(
                DecompilerOptions.forEngine(opener.config(), openFile.engine()));
        CodeViewContext ctx = new CodeViewContext(workspace, node, openFile,
                classBytes, metadata, index, workspaceHash, sourceHash, optionsHash);
        var panel = codeTab.getCodeViewPanel();
        if (panel != null) {
            panel.installContextMenu(ctx, handler);
        }
    }

    /** 创建代码编辑器标签页 */
    CodeEditorTab createCodeEditorTab(OpenFile openFile, boolean lineNumbersEnabled,
                                      byte[] classBytes, CodeMetadata metadata,
                                      Consumer<CodeMetadata.Reference> onNavigate) {
        AppConfig config = opener.config();
        CodeEditorTab tab = new CodeEditorTab(
                openFile, opener.editorTheme(),
                config.theme().fontFamily(), config.theme().fontSize(),
                config.decompiler().wrapText(), lineNumbersEnabled,
                classBytes, metadata, onNavigate
        );
        CodeOnlyWindow.enableTabDrag(tab);
        // 设置分屏请求回调:在右侧新 cell 中打开同 class 的不同引擎
        tab.setOnSplitRequested(sourceTab -> {
            SplitEditorPane sep = sourceTab.getSplitEditorPane();
            if (sep == null || sep.activeCellCount() >= 3) {
                return;
            }
            Workspace ws = (Workspace) sourceTab.getProperties().get("workspace");
            FileTreeNode node = (FileTreeNode) sourceTab.getProperties().get("fileTreeNode");
            if (ws == null || node == null) {
                return;
            }
            // 使用与源 tab 相同的引擎
            DecompilerTypeEnum sameEngine = sourceTab.getOpenFile().engine();
            // 创建分屏 cell
            TabPane targetPane = sep.splitRight(sourceTab);
            if (targetPane == null) {
                targetPane = sep.allTabPanes().get(sep.activeCellCount() - 1);
            }
            opener.openClassTab(node, ws, targetPane, sameEngine, lineNumbersEnabled, true, false);
        });
        // 设置切换引擎回调:原地用新引擎重反编译
        tab.setOnSwitchEngine(newEngine -> {
            Workspace ws = (Workspace) tab.getProperties().get("workspace");
            FileTreeNode node = (FileTreeNode) tab.getProperties().get("fileTreeNode");
            if (ws == null || node == null) {
                return;
            }
            TabPane pane = tab.getSplitEditorPane() != null
                    ? tab.getSplitEditorPane().tabPaneFor(tab) : null;
            if (pane == null) {
                return;
            }
            opener.refreshCurrentClassTab(ws, pane, tab, newEngine, lineNumbersEnabled);
        });
        return tab;
    }

    CodeEditorTab createPendingCodeTab(TabPane codeTabPane, Tab loadingTab,
                                       FileTreeNode node, Workspace workspace,
                                       OpenFile pendingOpenFile, boolean lineNumbersEnabled,
                                       byte[] bytes, CodeMetadata metadata,
                                       Consumer<CodeMetadata.Reference> onNavigate,
                                       AtomicReference<Future<?>> taskRef,
                                       long requestId, boolean guarded) throws Exception {
        CompletableFuture<CodeEditorTab> created = new CompletableFuture<>();
        Platform.runLater(() -> {
            try {
                if (!opener.isRequestCurrent(requestId, guarded)) {
                    removeLoadingTab(codeTabPane, loadingTab);
                    created.complete(null);
                    return;
                }
                if (!ClassTabOpener.isTabOpen(codeTabPane, loadingTab)) {
                    opener.clearTaskIfCurrent(loadingTab);
                    created.complete(null);
                    return;
                }
                CodeEditorTab pendingTab = createCodeEditorTab(pendingOpenFile, lineNumbersEnabled,
                        bytes, metadata, onNavigate);
                pendingTab.setWorkspaceContext(workspace, node);
                pendingTab.setSourceReady(false);
                pendingTab.setOnClosed(e -> {
                    BackgroundTasks.cancel(taskRef.get());
                    opener.clearCurrentPendingTab(pendingTab);
                });
                boolean selected = loadingTab.isSelected();
                if (!replaceLoadingTab(codeTabPane, loadingTab, pendingTab)) {
                    created.complete(null);
                    return;
                }
                if (selected) {
                    codeTabPane.getSelectionModel().select(pendingTab);
                }
                Runnable onTabReady = opener.onTabReady();
                if (onTabReady != null) {
                    onTabReady.run();
                }
                StatusBar statusBar = opener.statusBar();
                statusBar.setFilePath(WorkspaceTabManager.formatClassPath(node.getFullPath()));
                statusBar.setEncoding("UTF-8");
                statusBar.setEngine(pendingOpenFile.engine().name());
                bindCaretPosition(pendingTab);
                installContextMenu(pendingTab, node, workspace, pendingOpenFile, bytes, metadata);
                created.complete(pendingTab);
            } catch (Exception e) {
                created.completeExceptionally(e);
            } catch (Error e) {
                created.completeExceptionally(e);
                throw e;
            }
        });
        try {
            return created.get(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw new RuntimeException(cause);
        } catch (TimeoutException e) {
            throw new RuntimeException("UI 线程繁忙,创建代码标签页超时,请稍后重试", e);
        }
    }

    Tab createLoadingTab(FileTreeNode node, DecompilerTypeEnum engine) {
        ProgressIndicator indicator = new ProgressIndicator();
        indicator.setMaxSize(28, 28);
        Label title = new Label(
                I18nUtil.getString("task.decompiling"));
        title.setStyle("-fx-text-fill: #d4d4d4; -fx-font-size: 14px; -fx-font-weight: bold;");
        Label detail = new Label(
                I18nUtil.getString("tab.decompiling.message", node.getFullPath()));
        detail.setWrapText(true);
        detail.setStyle("-fx-text-fill: #9aa7b0; -fx-font-size: 12px;");
        VBox content = new VBox(10, indicator, title, detail);
        content.setAlignment(Pos.CENTER);
        content.setPadding(new Insets(24));
        content.setStyle("-fx-background-color: #1e1e1e;");
        Tab tab = new Tab(ClassTabOpener.className(node) + " [" + engine.name() + "]");
        tab.setContent(content);
        return tab;
    }

    private boolean replaceLoadingTab(TabPane codeTabPane, Tab loadingTab, CodeEditorTab codeTab) {
        if (codeTabPane == null || loadingTab == null || codeTab == null) {
            return false;
        }
        int index = codeTabPane.getTabs().indexOf(loadingTab);
        if (index < 0) {
            return false;
        }
        loadingTab.setOnClosed(null);
        codeTabPane.getTabs().set(index, codeTab);
        opener.clearCurrentLoadingTab(loadingTab);
        return true;
    }

    void removeLoadingTab(TabPane codeTabPane, Tab loadingTab) {
        if (codeTabPane == null || loadingTab == null) {
            return;
        }
        loadingTab.setOnClosed(null);
        codeTabPane.getTabs().remove(loadingTab);
        opener.clearCurrentLoadingTab(loadingTab);
    }

    void removePendingTab(TabPane codeTabPane, CodeEditorTab pendingTab) {
        if (codeTabPane == null || pendingTab == null) {
            return;
        }
        pendingTab.setOnClosed(null);
        if (!pendingTab.isSourceReady()) {
            codeTabPane.getTabs().remove(pendingTab);
        }
        opener.clearCurrentPendingTab(pendingTab);
    }

    /** 绑定光标位置到状态栏(先移除旧监听器避免累积) */
    void bindCaretPosition(CodeEditorTab codeTab) {
        // JavaFX 的最后一个渲染单元可能仍持有 CodeArea, 监听器的强引用只保存在标签上.
        var position = codeTab.getCodeArea().caretPositionProperty();
        if (codeTab.getUserData() instanceof CaretBinding previous) {
            previous.position().removeListener(previous.weak());
        }
        ChangeListener<TextPos> listener = (obs, oldPos, newPos) -> {
            if (newPos != null) {
                opener.statusBar().setCursorPosition(newPos.index() + 1, newPos.offset() + 1);
            }
        };
        var weak = new javafx.beans.value.WeakChangeListener<>(listener);
        codeTab.setUserData(new CaretBinding(position, listener, weak));
        position.addListener(weak);
    }

    /** 编辑器重建时从原始位置属性解绑, 不在替换后的 CodeArea 上查找旧监听器. */
    private record CaretBinding(javafx.beans.value.ObservableValue<TextPos> position,
                                ChangeListener<TextPos> listener,
                                javafx.beans.value.WeakChangeListener<TextPos> weak) { }
}
