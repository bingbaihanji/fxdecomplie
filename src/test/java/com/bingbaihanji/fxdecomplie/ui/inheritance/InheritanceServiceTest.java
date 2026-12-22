package com.bingbaihanji.fxdecomplie.ui.inheritance;

import com.bingbaihanji.fxdecomplie.model.workspace.FileTreeModel;
import com.bingbaihanji.fxdecomplie.model.workspace.FileTreeNode;
import com.bingbaihanji.fxdecomplie.model.workspace.WorkspaceIndex;
import com.bingbaihanji.fxdecomplie.service.index.WorkspaceIndexBuilder;
import javafx.scene.control.TreeItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InheritanceServiceTest {

    @TempDir
    Path tempDir;

    private static FileTreeModel classNode(String path, Path classFile) throws Exception {
        String name = path.substring(path.lastIndexOf('/') + 1);
        FileTreeNode node = new FileTreeNode(name, path, FileTreeNode.NodeTypeEnum.CLASS_FILE);
        node.setCachedBytes(withMajorVersion(Files.readAllBytes(classFile), 69));
        return new FileTreeModel(node);
    }

    private static byte[] withMajorVersion(byte[] bytes, int majorVersion) {
        byte[] copy = bytes.clone();
        copy[6] = (byte) ((majorVersion >>> 8) & 0xff);
        copy[7] = (byte) (majorVersion & 0xff);
        return copy;
    }

    @Test
    void buildsTreeForJava25ClassFile() throws Exception {
        Path sourceDir = tempDir.resolve("src/com/example");
        Files.createDirectories(sourceDir);
        Files.writeString(sourceDir.resolve("Parent.java"), """
                                                            package com.example;
                                                            public class Parent {}
                                                            """, StandardCharsets.UTF_8);
        Files.writeString(sourceDir.resolve("Child.java"), """
                                                           package com.example;
                                                           public class Child extends Parent {}
                                                           """, StandardCharsets.UTF_8);

        int exit = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "17",
                "-d", tempDir.resolve("classes").toString(),
                sourceDir.resolve("Parent.java").toString(),
                sourceDir.resolve("Child.java").toString());
        assertTrue(exit == 0, "test classes should compile");

        FileTreeModel root = new FileTreeModel(
                new FileTreeNode("root", "", FileTreeNode.NodeTypeEnum.PACKAGE));
        root.getChildren().add(classNode("com/example/Parent.class",
                tempDir.resolve("classes/com/example/Parent.class")));
        root.getChildren().add(classNode("com/example/Child.class",
                tempDir.resolve("classes/com/example/Child.class")));

        WorkspaceIndex index = WorkspaceIndexBuilder.build(root);
        TreeItem<InheritanceNode> tree = InheritanceService.buildTree("com/example/Child.class", index);

        assertNotNull(tree);
        assertTrue(tree.getChildren().stream()
                .anyMatch(item -> "com/example/Parent".equals(item.getValue().className())));
    }

    @Test
    void buildsImmediateTreeFromCurrentClassBytesWithoutWorkspaceIndex() throws Exception {
        Path sourceDir = tempDir.resolve("immediate-src/com/example");
        Files.createDirectories(sourceDir);
        Files.writeString(sourceDir.resolve("Parent.java"), """
                                                            package com.example;
                                                            public class Parent {}
                                                            """, StandardCharsets.UTF_8);
        Files.writeString(sourceDir.resolve("Child.java"), """
                                                           package com.example;
                                                           public class Child extends Parent {}
                                                           """, StandardCharsets.UTF_8);

        Path classesDir = tempDir.resolve("immediate-classes");
        int exit = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "17",
                "-d", classesDir.toString(),
                sourceDir.resolve("Parent.java").toString(),
                sourceDir.resolve("Child.java").toString());
        assertTrue(exit == 0, "test classes should compile");

        byte[] childBytes = withMajorVersion(
                Files.readAllBytes(classesDir.resolve("com/example/Child.class")), 69);

        TreeItem<InheritanceNode> tree = InheritanceService.buildTree(
                "com/example/Child.class", WorkspaceIndex.EMPTY, childBytes);

        assertNotNull(tree);
        assertTrue(tree.getChildren().stream()
                .anyMatch(item -> "com/example/Parent".equals(item.getValue().className())));
    }

    @Test
    void expandsSubClassesRecursively() throws Exception {
        Path sourceDir = tempDir.resolve("recursive-src/com/example");
        Files.createDirectories(sourceDir);
        Files.writeString(sourceDir.resolve("Parent.java"), """
                                                            package com.example;
                                                            public class Parent {}
                                                            """, StandardCharsets.UTF_8);
        Files.writeString(sourceDir.resolve("Child.java"), """
                                                           package com.example;
                                                           public class Child extends Parent {}
                                                           """, StandardCharsets.UTF_8);
        Files.writeString(sourceDir.resolve("GrandChild.java"), """
                                                                package com.example;
                                                                public class GrandChild extends Child {}
                                                                """, StandardCharsets.UTF_8);

        Path classesDir = tempDir.resolve("recursive-classes");
        int exit = ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "17",
                "-d", classesDir.toString(),
                sourceDir.resolve("Parent.java").toString(),
                sourceDir.resolve("Child.java").toString(),
                sourceDir.resolve("GrandChild.java").toString());
        assertTrue(exit == 0, "test classes should compile");

        FileTreeModel root = new FileTreeModel(
                new FileTreeNode("root", "", FileTreeNode.NodeTypeEnum.PACKAGE));
        root.getChildren().add(classNode("com/example/Parent.class",
                classesDir.resolve("com/example/Parent.class")));
        root.getChildren().add(classNode("com/example/Child.class",
                classesDir.resolve("com/example/Child.class")));
        root.getChildren().add(classNode("com/example/GrandChild.class",
                classesDir.resolve("com/example/GrandChild.class")));

        WorkspaceIndex index = WorkspaceIndexBuilder.build(root);
        TreeItem<InheritanceNode> tree = InheritanceService.buildTree("com/example/Parent.class", index);

        assertNotNull(tree);
        TreeItem<InheritanceNode> child = tree.getChildren().stream()
                .filter(item -> "com/example/Child".equals(item.getValue().className()))
                .findFirst()
                .orElseThrow();
        assertTrue(child.getChildren().stream()
                .anyMatch(item -> "com/example/GrandChild".equals(item.getValue().className())));
    }
}
