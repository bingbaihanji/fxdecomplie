package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.model.workspace.ClassIndexEntry;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.model.android.DexClassInfo;
import com.bingbaihanji.soka.service.index.WorkspaceIndexBuilder;

import java.util.ArrayList;
import java.util.List;

/**
 * APK/DEX 索引构建：类元数据来自 DEX，资源来自文件树.
 *
 * @author bingbaihanji
 */
public final class ApkWorkspaceIndexBuilder {

    private ApkWorkspaceIndexBuilder() {
        throw new AssertionError("utility class");
    }

    public static WorkspaceIndex build(Workspace workspace) {
        List<ClassIndexEntry> classes = new ArrayList<>();
        for (DexClassInfo info : workspace.androidClasses()) {
            FileTreeNode node = workspace.findNodeByPath(info.fullPath());
            if (node == null) {
                continue;
            }
            classes.add(new ClassIndexEntry(info.fullPath(), info.internalName(),
                    info.simpleName(), node::resolveBytes, info.methods(), info.fields(),
                    info.superName(), info.interfaces(), node));
        }
        return WorkspaceIndex.buildFromCache(classes,
                WorkspaceIndexBuilder.buildResources(workspace.getTreeRoot()));
    }
}
