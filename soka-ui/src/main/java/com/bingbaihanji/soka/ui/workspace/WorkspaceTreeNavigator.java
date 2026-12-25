package com.bingbaihanji.soka.ui.workspace;

import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.ui.tree.FileTreeItem;
import com.bingbaihanji.soka.ui.tree.FileTreeView;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TreeItem;

import java.util.Map;

/**
 * 工作区文件树导航工具,负责按路径或类名查找并选中树节点
 *
 * @author bingbaihanji
 * @date 2026-12-22
 */
final class WorkspaceTreeNavigator {

    private WorkspaceTreeNavigator() {
        throw new AssertionError("utility class");
    }

    /** 深度优先递归查找具有指定完整路径的树节点(按路径前缀剪枝,避免触发无关分支懒加载) */
    static TreeItem<FileTreeNode> findTreeItemByPath(TreeItem<FileTreeNode> parent, String fullPath) {
        if (parent == null || fullPath == null) {
            return null;
        }
        String normalized = fullPath.replace('\\', '/');
        return findTreeItemByNormalizedPath(parent, normalized);
    }

    private static TreeItem<FileTreeNode> findTreeItemByNormalizedPath(
            TreeItem<FileTreeNode> parent, String targetPath) {
        FileTreeNode node = parent.getValue();
        if (node != null) {
            String nodePath = node.getFullPath();
            if (nodePath != null) {
                nodePath = nodePath.replace('\\', '/');
                if (targetPath.equals(nodePath)) {
                    return parent;
                }
                if (!nodePath.isEmpty() && !targetPath.startsWith(nodePath + "/")) {
                    return null;
                }
            }
        }
        for (TreeItem<FileTreeNode> child : parent.getChildren()) {
            TreeItem<FileTreeNode> found = findTreeItemByNormalizedPath(child, targetPath);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** 在文件树中查找指定类名的节点 */
    static FileTreeNode findClassNode(TreeItem<FileTreeNode> item, String className) {
        if (item == null || className == null || className.isBlank()) {
            return null;
        }
        String path = className.replace('\\', '/');
        if (!path.endsWith(".class")) {
            path = path + ".class";
        }
        TreeItem<FileTreeNode> found = findTreeItemByPath(item, path);
        if (found != null && found.getValue() != null && found.getValue().isClassFile()) {
            return found.getValue();
        }
        return null;
    }

    /** 递归折叠树节点(懒加载树只折叠已加载的子树) */
    static void collapseAll(TreeItem<FileTreeNode> item) {
        if (item == null) {
            return;
        }
        if (item instanceof FileTreeItem fileTreeItem) {
            fileTreeItem.collapseLoadedSubtree();
            return;
        }
        item.setExpanded(false);
        item.getChildren().forEach(WorkspaceTreeNavigator::collapseAll);
    }

    /**
     * 在文件树中递归查找并选中有指定完整路径的节点
     *
     * @param fullPath       目标文件完整内部路径
     * @param outerTabPane   外层工作区标签页面板
     * @param workspaceViews 标签页 → 工作区视图映射
     * @return 找到并选中返回 true,否则 false
     */
    static boolean selectTreeNodeByPath(String fullPath, TabPane outerTabPane,
                                        Map<Tab, WorkspaceView> workspaceViews) {
        if (fullPath == null || fullPath.isBlank()) {
            return false;
        }
        String normalized = fullPath.replace('\\', '/');
        Tab selected = outerTabPane.getSelectionModel().getSelectedItem();
        if (selected == null) {
            return false;
        }
        WorkspaceView view = workspaceViews.get(selected);
        if (view == null || view.treeView() == null) {
            return false;
        }
        FileTreeView treeView = view.treeView();
        TreeItem<FileTreeNode> root = treeView.getRoot();
        if (root == null) {
            return false;
        }
        TreeItem<FileTreeNode> found = findTreeItemByPath(root, normalized);
        if (found != null) {
            // 展开所有父节点
            TreeItem<FileTreeNode> parent = found.getParent();
            while (parent != null) {
                parent.setExpanded(true);
                parent = parent.getParent();
            }
            treeView.getSelectionModel().select(found);
            int row = treeView.getRow(found);
            if (row >= 0) {
                treeView.scrollTo(row);
            }
            return true;
        }
        return false;
    }
}
