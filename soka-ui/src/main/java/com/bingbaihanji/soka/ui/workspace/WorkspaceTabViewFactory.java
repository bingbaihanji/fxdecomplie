package com.bingbaihanji.soka.ui.workspace;

import com.bingbaihanji.soka.config.AppConfig;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.AndroidXmlLinks;
import com.bingbaihanji.soka.service.android.AndroidResourceService;
import com.bingbaihanji.soka.service.android.AndroidXmlService;
import com.bingbaihanji.soka.model.workspace.WorkspaceKind;
import com.bingbaihanji.soka.service.workspace.NavigationService;
import com.bingbaihanji.soka.service.reference.InheritanceReferenceIndexService;
import com.bingbaihanji.soka.ui.android.ApkInfoView;
import com.bingbaihanji.soka.ui.code.CodeEditorTab;
import com.bingbaihanji.soka.ui.code.SplitEditorPane;
import com.bingbaihanji.soka.ui.code.StatusBar;
import com.bingbaihanji.soka.ui.comment.CommentListPane;
import com.bingbaihanji.soka.ui.inheritance.InheritanceReferencePane;
import com.bingbaihanji.soka.ui.outline.OutlinePane;
import com.bingbaihanji.soka.ui.theme.VsCodeThemeLoader;
import com.bingbaihanji.soka.ui.tree.FileTreeModelConverter;
import com.bingbaihanji.soka.ui.tree.FileTreeView;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.geometry.Orientation;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TreeItem;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * 构建工作区标签页的 UI 内容,包括文件树、分屏编辑器、底部工具窗口与标签页监听绑定
 *
 * @author bingbaihanji
 * @date 2026-12-22
 */
final class WorkspaceTabViewFactory {

    /** 编辑区上下分割条的实际鼠标命中高度 */
    private static final double EDITOR_DIVIDER_HIT_HEIGHT = 12.0;

    /** 编辑区最小保留高度,避免底部工具窗口拖得过高 */
    private static final double MIN_EDITOR_HEIGHT = 160.0;

    /** 底部工具窗口最小保留高度 */
    private static final double MIN_TOOL_WINDOW_HEIGHT = 120.0;

    private WorkspaceTabViewFactory() {
        throw new AssertionError("utility class");
    }

    /** 新建工作区标签页时产生的 UI 组件集合 */
    record CreatedTab(Tab tab,
                      WorkspaceView view,
                      WorkspaceToolWindowController.WorkspaceTools tools) {
    }

