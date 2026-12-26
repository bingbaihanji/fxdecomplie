package com.bingbaihanji.soka.ui.tree;

import com.bingbaihanji.soka.model.workspace.FileTreeModel;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import javafx.collections.ObservableList;
import javafx.scene.control.TreeItem;

import java.util.ArrayList;
import java.util.List;

/**
 * 懒加载的文件树 TreeItem:仅在 JavaFX 真正访问子节点时才把对应层级的
 * FileTreeModel 转换为 TreeItem,避免打开大型 JAR 时一次性创建数万个节点.
 *
 * @author bingbaihanji
 * @date 2026-12-25
 */
public final class FileTreeItem extends TreeItem<FileTreeNode> {

    private final FileTreeModel model;

    private boolean childrenLoaded;

    public FileTreeItem(FileTreeModel model) {
        super(model.getValue());
        this.model = model;
        setExpanded(model.isExpanded());
    }

    @Override
    public boolean isLeaf() {
        return model.getChildren().isEmpty();
    }

    @Override
    public ObservableList<TreeItem<FileTreeNode>> getChildren() {
        if (!childrenLoaded) {
            childrenLoaded = true;
            List<FileTreeModel> modelChildren = model.getChildren();
            if (!modelChildren.isEmpty()) {
                List<TreeItem<FileTreeNode>> items = new ArrayList<>(modelChildren.size());
                for (FileTreeModel child : modelChildren) {
                    items.add(new FileTreeItem(child));
                }
                super.getChildren().setAll(items);
            }
        }
        return super.getChildren();
    }

    /** 只折叠已经实际加载过的子树,不触发未加载节点的懒加载 */
    public void collapseLoadedSubtree() {
        setExpanded(false);
        if (!childrenLoaded) {
            return;
        }
        for (TreeItem<FileTreeNode> child : super.getChildren()) {
            if (child instanceof FileTreeItem fileTreeItem) {
                fileTreeItem.collapseLoadedSubtree();
            } else {
                child.setExpanded(false);
            }
        }
    }
}
