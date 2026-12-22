package com.bingbaihanji.fxdecomplie.ui.workspace;

import com.bingbaihanji.fxdecomplie.model.comment.CommentScope;
import com.bingbaihanji.fxdecomplie.model.workspace.Workspace;
import com.bingbaihanji.fxdecomplie.model.workspace.WorkspaceIndex;
import com.bingbaihanji.fxdecomplie.service.workspace.WorkspaceIndexService;
import com.bingbaihanji.fxdecomplie.service.reference.InheritanceReferenceIndexService;
import com.bingbaihanji.fxdecomplie.ui.code.CodeEditorTab;
import com.bingbaihanji.fxdecomplie.ui.comment.CommentListPane;
import com.bingbaihanji.fxdecomplie.ui.inheritance.InheritanceReferencePane;
import com.bingbaihanji.fxdecomplie.ui.outline.OutlinePane;
import com.bingbaihanji.fxdecomplie.ui.outline.OutlineParser;
import com.bingbaihanji.fxdecomplie.util.jvm.ClassNameUtil;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import org.objectweb.asm.ClassReader;

import java.util.Map;

/**
 * 工作区底部工具窗口(大纲/继承/注释)的显示、隐藏与刷新控制
 *
 * @author bingbaihanji
 * @date 2026-12-22
 */
final class WorkspaceToolWindowController {

    private WorkspaceToolWindowController() {
        throw new AssertionError("utility class");
    }

    enum ToolTab {
        OUTLINE,
        INHERITANCE,
        COMMENTS
    }

    /** 单个工作区标签页的底部工具窗口状态 */
    static final class WorkspaceTools {

        final SplitPane editorSplitPane;

        final Node toolContainer;

        final TabPane toolTabPane;

        final Tab outlineTab;

        final Tab inheritanceTab;

        final Tab commentsTab;

        double dividerPosition = 0.72;

        WorkspaceTools(SplitPane editorSplitPane, Node toolContainer, TabPane toolTabPane,
                       Tab outlineTab, Tab inheritanceTab, Tab commentsTab) {
            this.editorSplitPane = editorSplitPane;
            this.toolContainer = toolContainer;
            this.toolTabPane = toolTabPane;
            this.outlineTab = outlineTab;
            this.inheritanceTab = inheritanceTab;
            this.commentsTab = commentsTab;
        }
    }

    /** 根据代码标签页当前选中的类刷新继承面板 */
    static void refreshInheritanceForCurrentSelection(Workspace workspace, TabPane codeTabPane,
                                                      InheritanceReferencePane inheritancePane,
                                                      boolean startIndexIfNeeded) {
        Tab selected = codeTabPane.getSelectionModel().getSelectedItem();
        if (selected instanceof CodeEditorTab codeTab) {
            refreshInheritancePane(workspace, codeTabPane, inheritancePane, codeTab, startIndexIfNeeded);
        } else {
            inheritancePane.clear();
        }
    }

