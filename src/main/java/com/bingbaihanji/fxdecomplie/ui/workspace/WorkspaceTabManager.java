package com.bingbaihanji.fxdecomplie.ui.workspace;

import com.bingbaihanji.fxdecomplie.config.AppConfig;
import com.bingbaihanji.fxdecomplie.model.workspace.FileTreeNode;
import com.bingbaihanji.fxdecomplie.model.workspace.Workspace;
import com.bingbaihanji.fxdecomplie.service.cache.CacheManager;
import com.bingbaihanji.fxdecomplie.service.workspace.WorkspaceSessionRegistry;
import com.bingbaihanji.fxdecomplie.ui.code.CodeEditorTab;
import com.bingbaihanji.fxdecomplie.ui.code.StatusBar;
import com.bingbaihanji.fxdecomplie.ui.theme.VsCodeThemeLoader;
import com.bingbaihanji.fxdecomplie.util.i18n.I18nUtil;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TreeItem;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 管理外层 TabPane 中工作区标签页的创建和销毁
 *
 * @author bingbaihanji
 * @date 2026-06-17
 */
public final class WorkspaceTabManager {

    /** 外层标签页 */
    private final TabPane outerTabPane;

    /** 状态栏 */
    private final StatusBar statusBar;

    /** 标签页 → 工作区视图映射 */
    private final Map<Tab, WorkspaceView> workspaceViews = new HashMap<>();

    /** 工作区标签页 → 底部工具窗口状态 */
    private final Map<Tab, WorkspaceToolWindowController.WorkspaceTools> workspaceTools = new HashMap<>();

    /** 由 MainWindow 注入，用于工作区关闭时释放搜索快照 */
    private volatile CacheManager cacheManager;

    /** UI 与 MCP 共享的工作区会话注册表 */
    private volatile WorkspaceSessionRegistry workspaceSessions;

    /** 欢迎页动作 */
    private WelcomeActions welcomeActions = WelcomeActions.empty();

    /** 当前引擎显示名 */
    private String currentEngineName = "";

    /** 拖放配置(用于主窗口安装代码标签拖拽处理器) */
    private AppConfig dragDropConfig;

    private VsCodeThemeLoader.ThemeData dragDropTheme;

    /** 内层代码标签切换回调(工具栏刷新等) */
    private Runnable onActiveTabChange;

    /** 构造工作区标签页管理器 */
    public WorkspaceTabManager(TabPane outerTabPane, StatusBar statusBar) {
        this.outerTabPane = outerTabPane;
        this.statusBar = statusBar;
    }

    /** 格式化类路径显示(/ → &gt;,去 .class 后缀) */
    public static String formatClassPath(String fullPath) {
        String display = fullPath.replace('/', '>').replace('\\', '>');
        return display.endsWith(".class")
                ? display.substring(0, display.length() - 6)
                : display;
    }

    /** 格式化最近文件路径显示(文件名 + 完整路径) */
    private static String recentDisplay(String path) {
        if (path == null || path.isBlank()) {
            return "";
        }
        String name = new File(path).getName();
        return name.isBlank() ? path : name + "    " + path;
    }

    /** 设置内层代码标签页切换回调(用于工具栏状态刷新等) */
    public void setOnActiveTabChange(Runnable callback) {
        this.onActiveTabChange = callback;
    }

    /** 注入共享工作区会话注册表 */
    public void setWorkspaceSessions(WorkspaceSessionRegistry registry) {
        this.workspaceSessions = registry;
    }

    /** 设置拖放配置,用于在 workspace 代码标签页面板安装跨窗口拖拽支持 */
    /** 注入缓存入口；工作区关闭时释放该工作区搜索快照 */
    public void setCacheManager(CacheManager cacheManager) {
        this.cacheManager = cacheManager;
    }

    public void setDragDropConfig(AppConfig config, VsCodeThemeLoader.ThemeData theme) {
        this.dragDropConfig = config;
        this.dragDropTheme = theme;
    }

