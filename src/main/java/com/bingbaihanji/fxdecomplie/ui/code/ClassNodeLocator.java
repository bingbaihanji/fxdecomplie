package com.bingbaihanji.fxdecomplie.ui.code;

import com.bingbaihanji.fxdecomplie.model.comment.CommentScope;
import com.bingbaihanji.fxdecomplie.model.workspace.FileTreeModel;
import com.bingbaihanji.fxdecomplie.model.workspace.FileTreeNode;
import com.bingbaihanji.fxdecomplie.model.workspace.Workspace;
import com.bingbaihanji.fxdecomplie.rename.RenameService;
import com.bingbaihanji.fxdecomplie.util.jvm.ClassNameUtil;

import java.util.ArrayDeque;
import java.util.List;

/**
 * 在 文件树/工作区 中定位类节点(支持重命名前后路径与内部类候选路径)
 *
 * @author bingbaihanji
 * @date 2026-06-17
 */
final class ClassNodeLocator {

    private ClassNodeLocator() {
        throw new AssertionError("utility class");
    }

    static FileTreeNode findNodeForClassRef(Workspace workspace, String targetClass) {
        if (workspace == null || targetClass == null || targetClass.isBlank()) {
            return null;
        }
        String normalized = ClassNameUtil.normalizeInternalName(targetClass);
        for (String candidate : ClassNameUtil.classFilePathCandidates(normalized)) {
            FileTreeNode direct = workspace.findNodeByPath(candidate);
            if (direct != null) {
                return direct;
            }
        }
        String wsHash = CommentScope
                .of(workspace, "").workspaceHash();
        List<String> originals = RenameService
                .originalInternalNameCandidates(targetClass, wsHash);
        for (String original : originals) {
            if (ClassNameUtil.sameInternalName(original, normalized)) {
                continue;
            }
            FileTreeNode originalNode = findNodeByClassName(workspace, original);
            if (originalNode != null) {
                return originalNode;
            }
        }
        return findNodeByInternalNameSuffix(workspace, normalized);
    }

    private static FileTreeNode findNodeByClassName(Workspace workspace, String className) {
        if (workspace == null || className == null || className.isBlank()) {
            return null;
        }
        for (String candidate : ClassNameUtil.classFilePathCandidates(className)) {
            FileTreeNode node = workspace.findNodeByPath(candidate);
            if (node != null) {
                return node;
            }
        }
        return findNodeByInternalNameSuffix(workspace, className);
    }

    private static FileTreeNode findNodeByInternalNameSuffix(Workspace workspace, String internalName) {
        if (workspace == null || internalName == null || internalName.isBlank()
                || workspace.getTreeRoot() == null) {
            return null;
        }
        String suffix = ClassNameUtil.classFilePath(internalName);
        ArrayDeque<FileTreeModel> queue =
                new ArrayDeque<>();
        queue.add(workspace.getTreeRoot());
        while (!queue.isEmpty()) {
            FileTreeModel item = queue.removeFirst();
            FileTreeNode node = item.getValue();
            if (node.isClassFile()) {
                String path = node.getFullPath().replace('\\', '/');
                if (path.equals(suffix) || path.endsWith("/" + suffix)) {
                    return node;
                }
            }
            queue.addAll(item.getChildren());
        }
        return null;
    }
}