    /** 加载指定类的继承信息到继承面板,索引未就绪时显示等待状态 */
    private static void refreshInheritancePane(Workspace workspace, TabPane codeTabPane,
                                               InheritanceReferencePane inheritancePane,
                                               CodeEditorTab codeTab,
                                               boolean startIndexIfNeeded) {
        if (workspace == null || inheritancePane == null || codeTab == null
                || codeTab.getOpenFile() == null) {
            return;
        }
        String selectedPath = codeTab.getOpenFile().fullPath();
        byte[] classBytes = codeTab.getClassBytes();
        inheritancePane.load(workspace, selectedPath, classBytes);
        if (!startIndexIfNeeded) {
            return;
        }

        if (!workspace.isIndexBuildStarted()) {
            WorkspaceIndexService.ensureIndexingStarted(workspace);
        }
        InheritanceReferenceIndexService.getOrStart(workspace);
        var future = InheritanceReferenceIndexService.getFuture(workspace);
        if (future != null) {
            future.whenComplete((index, error) -> Platform.runLater(() -> {
                if (error != null) {
                    return;
                }
                // 如果全局索引扫描时工作区索引尚未就绪(scanResult 为空),
                // 则无效化旧索引并重试(此时工作区索引大概率已构建完成)
                if (index != null && index.scanResult().getAllClasses().isEmpty()
                        && workspace.getIndex() != null
                        && workspace.getIndex() != WorkspaceIndex.EMPTY) {
                    InheritanceReferenceIndexService.invalidate(workspace);
                    InheritanceReferenceIndexService.getOrStart(workspace);
                    var retryFuture = InheritanceReferenceIndexService.getFuture(workspace);
                    if (retryFuture != null) {
                        retryFuture.whenComplete((retryIndex, retryError) -> Platform.runLater(() -> {
                            if (retryError != null) {
                                return;
                            }
                            Tab retrySelected = codeTabPane.getSelectionModel().getSelectedItem();
                            if (retrySelected instanceof CodeEditorTab retryCodeTab
                                    && selectedPath.equals(retryCodeTab.getOpenFile().fullPath())) {
                                inheritancePane.load(workspace, selectedPath,
                                        retryCodeTab.getClassBytes());
                            }
                        }));
                    }
                    return;
                }
                Tab selected = codeTabPane.getSelectionModel().getSelectedItem();
                if (selected instanceof CodeEditorTab selectedCodeTab
                        && selectedPath.equals(selectedCodeTab.getOpenFile().fullPath())) {
                    inheritancePane.load(workspace, selectedPath, selectedCodeTab.getClassBytes());
                }
            }));
        }
    }

    /** 根据当前代码标签页刷新大纲 继承和注释面板 */
    static void refreshToolWindowsForTab(Workspace workspace, TabPane codeTabPane,
                                         TabPane sideTabPane, Tab inheritTab,
                                         OutlinePane outlinePane,
                                         InheritanceReferencePane inheritancePane,
                                         CommentListPane commentListPane,
                                         CodeEditorTab codeTab) {
        if (codeTab == null || codeTab.getOpenFile() == null) {
            outlinePane.clear();
            inheritancePane.clear();
            commentListPane.clear();
            return;
        }
        String sourceCode = codeTab.getOpenFile().sourceCode();

        // 必须在 update 之前设置上下文(update 内的 rebuildMaster 依赖 isInterface/isAbstract)
        String fullPath = codeTab.getOpenFile().fullPath();
        String internalName = resolveInternalName(fullPath, codeTab.getClassBytes());
        boolean isInterface = OutlineParser.isInterface(sourceCode);
        boolean isAbstract = OutlineParser.isAbstractClass(sourceCode);
        if ((isInterface || isAbstract) && workspace != null && !workspace.isIndexReady()) {
            WorkspaceIndexService.ensureIndexingStarted(workspace);
            workspace.getIndexFuture().whenComplete((index, error) -> {
                if (error != null) {
                    return;
                }
                Platform.runLater(() -> {
                    if (codeTabPane.getSelectionModel().getSelectedItem() == codeTab) {
                        refreshToolWindowsForTab(workspace, codeTabPane, sideTabPane, inheritTab,
                                outlinePane, inheritancePane, commentListPane, codeTab);
                    }
                });
            });
        }
        outlinePane.setWorkspaceContext(workspace, internalName, isInterface, isAbstract);

        outlinePane.update(sourceCode);

        boolean inheritanceSelected = sideTabPane.getSelectionModel().getSelectedItem() == inheritTab;
        refreshInheritancePane(workspace, codeTabPane, inheritancePane, codeTab, inheritanceSelected);
        String wsHash = CommentScope.of(workspace, "").workspaceHash();
        commentListPane.load(wsHash, codeTab.getOpenFile().fullPath());
    }