    /** 获取所有工作区视图映射(标签页到 WorkspaceView) */
    public Map<Tab, WorkspaceView> getWorkspaceViews() {
        return workspaceViews;
    }

    /** 设置欢迎页动作回调并刷新欢迎页内容 */
    public void setWelcomeActions(WelcomeActions welcomeActions) {
        this.welcomeActions = welcomeActions == null ? WelcomeActions.empty() : welcomeActions;
        refreshWelcomeTab();
    }

    /** 更新当前反编译引擎名称并同步到状态栏 */
    public void setCurrentEngineName(String currentEngineName) {
        this.currentEngineName = currentEngineName == null ? "" : currentEngineName;
        statusBar.setEngine(this.currentEngineName);
    }

    /**
     * 添加工作区标签页(简化版,不含查找使用/搜索包/十六进制查看回调)
     *
     * @param workspace       工作区
     * @param onClassClick    点击类节点时的回调
     * @param onTextFileClick 点击文本文件节点时的回调
     */
    public void addWorkspaceTab(Workspace workspace,
                                BiConsumer<FileTreeNode, TabPane> onClassClick,
                                BiConsumer<FileTreeNode, TabPane> onTextFileClick) {
        addWorkspaceTab(workspace, onClassClick, onTextFileClick, item -> {
        });
    }

    /**
     * 添加工作区标签页(含导出回调,不含查找使用/搜索包/十六进制查看回调)
     *
     * @param workspace       工作区
     * @param onClassClick    点击类节点时的回调
     * @param onTextFileClick 点击文本文件节点时的回调
     * @param onExportNode    导出当前树节点的回调
     */
    public void addWorkspaceTab(Workspace workspace,
                                BiConsumer<FileTreeNode, TabPane> onClassClick,
                                BiConsumer<FileTreeNode, TabPane> onTextFileClick,
                                TreeItemAction onExportNode) {
        addWorkspaceTab(workspace, onClassClick, onTextFileClick, onExportNode,
                node -> {
                }, node -> {
                }, (node, pane) -> {
                });
    }

    /**
     * 添加工作区标签页(完整版,包含所有回调)
     *
     * @param workspace       工作区
     * @param onClassClick    点击类节点时的回调
     * @param onTextFileClick 点击文本文件节点时的回调
     * @param onExportNode    导出当前树节点的回调
     * @param onFindUsage     查找使用回调
     * @param onSearchPackage 搜索当前包回调
     * @param onHexClick      十六进制查看回调
     */
    public void addWorkspaceTab(Workspace workspace,
                                BiConsumer<FileTreeNode, TabPane> onClassClick,
                                BiConsumer<FileTreeNode, TabPane> onTextFileClick,
                                TreeItemAction onExportNode,
                                Consumer<FileTreeNode> onFindUsage,
                                Consumer<FileTreeNode> onSearchPackage,
                                BiConsumer<FileTreeNode, TabPane> onHexClick) {
        removeWelcomeTab();

        WorkspaceTabViewFactory.CreatedTab created = WorkspaceTabViewFactory.create(
                workspace, dragDropConfig, dragDropTheme, statusBar,
                newTab -> {
                    updateStatusForCodeTab(newTab);
                    if (onActiveTabChange != null) {
                        onActiveTabChange.run();
                    }
                },
                onClassClick, onTextFileClick, onExportNode, onFindUsage, onSearchPackage, onHexClick);
        Tab tab = created.tab();
        WorkspaceToolWindowController.WorkspaceTools tools = created.tools();

        WorkspaceTabLifecycle.setupWorkspaceTabContextMenu(tab, workspace, outerTabPane,
                this::requestCloseWorkspaceTab, this::closeWorkspaceTab,
                () -> WorkspaceTabLifecycle.confirmWorkspaceClose(outerTabPane));
        tools.outlineTab.setOnClosed(e ->
                WorkspaceToolWindowController.hideToolWindowIfEmpty(tab, workspaceTools));
        tools.inheritanceTab.setOnClosed(e ->
                WorkspaceToolWindowController.hideToolWindowIfEmpty(tab, workspaceTools));
        tools.commentsTab.setOnClosed(e ->
                WorkspaceToolWindowController.hideToolWindowIfEmpty(tab, workspaceTools));
        workspaceViews.put(tab, created.view());
        workspaceTools.put(tab, tools);
        tab.setOnCloseRequest(event -> {
            if (!WorkspaceTabLifecycle.confirmWorkspaceClose(outerTabPane)) {
                event.consume();
            }
        });
        tab.setOnClosed(event ->
                WorkspaceTabLifecycle.cleanupClosedWorkspace(tab, lifecycleContext()));

        outerTabPane.getTabs().add(tab);
        outerTabPane.getSelectionModel().select(tab);
        statusBar.setFilePath(workspace.getSourceFile().getAbsolutePath());
        statusBar.setEngine(currentEngineName);
    }

