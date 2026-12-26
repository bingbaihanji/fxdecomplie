package com.bingbaihanji.soka.ui.workspace;

import com.bingbaihanji.soka.model.comment.CommentScope;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.rename.RenameService;
import com.bingbaihanji.soka.service.cache.CacheManager;
import com.bingbaihanji.soka.service.workspace.WorkspaceSessionRegistry;
import com.bingbaihanji.soka.ui.DialogHelper;
import com.bingbaihanji.soka.ui.code.StatusBar;
import com.bingbaihanji.soka.ui.code.CodeOnlyWindow;
import com.bingbaihanji.soka.service.reference.InheritanceReferenceIndexService;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 工作区标签页生命周期,负责关闭确认、资源释放与标签页右键菜单
 *
 * @author bingbaihanji
 * @date 2026-12-22
 */
final class WorkspaceTabLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceTabLifecycle.class);

    private WorkspaceTabLifecycle() {
        throw new AssertionError("utility class");
    }

    /** 关闭工作区时所需的外部状态快照(在操作发生时由调用方构造) */
    record CloseContext(
            TabPane outerTabPane,
            Map<Tab, WorkspaceView> workspaceViews,
            Map<Tab, WorkspaceToolWindowController.WorkspaceTools> workspaceTools,
            StatusBar statusBar,
            CacheManager cacheManager,
            WorkspaceSessionRegistry workspaceSessions,
            Supplier<Tab> welcomeTabFactory
    ) {
    }

    /** 关闭指定工作区标签页并释放相关资源 */
    static void closeWorkspaceTab(Tab tab, CloseContext ctx) {
        cleanupClosedWorkspace(tab, ctx);
        ctx.outerTabPane().getTabs().remove(tab);
    }

    /** 用户请求关闭指定工作区标签页,关闭前执行统一确认逻辑 */
    static void requestCloseWorkspaceTab(Tab tab, CloseContext ctx, Consumer<Tab> closeAction) {
        if (tab == null || !ctx.workspaceViews().containsKey(tab)) {
            return;
        }
        if (confirmWorkspaceClose(ctx.outerTabPane())) {
            closeAction.accept(tab);
        }
    }

    /** 关闭除 keepTab 外的所有工作区标签页 */
    static void closeOtherWorkspaces(Tab keepTab, CloseContext ctx, Consumer<Tab> closeAction) {
        ctx.outerTabPane().getTabs().stream()
                .filter(tab -> tab != keepTab)
                .toList()
                .forEach(closeAction);
    }

    /** 用户请求关闭除 keepTab 外的所有工作区标签页,关闭前执行一次统一确认逻辑 */
    static void requestCloseOtherWorkspaces(Tab keepTab, CloseContext ctx, Consumer<Tab> closeAction) {
        var targets = ctx.outerTabPane().getTabs().stream()
                .filter(tab -> tab != keepTab && ctx.workspaceViews().containsKey(tab))
                .toList();
        if (targets.isEmpty()) {
            return;
        }
        if (confirmWorkspaceClose(ctx.outerTabPane())) {
            targets.forEach(closeAction);
        }
    }

    /** 关闭工作区前弹出确认对话框 */
    static boolean confirmWorkspaceClose(TabPane outerTabPane) {
        Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
        alert.setTitle(I18nUtil.getString("workspace.close.title"));
        alert.setHeaderText(null);
        alert.setContentText(I18nUtil.getString("workspace.close.message"));
        var scene = outerTabPane.getScene();
        if (scene != null && scene.getWindow() != null) {
            alert.initOwner(scene.getWindow());
        }
        DialogHelper.applyNativeStyle(alert);
        var result = alert.showAndWait();
        return result.isPresent() && result.get() == ButtonType.OK;
    }

    /** 为工作区标签页设置右键上下文菜单 */
    static void setupWorkspaceTabContextMenu(Tab tab, Workspace workspace, TabPane outerTabPane,
                                             Consumer<Tab> requestCloseTab, Consumer<Tab> closeTab,
                                             BooleanSupplier confirmClose) {
        ContextMenu menu = new ContextMenu();

        MenuItem close = new MenuItem(I18nUtil.getString("tab.close"));
        close.setOnAction(e -> requestCloseTab.accept(tab));

        MenuItem closeOthers = new MenuItem(I18nUtil.getString("tab.closeOthers"));
        closeOthers.setOnAction(e -> {
            if (!confirmClose.getAsBoolean()) {
                return;
            }
            for (Tab t : new ArrayList<>(outerTabPane.getTabs())) {
                if (t != tab && !isWelcomeTab(t)) {
                    closeTab.accept(t);
                }
            }
        });

        MenuItem closeAll = new MenuItem(I18nUtil.getString("tab.closeAll"));
        closeAll.setOnAction(e -> {
            if (!confirmClose.getAsBoolean()) {
                return;
            }
            for (Tab t : new ArrayList<>(outerTabPane.getTabs())) {
                if (!isWelcomeTab(t)) {
                    closeTab.accept(t);
                }
            }
        });

        MenuItem copyPath = new MenuItem(I18nUtil.getString("tab.copyPath"));
        copyPath.setOnAction(e -> {
            ClipboardContent cc = new ClipboardContent();
            cc.putString(workspace.getSourceFile().getAbsolutePath());
            Clipboard.getSystemClipboard().setContent(cc);
        });

        MenuItem showInExplorer = new MenuItem(I18nUtil.getString("tab.showInExplorer"));
        showInExplorer.setOnAction(e -> {
            try {
                if (!java.awt.Desktop.isDesktopSupported()) {
                    return;
                }
                java.io.File file = workspace.getSourceFile();
                java.awt.Desktop.getDesktop().open(
                        file.isFile() ? file.getParentFile() : file);
            } catch (IOException ex) {
                log.warn("无法打开资源管理器", ex);
            }
        });

        menu.getItems().addAll(close, closeOthers, closeAll,
                new SeparatorMenuItem(), copyPath, showInExplorer);

        tab.setContextMenu(menu);
    }

    /** 清理已关闭的工作区 */
    static void cleanupClosedWorkspace(Tab tab, CloseContext ctx) {
        if (!ctx.workspaceViews().containsKey(tab)) {
            return;
        }
        WorkspaceView view = ctx.workspaceViews().remove(tab);
        ctx.workspaceTools().remove(tab);

        // 清理内部代码标签页,释放内存,阻止已排队的 Platform.runLater 继续操作
        if (view != null) {
            view.navigationService().clear();
            CodeOnlyWindow.releaseWorkspace(view.workspace());
            InheritanceReferenceIndexService.invalidate(view.workspace());
            for (TabPane pane : view.splitEditorPane().allTabPanes()) {
                CodeOnlyWindow.releaseTabs(pane, null);
                pane.getSelectionModel().clearSelection();
            }
            // 释放该工作区占用的 RenameService 内存缓存与锁条目
            RenameService.cleanupWorkspace(CommentScope.workspaceHash(view.workspace()));
            CacheManager manager = ctx.cacheManager();
            if (manager != null) {
                manager.onWorkspaceClosed(view.workspace());
            }
            if (ctx.workspaceSessions() != null) {
                ctx.workspaceSessions().unregister(view.workspace());
            }
            view.workspace().close();
        }

        if (ctx.workspaceViews().isEmpty()) {
            ctx.statusBar().clear();
            if (ctx.outerTabPane().getTabs().stream().noneMatch(WorkspaceTabLifecycle::isWelcomeTab)) {
                ctx.outerTabPane().getTabs().add(ctx.welcomeTabFactory().get());
            }
        }
    }

    /** 判断标签页是否为欢迎页 */
    static boolean isWelcomeTab(Tab tab) {
        return Boolean.TRUE.equals(tab.getProperties().get("welcome"));
    }
}
