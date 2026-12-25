package com.bingbaihanji.soka.service;

import com.bingbaihanji.soka.model.workspace.FileTreeModel;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.PathNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.workspace.NavigationService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class NavigationServiceTest {

    @Test
    void initiallyCannotGoBackOrForward() {
        NavigationService nav = new NavigationService();
        assertFalse(nav.canGoBack());
        assertFalse(nav.canGoForward());
    }

    @Test
    void classPathCreatesValidPathNode() {
        NavigationService nav = new NavigationService();
        FileTreeModel root = new FileTreeModel(
                new FileTreeNode("root", "", FileTreeNode.NodeTypeEnum.PACKAGE));
        Workspace ws = new Workspace("test", new java.io.File("."), root, false);
        FileTreeNode node = new FileTreeNode("Test.class", "Test.class",
                FileTreeNode.NodeTypeEnum.CLASS_FILE);

        PathNode<?> path = nav.classPath(ws, node);
        assertNotNull(path);
        assertNotNull(path.getValueOfType(Workspace.class));
        assertNotNull(path.getValueOfType(FileTreeNode.class));
    }

    @Test
    void backForwardStacksEmptyInitially() {
        NavigationService nav = new NavigationService();
        assertFalse(nav.canGoBack());
        assertFalse(nav.canGoForward());
    }
}