    /** 关闭指定工作区标签页并释放相关资源 */
    public void closeWorkspaceTab(Tab tab) {
        WorkspaceTabLifecycle.closeWorkspaceTab(tab, lifecycleContext());
    }

    /** 用户请求关闭指定工作区标签页,关闭前执行统一确认逻辑 */
    public void requestCloseWorkspaceTab(Tab tab) {
        WorkspaceTabLifecycle.requestCloseWorkspaceTab(tab, lifecycleContext(), this::closeWorkspaceTab);
    }

    /** 关闭除 keepTab 外的所有工作区标签页 */
    public void closeOtherWorkspaces(Tab keepTab) {
        WorkspaceTabLifecycle.closeOtherWorkspaces(keepTab, lifecycleContext(), this::closeWorkspaceTab);
    }

    /** 用户请求关闭除 keepTab 外的所有工作区标签页,关闭前执行一次统一确认逻辑 */
    public void requestCloseOtherWorkspaces(Tab keepTab) {
        WorkspaceTabLifecycle.requestCloseOtherWorkspaces(keepTab, lifecycleContext(),
                this::closeWorkspaceTab);
    }

    /** 获取当前选中标签页对应的工作区视图,无选中时返回 null */
    public WorkspaceView currentWorkspaceView() {
        Tab selected = outerTabPane.getSelectionModel().getSelectedItem();
        return selected == null ? null : workspaceViews.get(selected);
    }

    /** 检查工作区视图是否仍然活跃(未被用户关闭),用于防止对已释放 UI 的操作 */
    public boolean isWorkspaceActive(WorkspaceView view) {
        return view != null && workspaceViews.containsKey(view.workspaceTab());
    }

    /** 获取当前工作区中选中的代码编辑标签页,无选中时返回 null */
    public CodeEditorTab currentCodeTab() {
        WorkspaceView view = currentWorkspaceView();
        if (view == null) {
            return null;
        }
        return view.splitEditorPane().currentCodeTab();
    }

    /** 根据指定标签页的工作区状态更新状态栏(文件路径 编码 引擎 光标位置) */
    public void updateStatusForWorkspace(Tab tab) {
        WorkspaceView view = tab == null ? null : workspaceViews.get(tab);
        if (view == null) {
            statusBar.clear();
            return;
        }
        var codeSelected = view.splitEditorPane().currentCodeTab();
        if (codeSelected != null) {
            CodeEditorTab codeTab = codeSelected;
            statusBar.setFilePath(formatClassPath(codeTab.getOpenFile().fullPath()));
            statusBar.setEncoding("UTF-8");
            statusBar.setEngine(codeTab.getOpenFile().engine().name());
            var codeArea = codeTab.getCodeArea();
            if (codeArea == null) {
                return;
            }
            var caret = codeArea.getCaretPosition();
            statusBar.setCursorPosition(caret.index() + 1, caret.offset() + 1);
        }
    }