    private static String resolveInternalName(String fullPath, byte[] classBytes) {
        if (classBytes != null && classBytes.length > 10) {
            try {
                return new ClassReader(classBytes).getClassName();
            } catch (RuntimeException ignored) {
                // Fall back to path normalization.
            }
        }
        return ClassNameUtil.stripContainerClassPrefix(fullPath);
    }

    /** 显示并选中指定工具窗口标签页 */
    static void showToolWindow(ToolTab toolTab, TabPane outerTabPane,
                               Map<Tab, WorkspaceTools> workspaceTools) {
        Tab workspaceTab = outerTabPane.getSelectionModel().getSelectedItem();
        WorkspaceTools tools = workspaceTab == null ? null : workspaceTools.get(workspaceTab);
        if (tools == null) {
            return;
        }

        Tab tab = switch (toolTab) {
            case OUTLINE -> tools.outlineTab;
            case INHERITANCE -> tools.inheritanceTab;
            case COMMENTS -> tools.commentsTab;
        };
        if (!tools.toolTabPane.getTabs().contains(tab)) {
            tools.toolTabPane.getTabs().add(tab);
        }
        showToolWindow(tools);
        tools.toolTabPane.getSelectionModel().select(tab);
    }

    /** 将底部工具窗口重新放回纵向 SplitPane */
    private static void showToolWindow(WorkspaceTools tools) {
        if (!tools.editorSplitPane.getItems().contains(tools.toolContainer)) {
            tools.editorSplitPane.getItems().add(tools.toolContainer);
            tools.editorSplitPane.setDividerPositions(tools.dividerPosition);
        }
    }

    /** 隐藏当前工作区底部工具窗口,但保留其中的标签页状态不关闭 */
    static void hideBottomToolWindow(TabPane outerTabPane, Map<Tab, WorkspaceTools> workspaceTools) {
        Tab tab = outerTabPane.getSelectionModel().getSelectedItem();
        WorkspaceTools tools = tab == null ? null : workspaceTools.get(tab);
        if (tools != null) {
            hideToolWindow(tools);
        }
    }

    /** 如果所有工具标签页都关闭,则隐藏底部工具窗口 */
    static void hideToolWindowIfEmpty(Tab workspaceTab, Map<Tab, WorkspaceTools> workspaceTools) {
        WorkspaceTools tools = workspaceTools.get(workspaceTab);
        if (tools != null && tools.toolTabPane.getTabs().isEmpty()) {
            hideToolWindow(tools);
        }
    }

    /** 从纵向 SplitPane 中移除底部工具窗口,并记住当前高度比例 */
    static void hideToolWindow(WorkspaceTools tools) {
        if (!tools.editorSplitPane.getItems().contains(tools.toolContainer)) {
            return;
        }
        double[] positions = tools.editorSplitPane.getDividerPositions();
        if (positions.length > 0) {
            tools.dividerPosition = positions[0];
        }
        tools.editorSplitPane.getItems().remove(tools.toolContainer);
    }

    /** 刷新当前工作区中指定类的注释列表(用于注释增删后即时更新) */
    static void refreshCommentListFor(Workspace workspace, String className, TabPane outerTabPane,
                                      Map<Tab, WorkspaceTools> workspaceTools,
                                      Map<Tab, WorkspaceView> workspaceViews) {
        if (workspace == null || className == null) {
            return;
        }
        String wsHash = CommentScope.workspaceHash(workspace);
        for (Tab tab : outerTabPane.getTabs()) {
            WorkspaceTools tools = workspaceTools.get(tab);
            if (tools != null && tools.toolTabPane.getTabs().contains(tools.commentsTab)) {
                WorkspaceView view = workspaceViews.get(tab);
                if (view != null && view.workspace() == workspace) {
                    // Find the CommentListPane and refresh it
                    if (tools.commentsTab.getContent() instanceof CommentListPane clp) {
                        clp.load(wsHash, className);
                    }
                }
            }
        }
    }
}