    static CreatedTab create(Workspace workspace,
                             AppConfig dragDropConfig,
                             VsCodeThemeLoader.ThemeData dragDropTheme,
                             StatusBar statusBar,
                             Consumer<Tab> onCodeTabSelected,
                             BiConsumer<FileTreeNode, TabPane> onClassClick,
                             BiConsumer<FileTreeNode, TabPane> onTextFileClick,
                             WorkspaceTabManager.TreeItemAction onExportNode,
                             Consumer<FileTreeNode> onFindUsage,
                             Consumer<FileTreeNode> onSearchPackage,
                             BiConsumer<FileTreeNode, TabPane> onHexClick) {
        FileTreeView treeView = new FileTreeView(FileTreeModelConverter.toTreeItem(workspace.getTreeRoot()));
        treeView.setPrefWidth(280);
        NavigationService navigationService = new NavigationService();

        // 分屏编辑器(1-3 个并排 TabPane)
        SplitEditorPane splitEditorPane = new SplitEditorPane(dragDropConfig, dragDropTheme);
        splitEditorPane.getProperties().put(NavigationService.class, navigationService);
        splitEditorPane.setOnReopenClosedTab(fullPath -> {
            FileTreeNode node = workspace.findNodeByPath(fullPath);
            if (node != null) {
                onClassClick.accept(node, splitEditorPane.primaryTabPane());
            }
        });
        TabPane codeTabPane = splitEditorPane.primaryTabPane();
        codeTabPane.setTabClosingPolicy(TabPane.TabClosingPolicy.ALL_TABS);
        codeTabPane.getSelectionModel().selectedItemProperty().addListener(
                (obs, oldTab, newTab) -> onCodeTabSelected.accept(newTab)
        );

        treeView.setOnMouseClicked(e -> {
            if (e.getButton() != javafx.scene.input.MouseButton.PRIMARY || e.getClickCount() != 1) {
                return;
            }
            TreeItem<FileTreeNode> item = treeView.getSelectionModel().getSelectedItem();
            openTreeItem(item, workspace, codeTabPane, navigationService, onClassClick, onTextFileClick, onHexClick);
        });
        treeView.setOnKeyPressed(e -> {
            if (e.getCode() == javafx.scene.input.KeyCode.ENTER) {
                TreeItem<FileTreeNode> item = treeView.getSelectionModel().getSelectedItem();
                openTreeItem(item, workspace, codeTabPane, navigationService, onClassClick, onTextFileClick, onHexClick);
                e.consume();
            }
        });
        TreeContextMenuHelper.installTreeContextMenu(treeView, workspace, codeTabPane, navigationService,
                onClassClick, onTextFileClick, onExportNode,
                onFindUsage, onSearchPackage, onHexClick);

        OutlinePane outlinePane = new OutlinePane();
        InheritanceReferencePane inheritancePane = new InheritanceReferencePane();
        CommentListPane commentListPane = new CommentListPane();

        javafx.scene.control.Tab outlineTab = new javafx.scene.control.Tab(I18nUtil.getString("tab.outline"), outlinePane);
        outlineTab.setClosable(true);
        javafx.scene.control.Tab inheritTab = new javafx.scene.control.Tab(I18nUtil.getString("tab.inheritance"), inheritancePane);
        inheritTab.setClosable(true);
        javafx.scene.control.Tab commentsTab = new javafx.scene.control.Tab(I18nUtil.getString("tab.comments"), commentListPane);
        commentsTab.setClosable(true);

        TabPane sideTabPane = new TabPane();
        sideTabPane.getStyleClass().add("bottom-tool-window");
        sideTabPane.setTabClosingPolicy(TabPane.TabClosingPolicy.ALL_TABS);
        sideTabPane.getTabs().addAll(outlineTab, inheritTab, commentsTab);
        sideTabPane.getSelectionModel().select(outlineTab);
        sideTabPane.setMinHeight(0);
        sideTabPane.setPrefHeight(228);
        sideTabPane.setMaxHeight(Double.MAX_VALUE);

        SplitPane editorSplitPane = new SplitPane();
        editorSplitPane.getStyleClass().add("editor-split-pane");
        editorSplitPane.setOrientation(Orientation.VERTICAL);
        Region resizeHandle = createBottomToolResizeHandle(editorSplitPane);
        VBox bottomToolContainer = new VBox(resizeHandle, sideTabPane);
        bottomToolContainer.getStyleClass().add("bottom-tool-container");
        bottomToolContainer.setMinHeight(MIN_TOOL_WINDOW_HEIGHT);
        bottomToolContainer.setPrefHeight(240);
        bottomToolContainer.setMaxHeight(Double.MAX_VALUE);
        VBox.setVgrow(sideTabPane, Priority.ALWAYS);
        editorSplitPane.getItems().addAll(splitEditorPane, bottomToolContainer);
        editorSplitPane.setDividerPositions(0.72);

        SplitPane splitPane = new SplitPane(treeView, editorSplitPane);
        splitPane.setDividerPositions(0.25);

        Runnable refreshActiveTool = () -> refreshActiveToolIfVisible(workspace, codeTabPane,
                sideTabPane, editorSplitPane, bottomToolContainer,
                outlinePane, inheritancePane, commentListPane);

        // 代码标签页切换时只更新当前可见且选中的工具面板
        codeTabPane.getSelectionModel().selectedItemProperty().addListener((obs, oldTab, newTab) -> {
            if (newTab instanceof CodeEditorTab codeTab) {
                codeTab.setOnContentUpdated(() -> {
                    if (codeTabPane.getSelectionModel().getSelectedItem() == codeTab) {
                        refreshActiveTool.run();
                    }
                });
            }
            refreshActiveTool.run();
        });

        sideTabPane.getSelectionModel().selectedItemProperty().addListener((obs, oldTab, newTab) -> {
            if (newTab != null) {
                refreshActiveTool.run();
            }
        });

        // 绑定大纲点击跳转
        outlinePane.setJumpHandler(line -> {
            CodeEditorTab codeTab = getCurrentCodeTab(codeTabPane);
            if (codeTab != null) {
                var area = codeTab.getCodeArea();
                area.select(jfx.incubator.scene.control.richtext.TextPos.ofLeading(line - 1, 0),
                        jfx.incubator.scene.control.richtext.TextPos.ofLeading(line - 1, 0));
                area.requestFocus();
            }
        });

        // 绑定大纲跨类导航(接口方法 → 实现类)
        outlinePane.setNavigateHandler((classPath, methodName, className) -> {
            FileTreeNode target = workspace.findNodeByPath(classPath);
            if (target == null && workspace.getIndex() != null) {
                // 通过类内部名称查找
                String internalName = classPath;
                if (internalName.endsWith(".class")) {
                    internalName = internalName.substring(0, internalName.length() - 6);
                }
                var entry = workspace.getIndex().findClass(internalName.replace('\\', '/'));
                if (entry != null) {
                    target = workspace.findNodeByPath(entry.fullPath());
                }
            }
            if (target == null) {
                target = WorkspaceTreeNavigator.findClassNode(treeView.getRoot(), classPath);
            }
            if (target != null) {
                onClassClick.accept(target, codeTabPane);
            } else {
                statusBar.setFilePath(I18nUtil.getString("status.locateFailed", className));
            }
        });

        // 绑定继承引用刷新按钮
        inheritancePane.setRefreshAction(() -> {
            InheritanceReferenceIndexService.invalidate(workspace);
            WorkspaceToolWindowController.refreshInheritanceForCurrentSelection(
                    workspace, codeTabPane, inheritancePane);
        });

        // 绑定继承引用双击打开
        inheritancePane.setOpenHandler(node -> {
            FileTreeNode target = workspace.findNodeByPath(node.fullPath());
            if (target == null && workspace.getIndex() != null) {
                var entry = workspace.getIndex().findClass(node.className());
                if (entry != null) {
                    target = workspace.findNodeByPath(entry.fullPath());
                }
            }
            if (target == null) {
                target = WorkspaceTreeNavigator.findClassNode(treeView.getRoot(), node.className());
            }
            if (target != null) {
                onClassClick.accept(target, codeTabPane);
            } else {
                statusBar.setFilePath(I18nUtil.getString("status.locateFailed", node.className()));
            }
        });

        // 绑定注释面板回调
        commentListPane.setOnJumpToLine(line -> {
            CodeEditorTab codeTab = getCurrentCodeTab(codeTabPane);
            if (codeTab != null) {
                var area = codeTab.getCodeArea();
                area.select(jfx.incubator.scene.control.richtext.TextPos.ofLeading(line - 1, 0),
                        jfx.incubator.scene.control.richtext.TextPos.ofLeading(line - 1, 0));
                area.requestFocus();
            }
        });

        Tab tab = new Tab(workspace.getName(), splitPane);
        if (workspace.kind() == WorkspaceKind.APK && workspace.androidInfo().isPresent()) {
            ApkInfoView infoView = new ApkInfoView(workspace.androidInfo().orElseThrow(),
                    className -> {
                        FileTreeNode target = AndroidXmlLinks.findClass(workspace, className);
                        if (target != null) {
                            onClassClick.accept(target, codeTabPane);
                        }
                    });
            if (AndroidResourceService.available(workspace)) {
                var table = workspace.findNodeByPath("resources.arsc");
                if (table != null) {
                    infoView.addResourceBrowser(() -> onTextFileClick.accept(table, codeTabPane));
                }
            }
            Tab infoTab = new Tab(I18nUtil.getString("tab.apkInfo"), infoView);
            infoTab.setClosable(true);
            codeTabPane.getTabs().add(infoTab);
            codeTabPane.getSelectionModel().select(infoTab);
        }
        WorkspaceToolWindowController.WorkspaceTools tools =
                new WorkspaceToolWindowController.WorkspaceTools(
                        editorSplitPane, bottomToolContainer, sideTabPane, outlineTab, inheritTab, commentsTab);
        tools.refreshActiveTool = refreshActiveTool;
        WorkspaceView view = new WorkspaceView(workspace, treeView, splitEditorPane, tab, navigationService);
        return new CreatedTab(tab, view, tools);
    }