    /** 当没有工作区标签页时显示欢迎页 */
    public void showWelcomeTabIfEmpty() {
        if (outerTabPane.getTabs().isEmpty()) {
            outerTabPane.getTabs().add(createWelcomeTab());
        }
    }

    /** 刷新欢迎页内容 */
    private void refreshWelcomeTab() {
        for (Tab tab : outerTabPane.getTabs()) {
            if (!workspaceViews.containsKey(tab)) {
                tab.setContent(createWelcomeContent());
                return;
            }
        }
    }

    /** 折叠当前工作区文件树 */
    public void collapseTreeInCurrentWorkspace() {
        WorkspaceView view = currentWorkspaceView();
        if (view != null) {
            TreeItem<FileTreeNode> root = view.treeView().getRoot();
            if (root != null) {
                WorkspaceTreeNavigator.collapseAll(root);
                root.setExpanded(true);
            }
        }
    }

    /** 显示当前工作区的大纲工具窗口 */
    public void showOutlineToolWindow() {
        WorkspaceToolWindowController.showToolWindow(
                WorkspaceToolWindowController.ToolTab.OUTLINE, outerTabPane, workspaceTools);
    }

    /** 显示当前工作区的继承工具窗口 */
    public void showInheritanceToolWindow() {
        WorkspaceToolWindowController.showToolWindow(
                WorkspaceToolWindowController.ToolTab.INHERITANCE, outerTabPane, workspaceTools);
    }

    /** 显示当前工作区的注释工具窗口 */
    public void showCommentsToolWindow() {
        WorkspaceToolWindowController.showToolWindow(
                WorkspaceToolWindowController.ToolTab.COMMENTS, outerTabPane, workspaceTools);
    }

    /** 刷新当前工作区中指定类和引擎的注释列表(用于注释增删后即时更新) */
    public void refreshCommentListFor(Workspace workspace, String className) {
        WorkspaceToolWindowController.refreshCommentListFor(
                workspace, className, outerTabPane, workspaceTools, workspaceViews);
    }

    /** 隐藏当前工作区底部工具窗口,但保留其中的标签页状态不关闭 */
    public void hideBottomToolWindow() {
        WorkspaceToolWindowController.hideBottomToolWindow(outerTabPane, workspaceTools);
    }

    /** 重新打开最近关闭的标签页 */
    public void reopenLastClosedTab() {
        WorkspaceView view = currentWorkspaceView();
        if (view != null) {
            view.splitEditorPane().reopenLastClosedTab();
        }
    }

    private void updateStatusForCodeTab(Tab tab) {
        if (tab instanceof CodeEditorTab codeTab) {
            statusBar.setFilePath(formatClassPath(codeTab.getOpenFile().fullPath()));
            statusBar.setEncoding("UTF-8");
            statusBar.setEngine(codeTab.getOpenFile().engine().name());
            var codeArea = codeTab.getCodeArea();
            if (codeArea == null) {
                return;
            }
            var caret = codeArea.getCaretPosition();
            // caret 可能在 CodeArea 初始布局完成前为 null
            if (caret == null) {
                return;
            }
            statusBar.setCursorPosition(caret.index() + 1, caret.offset() + 1);
        }
    }

    /** 构造本次关闭操作所需的生命周期上下文(在操作发生时读取最新注入的服务) */
    private WorkspaceTabLifecycle.CloseContext lifecycleContext() {
        return new WorkspaceTabLifecycle.CloseContext(outerTabPane, workspaceViews, workspaceTools,
                statusBar, cacheManager, workspaceSessions, this::createWelcomeTab);
    }

    /** 移除欢迎标签页 */
    private void removeWelcomeTab() {
        outerTabPane.getTabs().removeIf(tab -> !workspaceViews.containsKey(tab));
    }

    /** 创建欢迎标签页 */
    private Tab createWelcomeTab() {
        Tab tab = new Tab(I18nUtil.getString("tab.welcome"), createWelcomeContent());
        tab.getProperties().put("welcome", true);
        tab.setClosable(false);
        return tab;
    }

    private Node createWelcomeContent() {
        Label title = new Label(I18nUtil.getString("welcome.title"));
        title.getStyleClass().add("welcome-title");

        Label subtitle = new Label(I18nUtil.getString("welcome.subtitle"));
        subtitle.getStyleClass().add("welcome-subtitle");

        Button openFile = new Button(I18nUtil.getString("welcome.openFile"));
        openFile.setOnAction(e -> welcomeActions.openFile().run());
        Button openDir = new Button(I18nUtil.getString("welcome.openDir"));
        openDir.setOnAction(e -> welcomeActions.openDirectory().run());
        Button openProject = new Button(I18nUtil.getString("welcome.openProject"));
        openProject.setOnAction(e -> welcomeActions.openProject().run());
        FlowPane actions = new FlowPane(8, 8, openFile, openDir, openProject);
        actions.getStyleClass().add("welcome-actions");

        // 最近打开
        VBox recentBox = new VBox(4);
        recentBox.getStyleClass().add("welcome-recent");
        Label recentTitle = new Label(I18nUtil.getString("welcome.recent"));
        recentTitle.getStyleClass().add("welcome-section-title");
        recentBox.getChildren().add(recentTitle);
        List<String> recentFiles = welcomeActions.recentFiles();
        if (recentFiles == null || recentFiles.isEmpty()) {
            Label empty = new Label(I18nUtil.getString("welcome.recent.empty"));
            empty.getStyleClass().add("welcome-muted");
            recentBox.getChildren().add(empty);
        } else {
            recentFiles.stream().limit(8).forEach(path -> {
                Button recent = new Button(recentDisplay(path));
                recent.getStyleClass().add("welcome-recent-button");
                recent.setMaxWidth(Double.MAX_VALUE);
                recent.setOnAction(e -> welcomeActions.openRecent().accept(path));
                recentBox.getChildren().add(recent);
            });
        }

        Label drop = new Label(I18nUtil.getString("welcome.dropHint"));
        drop.getStyleClass().add("welcome-muted");

        VBox panel = new VBox(14, title, subtitle, actions, recentBox, drop);
        panel.getStyleClass().add("welcome-panel");
        panel.setMaxWidth(720);

        StackPane content = new StackPane(panel);
        content.getStyleClass().add("empty-state");
        StackPane.setAlignment(panel, Pos.CENTER);
        return content;
    }

    /**
     * 在文件树中递归查找并选中有指定完整路径的节点
     *
     * @param fullPath 目标文件完整内部路径
     * @return 找到并选中返回 true,否则 false
     */
    public boolean selectTreeNodeByPath(String fullPath) {
        return WorkspaceTreeNavigator.selectTreeNodeByPath(fullPath, outerTabPane, workspaceViews);
    }

    @FunctionalInterface
    public interface TreeItemAction {

        void accept(TreeItem<FileTreeNode> item);
    }

    /** 欢迎页动作回调集合,封装打开文件/目录/项目及最近文件列表的操作 */
    public record WelcomeActions(
            Runnable openFile,
            Runnable openDirectory,
            Runnable openProject,
            List<String> recentFiles,
            Consumer<String> openRecent
    ) {

        public WelcomeActions {
            openFile = openFile == null ? () -> {
            } : openFile;
            openDirectory = openDirectory == null ? () -> {
            } : openDirectory;
            openProject = openProject == null ? () -> {
            } : openProject;
            recentFiles = recentFiles == null ? List.of() : List.copyOf(recentFiles);
            openRecent = openRecent == null ? path -> {
            } : openRecent;
        }

        /** 返回一个所有回调均为空操作的默认实例 */
        public static WelcomeActions empty() {
            return new WelcomeActions(null, null, null, List.of(), null);
        }
    }
}