    /** 底部工具窗口隐藏时跳过刷新,等重新显示时再按当前代码标签页加载 */
    private static void refreshActiveToolIfVisible(Workspace workspace, TabPane codeTabPane,
                                                   TabPane sideTabPane, SplitPane editorSplitPane,
                                                   Node toolContainer, OutlinePane outlinePane,
                                                   InheritanceReferencePane inheritancePane,
                                                   CommentListPane commentListPane) {
        if (!editorSplitPane.getItems().contains(toolContainer)) {
            return;
        }
        CodeEditorTab codeTab = getCurrentCodeTab(codeTabPane);
        WorkspaceToolWindowController.refreshToolWindowsForTab(workspace, codeTabPane,
                sideTabPane, outlinePane, inheritancePane, commentListPane, codeTab);
    }

    /** 根据树节点类型(类文件/文本文件)打开对应的标签页 */
    private static void openTreeItem(TreeItem<FileTreeNode> item, Workspace workspace,
                                     TabPane codeTabPane, NavigationService navigationService,
                                     BiConsumer<FileTreeNode, TabPane> onClassClick,
                                     BiConsumer<FileTreeNode, TabPane> onTextFileClick,
                                     BiConsumer<FileTreeNode, TabPane> onHexClick) {
        if (item == null) {
            return;
        }
        FileTreeNode node = item.getValue();
        if (node == null) {
            return;
        }
        if ("resources.arsc".equals(node.getFullPath()) && AndroidResourceService.available(workspace)) {
            onTextFileClick.accept(node, codeTabPane);
        } else if (node.isClassFile()) {
            navigationService.openPath(navigationService.classPath(workspace, node),
                    workspace, codeTabPane, onClassClick, onTextFileClick);
        } else if (node.isTextFile() || AndroidXmlService.isResource(workspace, node)) {
            navigationService.openPath(navigationService.resourcePath(workspace, node),
                    workspace, codeTabPane, onClassClick, onTextFileClick);
        }
    }

    /** 获取当前代码标签页 */
    private static CodeEditorTab getCurrentCodeTab(TabPane codeTabPane) {
        Tab selected = codeTabPane.getSelectionModel().getSelectedItem();
        return selected instanceof CodeEditorTab codeTab ? codeTab : null;
    }

    /** 创建底部工具窗口顶部的独立拖拽手柄 */
    private static Region createBottomToolResizeHandle(SplitPane splitPane) {
        Region handle = new Region();
        handle.getStyleClass().add("bottom-tool-resize-handle");
        handle.setMinHeight(EDITOR_DIVIDER_HIT_HEIGHT);
        handle.setPrefHeight(EDITOR_DIVIDER_HIT_HEIGHT);
        handle.setMaxHeight(EDITOR_DIVIDER_HIT_HEIGHT);
        handle.setPickOnBounds(true);
        handle.setCursor(Cursor.V_RESIZE);
        installBottomToolResizeDrag(splitPane, handle);
        return handle;
    }

    /** 通过拖拽手柄主动调整纵向 SplitPane 的分割比例 */
    private static void installBottomToolResizeDrag(SplitPane splitPane, Region handle) {
        double[] dragStartY = new double[1];
        double[] dragStartDivider = new double[]{0.72};

        handle.setOnMousePressed(event -> {
            double[] positions = splitPane.getDividerPositions();
            if (positions.length > 0) {
                dragStartDivider[0] = positions[0];
            }
            dragStartY[0] = event.getScreenY();
            event.consume();
        });

        handle.setOnMouseDragged(event -> {
            double height = splitPane.getHeight();
            if (height <= 0) {
                return;
            }

            double delta = (event.getScreenY() - dragStartY[0]) / height;
            double minPosition = Math.min(0.8, MIN_EDITOR_HEIGHT / height);
            double maxPosition = Math.max(minPosition, 1.0 - MIN_TOOL_WINDOW_HEIGHT / height);
            splitPane.setDividerPositions(clamp(dragStartDivider[0] + delta, minPosition, maxPosition));
            event.consume();
        });
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
