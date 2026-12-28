package com.bingbaihanji.soka.io;

import com.bingbaihanji.soka.api.decompiler.ClassBytecodeProvider;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.model.comment.CommentScope;
import com.bingbaihanji.soka.model.export.ExportConfig;
import com.bingbaihanji.soka.model.export.ExportResult;
import com.bingbaihanji.soka.model.workspace.FileTreeModel;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.rename.RenameEntry;
import com.bingbaihanji.soka.rename.RenameService;
import com.bingbaihanji.soka.service.export.ExportService;
import com.bingbaihanji.soka.service.export.ExportSourceCache;
import com.bingbaihanji.soka.service.index.WorkspaceIndexBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

//import com.bingbaihanji.soka.decompiler.BytecodeCache;

class ExportServiceTest {

    private static final DecompilerTypeEnum VINEFLOWER =
            DecompilerTypeEnum.of("VINEFLOWER", "1.12.0");


    @TempDir
    Path tempDir;
//
//    @AfterEach
//    void clearGlobalBytecodeCache() {
//        BytecodeCache.clear();
//    }

    private static ExportConfig config(Path outputPath, ExportConfig.Format format,
                                       ExportConfig.ConflictPolicy conflictPolicy,
                                       boolean exportResources) {
        return new ExportConfig(outputPath, VINEFLOWER, format,
                conflictPolicy, exportResources);
    }

    @SafeVarargs
    private static FileTreeModel root(FileTreeModel... children) {
        FileTreeModel root = new FileTreeModel(
                new FileTreeNode("root", "", FileTreeNode.NodeTypeEnum.PACKAGE));
        java.util.Collections.addAll(root.getChildren(), children);
        return root;
    }

    private static FileTreeModel resource(String path, String content) {
        int slash = path.lastIndexOf('/');
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        FileTreeNode node = new FileTreeNode(name, path, FileTreeNode.NodeTypeEnum.RESOURCE);
        node.setCachedBytes(content.getBytes(StandardCharsets.UTF_8));
        return new FileTreeModel(node);
    }

    private static FileTreeNode classNode(String simpleName) {
        return new FileTreeNode(simpleName + ".class", "com/example/" + simpleName + ".class",
                FileTreeNode.NodeTypeEnum.CLASS_FILE);
    }

    private static FileTreeNode resourceNode(String path, String content) {
        int slash = path.lastIndexOf('/');
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        FileTreeNode node = new FileTreeNode(name, path, FileTreeNode.NodeTypeEnum.RESOURCE);
        node.setCachedBytes(content.getBytes(StandardCharsets.UTF_8));
        return node;
    }

    private static void awaitFile(Path file, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(file)) {
                return;
            }
            Thread.sleep(20);
        }
    }

    @Test
    void exportsResourcesToDirectoryWhenEnabled() throws Exception {
        FileTreeModel root = root(resource("config/app.properties", "enabled=true"));
        Path outputDir = tempDir.resolve("out");

        ExportResult result = ExportService.exportAll(root, config(outputDir,
                ExportConfig.Format.DIR, ExportConfig.ConflictPolicy.OVERWRITE, true), WorkspaceIndexBuilder.build(root), null);

        assertEquals(1, result.totalFiles());
        assertEquals(1, result.successCount());
        assertFalse(result.hasErrors());
        assertEquals("enabled=true", Files.readString(outputDir.resolve("config/app.properties")));
    }

    @Test
    void skipsResourcesWhenDisabled() throws Exception {
        FileTreeModel root = root(resource("config/app.properties", "enabled=true"));

        ExportResult result = ExportService.exportAll(root, config(tempDir.resolve("out"),
                ExportConfig.Format.DIR, ExportConfig.ConflictPolicy.OVERWRITE, false), WorkspaceIndexBuilder.build(root), null);

        assertEquals(0, result.totalFiles());
        assertEquals(0, result.successCount());
        assertFalse(Files.exists(tempDir.resolve("out/config/app.properties")));
    }

    @Test
    void renamesDirectoryConflicts() throws Exception {
        FileTreeModel root = root(
                resource("config/app.properties", "first"),
                resource("config/app.properties", "second"));
        Path outputDir = tempDir.resolve("out");

        ExportResult result = ExportService.exportAll(root, config(outputDir,
                ExportConfig.Format.DIR, ExportConfig.ConflictPolicy.RENAME, true), WorkspaceIndexBuilder.build(root), null);

        assertEquals(2, result.totalFiles());
        assertEquals(2, result.successCount());
        assertEquals("first", Files.readString(outputDir.resolve("config/app.properties")));
        assertEquals("second", Files.readString(outputDir.resolve("config/app-1.properties")));
    }

    @Test
    void exportsResourcesToZip() throws Exception {
        FileTreeModel root = root(resource("config/app.properties", "enabled=true"));
        Path zipPath = tempDir.resolve("out.zip");

        ExportResult result = ExportService.exportAll(root, config(zipPath,
                ExportConfig.Format.ZIP, ExportConfig.ConflictPolicy.OVERWRITE, true), WorkspaceIndexBuilder.build(root), null);

        assertEquals(1, result.totalFiles());
        assertEquals(1, result.successCount());
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            assertNotNull(zip.getEntry("config/app.properties"));
        }
    }

    @Test
    void rejectsUnsafeRelativePaths() throws Exception {
        FileTreeModel root = root(resource("../evil.properties", "bad"));
        Path outputDir = tempDir.resolve("out");

        ExportResult result = ExportService.exportAll(root, config(outputDir,
                ExportConfig.Format.DIR, ExportConfig.ConflictPolicy.OVERWRITE, true), WorkspaceIndexBuilder.build(root), null);

        assertEquals(1, result.totalFiles());
        assertEquals(0, result.successCount());
        assertEquals(1, result.errors().size());
        assertTrue(result.errors().get(0).contains("不安全"));
        assertFalse(Files.exists(tempDir.resolve("evil.properties")));
    }

//    @Test
//    void exportDoesNotReadClassBytesFromGlobalCache() throws Exception {
//        BytecodeCache.put("com/example/Missing", new byte[]{1, 2, 3});
//        FileTreeNode missingClass = new FileTreeNode("Missing.class", "com/example/Missing.class",
//                FileTreeNode.NodeTypeEnum.CLASS_FILE);
//        FileTreeModel root = root(new TreeItem<>(missingClass));
//
//        ExportResult result = ExportService.exportAll(root, config(tempDir.resolve("out"),
//                ExportConfig.Format.DIR, ExportConfig.ConflictPolicy.OVERWRITE, false),
//                WorkspaceIndexBuilder.build(root), null);
//
//        assertEquals(1, result.totalFiles());
//        assertEquals(0, result.successCount());
//        assertTrue(result.errors().getFirst().contains("未找到类字节码"));
//        assertFalse(Files.exists(tempDir.resolve("out/com/example/Missing.java")));
//    }

    @Test
    void exportHandlesSkipConflictPolicy() throws Exception {
        // Pre-create a file to simulate a conflict
        Path outputDir = tempDir.resolve("out");
        Files.createDirectories(outputDir.resolve("config"));
        Files.writeString(outputDir.resolve("config/app.properties"), "original");

        FileTreeModel root = root(resource("config/app.properties", "new-content"));

        ExportResult result = ExportService.exportAll(root, config(outputDir,
                        ExportConfig.Format.DIR, ExportConfig.ConflictPolicy.SKIP, true),
                WorkspaceIndexBuilder.build(root), null);

        assertEquals(1, result.totalFiles());
        assertEquals(0, result.successCount());
        assertFalse(result.hasErrors());
        assertEquals("original", Files.readString(outputDir.resolve("config/app.properties")));
    }

    @Test
    void providerExportMatchesIndexExport() throws Exception {
        byte[] classBytes = compileClass("com.example", "Exported");

        // 索引路径：节点自带字节
        FileTreeNode indexNode = new FileTreeNode("Exported.class",
                "com/example/Exported.class", FileTreeNode.NodeTypeEnum.CLASS_FILE);
        indexNode.setCachedBytes(classBytes);
        FileTreeModel indexRoot = root(new FileTreeModel(indexNode));
        WorkspaceIndex index = WorkspaceIndexBuilder.build(indexRoot);

        // provider 路径：节点没有任何字节来源，必须由 provider 提供
        FileTreeNode providerNode = new FileTreeNode("Exported.class",
                "com/example/Exported.class", FileTreeNode.NodeTypeEnum.CLASS_FILE);
        java.util.concurrent.atomic.AtomicInteger lookups =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.Map<String, byte[]> classBytesByName =
                java.util.Map.of("com/example/Exported", classBytes);
        ClassBytecodeProvider provider = name -> {
            byte[] bytes = classBytesByName.get(name);
            if (bytes != null) {
                lookups.incrementAndGet();
            }
            return bytes;
        };

        Path indexOut = tempDir.resolve("index-out");
        Path providerOut = tempDir.resolve("provider-out");
        ExportResult indexResult = ExportService.exportAll(indexRoot, config(indexOut,
                ExportConfig.Format.DIR, ExportConfig.ConflictPolicy.OVERWRITE, false),
                index, null);
        ExportResult providerResult = ExportService.exportAll(List.of(providerNode),
                config(providerOut, ExportConfig.Format.DIR,
                        ExportConfig.ConflictPolicy.OVERWRITE, false),
                provider, null, null, null);

        assertEquals(1, indexResult.successCount());
        assertEquals(1, providerResult.successCount());
        assertTrue(lookups.get() > 0, "provider 应被调用以提供类字节");
        try (var files = Files.walk(indexOut)) {
            List<Path> javaFiles = files.filter(p -> p.toString().endsWith(".java")).toList();
            assertEquals(1, javaFiles.size());
            Path expectedFile = javaFiles.getFirst();
            Path actualFile = providerOut.resolve(indexOut.relativize(expectedFile));
            assertEquals(Files.readString(expectedFile), Files.readString(actualFile));
        }
    }

    @Test
    void incrementalWriteBeforeAllDecompiled() throws Exception {
        byte[] aBytes = compileClass("com.example", "IncrementalA");
        byte[] bBytes = compileClass("com.example", "IncrementalB");
        FileTreeNode a = classNode("IncrementalA");
        FileTreeNode b = classNode("IncrementalB");
        CountDownLatch releaseB = new CountDownLatch(1);
        ClassBytecodeProvider provider = name -> {
            if ("com/example/IncrementalA".equals(name)) {
                return aBytes;
            }
            if ("com/example/IncrementalB".equals(name)) {
                try {
                    releaseB.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                return bBytes;
            }
            return null;
        };

        Path out = tempDir.resolve("incremental-out");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread exportThread = new Thread(() -> {
            try {
                ExportService.exportAll(List.of(a, b), config(out,
                                ExportConfig.Format.DIR, ExportConfig.ConflictPolicy.OVERWRITE, false),
                        provider, null, null, null);
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "incremental-export-test");
        exportThread.start();

        Path aFile = out.resolve("com/example/IncrementalA.java");
        Path bFile = out.resolve("com/example/IncrementalB.java");
        try {
            awaitFile(aFile, 10_000);
            assertTrue(Files.exists(aFile), "A should be written before B finishes");
            assertFalse(Files.exists(bFile), "B should still be blocked");
        } finally {
            releaseB.countDown();
            exportThread.join(30_000);
        }

        assertNull(failure.get(), "export failed: " + failure.get());
        assertTrue(Files.exists(bFile));
    }

    @Test
    void zipEntriesFollowInputOrder() throws Exception {
        FileTreeNode first = resourceNode("z/last.txt", "last");
        FileTreeNode second = resourceNode("a/first.txt", "first");
        FileTreeNode third = resourceNode("m/mid.txt", "mid");
        Path zip = tempDir.resolve("order.zip");
        ClassBytecodeProvider provider = name -> null;

        ExportResult result = ExportService.exportAll(List.of(first, second, third),
                config(zip, ExportConfig.Format.ZIP,
                        ExportConfig.ConflictPolicy.OVERWRITE, true),
                provider, null, null, null);

        assertEquals(3, result.successCount());
        try (ZipFile zipFile = new ZipFile(zip.toFile())) {
            var entries = zipFile.entries();
            var firstEntry = entries.nextElement();
            assertEquals("z/last.txt", firstEntry.getName());
            assertArrayEquals("last".getBytes(StandardCharsets.UTF_8),
                    zipFile.getInputStream(firstEntry).readAllBytes());
            var secondEntry = entries.nextElement();
            assertEquals("a/first.txt", secondEntry.getName());
            assertArrayEquals("first".getBytes(StandardCharsets.UTF_8),
                    zipFile.getInputStream(secondEntry).readAllBytes());
            var thirdEntry = entries.nextElement();
            assertEquals("m/mid.txt", thirdEntry.getName());
            assertArrayEquals("mid".getBytes(StandardCharsets.UTF_8),
                    zipFile.getInputStream(thirdEntry).readAllBytes());
            assertFalse(entries.hasMoreElements());
        }
    }

    @Test
    void zipSkipsUnsafePathAndKeepsWriting() throws Exception {
        FileTreeNode unsafe = resourceNode("../evil.properties", "bad");
        FileTreeNode ok = resourceNode("ok.txt", "ok");
        Path zip = tempDir.resolve("unsafe-continue.zip");
        ClassBytecodeProvider provider = name -> null;

        ExportResult result = ExportService.exportAll(List.of(unsafe, ok),
                config(zip, ExportConfig.Format.ZIP,
                        ExportConfig.ConflictPolicy.OVERWRITE, true),
                provider, null, null, null);

        assertEquals(1, result.errors().size());
        assertTrue(result.errors().getFirst().contains("不安全"));
        assertEquals(1, result.successCount());
        try (ZipFile zipFile = new ZipFile(zip.toFile())) {
            var entries = zipFile.entries();
            var entry = entries.nextElement();
            assertEquals("ok.txt", entry.getName());
            assertEquals("ok", new String(zipFile.getInputStream(entry).readAllBytes(),
                    StandardCharsets.UTF_8));
            assertFalse(entries.hasMoreElements());
        }
    }

    // 使用真实内部名提供字节码, 标记类和同包合法类不能共用一个查找键.
    private static ClassBytecodeProvider d8Classes() {
        ClassFile factory = ClassFile.of();
        int flags = ClassFile.ACC_PUBLIC | ClassFile.ACC_SUPER;
        byte[] marker = factory.build(ClassDesc.of("com.example.Foo-IA"),
                builder -> builder.withFlags(flags | ClassFile.ACC_FINAL | ClassFile.ACC_SYNTHETIC));
        byte[] regular = factory.build(ClassDesc.of("com.example.Foo__D8_IA"), builder -> builder.withFlags(flags));
        return Map.of("com/example/Foo-IA", marker, "com/example/Foo__D8_IA", regular)::get;
    }

    // 通过真实 bdec 反编译并写入目录, 两个声明必须与各自的文件名精确匹配.
    @Test
    void bdecDirectorySeparatesD8MarkerAndReservedName() throws Exception {
        Path out = tempDir.resolve("d8-out");
        var config = new ExportConfig(out, DecompilerTypeEnum.BDEC, ExportConfig.Format.DIR,
                ExportConfig.ConflictPolicy.OVERWRITE, false);
        var nodes = List.of(classNode("Foo-IA"), classNode("Foo__D8_IA"));
        ExportResult result = ExportService.exportAll(nodes, config, d8Classes(), null, null, null);

        assertEquals(2, result.successCount(), result.errors().toString());
        Path pkg = out.resolve("com/example");
        assertFalse(Files.exists(pkg.resolve("Foo-IA.java")));
        for (String name : List.of("Foo__D8_IA", "Foo__D8_IA_")) {
            String source = Files.readString(pkg.resolve(name + ".java"));
            assertTrue(source.matches("(?s).*\\bclass\\s+" + name + "\\b.*"), source);
        }
    }

    @Test
    void directoryOverwriteReportsRenameCollisionWithD8Alias() throws Exception {
        Path out = tempDir.resolve("d8-conflict");
        var config = new ExportConfig(out, DecompilerTypeEnum.BDEC, ExportConfig.Format.DIR,
                ExportConfig.ConflictPolicy.OVERWRITE, false);
        var scope = new CommentScope("d8-conflict", "default");
        RenameService.setRootDir(tempDir);
        assertTrue(RenameService.save(scope.workspaceHash(),
                new RenameEntry("class", "com/example/Bar", "Bar", "Foo__D8_IA", "")));
        var nodes = List.of(classNode("Foo-IA"), classNode("Bar"));
        ExportSourceCache cache = (node, bytes, engine, options) -> node.getFullPath().endsWith("Bar.class")
                ? "package com.example; public class Bar {}"
                : "package com.example; public final class Foo__D8_IA {}";
        Path file = out.resolve("com/example/Foo__D8_IA.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "old");
        var result = ExportService.exportAll(nodes, config, name -> new byte[]{1}, scope, null, null, cache);
        assertEquals(1, result.successCount(), result.errors().toString());
        assertEquals(1, result.errors().size());
        assertTrue(result.errors().getFirst().contains("Foo__D8_IA.java"));
        assertTrue(Files.readString(file).contains("final class Foo__D8_IA"));
    }

    // 缓存命中时仍需对标记类和占用保留名的合法类各编码一次.
    @Test
    void bdecCachedZipUsesD8SourceNames() throws Exception {
        assertCachedD8Zip(DecompilerTypeEnum.BDEC, "Foo__D8_IA.java", "Foo__D8_IA_.java");
    }

    // 即使插件缓存的声明恰好与 bdec 别名相同, 也不能套用 bdec 的路径规则.
    @Test
    void pluginCachedZipKeepsOriginalD8Names() throws Exception {
        assertCachedD8Zip(VINEFLOWER, "Foo-IA.java", "Foo__D8_IA.java");
    }

    // 按原始节点路径查询缓存, 用独有注释确认 ZIP 写入的确实是缓存源码.
    private void assertCachedD8Zip(DecompilerTypeEnum engine, String markerFile, String regularFile) throws Exception {
        Path zip = tempDir.resolve("d8.zip");
        var config = new ExportConfig(zip, engine, ExportConfig.Format.ZIP,
                ExportConfig.ConflictPolicy.OVERWRITE, false);
        String marker = "// 标记类缓存\npackage com.example; public final class Foo__D8_IA {}";
        String regular = "// 普通类缓存\npackage com.example; public class Foo__D8_IA_ {}";
        var sources = Map.of("com/example/Foo-IA.class", marker, "com/example/Foo__D8_IA.class", regular);
        ExportSourceCache cache = (node, bytes, requested, options) ->
                engine.equals(requested) ? sources.get(node.getFullPath()) : null;
        var nodes = List.of(classNode("Foo-IA"), classNode("Foo__D8_IA"));
        ExportResult result = ExportService.exportAll(nodes, config, d8Classes(), null, null, null, cache);

        assertEquals(2, result.successCount(), result.errors().toString());
        try (ZipFile archive = new ZipFile(zip.toFile())) {
            assertEquals(2, archive.size());
            for (var expected : Map.of(markerFile, marker, regularFile, regular).entrySet()) {
                var entry = archive.getEntry("com/example/" + expected.getKey());
                assertNotNull(entry, expected.getKey());
                try (var input = archive.getInputStream(entry)) {
                    assertArrayEquals(expected.getValue().getBytes(StandardCharsets.UTF_8), input.readAllBytes());
                }
            }
        }
    }

    @Test
    void sourceCacheHitSkipsDecompiler() throws Exception {
        FileTreeNode node = classNode("Cached");
        Path zip = tempDir.resolve("cached.zip");
        ClassBytecodeProvider provider = name -> new byte[]{1, 2, 3};
        ExportSourceCache sourceCache = (n, bytes, engine, options) -> "class Cached {}";

        ExportResult result = ExportService.exportAll(List.of(node),
                config(zip, ExportConfig.Format.ZIP,
                        ExportConfig.ConflictPolicy.OVERWRITE, true),
                provider, null, null, null, sourceCache);

        assertEquals(1, result.successCount());
        assertTrue(result.errors().isEmpty());
        try (ZipFile zipFile = new ZipFile(zip.toFile())) {
            var entry = zipFile.entries().nextElement();
            assertEquals("com/example/Cached.java", entry.getName());
            assertEquals("class Cached {}", new String(
                    zipFile.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void zipEntriesFollowInputOrderBeyondWindow() throws Exception {
        int count = 12;
        List<FileTreeNode> nodes = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String path = "p" + i + ".txt";
            names.add(path);
            nodes.add(resourceNode(path, "v" + i));
        }
        Path zip = tempDir.resolve("order-many.zip");
        ClassBytecodeProvider provider = name -> null;

        ExportResult result = ExportService.exportAll(nodes,
                config(zip, ExportConfig.Format.ZIP,
                        ExportConfig.ConflictPolicy.OVERWRITE, true),
                provider, null, null, null);

        assertEquals(count, result.successCount());
        try (ZipFile zipFile = new ZipFile(zip.toFile())) {
            var entries = zipFile.entries();
            for (int i = 0; i < count; i++) {
                var entry = entries.nextElement();
                assertEquals(names.get(i), entry.getName());
                assertEquals("v" + i, new String(zipFile.getInputStream(entry).readAllBytes(),
                        StandardCharsets.UTF_8));
            }
            assertFalse(entries.hasMoreElements());
        }
    }

    @Test
    void cancellationStopsExportAndRecordsMarker() throws Exception {
        byte[] bytes = compileClass("com.example", "CancelA");
        FileTreeNode a = classNode("CancelA");
        FileTreeNode b = classNode("CancelB");
        java.util.concurrent.atomic.AtomicBoolean canceled =
                new java.util.concurrent.atomic.AtomicBoolean();
        ClassBytecodeProvider provider = name -> {
            if ("com/example/CancelA".equals(name)) {
                canceled.set(true);
                return bytes;
            }
            return null;
        };

        ExportResult result = ExportService.exportAll(List.of(a, b),
                config(tempDir.resolve("cancel-out"), ExportConfig.Format.DIR,
                        ExportConfig.ConflictPolicy.OVERWRITE, false),
                provider, null, null, canceled::get);

        assertTrue(result.errors().stream().anyMatch(e -> e.contains("导出已取消")),
                String.valueOf(result.errors()));
        assertEquals(1, result.errors().size(), String.valueOf(result.errors()));
        assertFalse(result.errors().getFirst().contains("反编译请求已被替换"));
        assertFalse(Files.exists(tempDir.resolve("cancel-out/com/example/CancelA.java")));
    }

    private byte[] compileClass(String packageName, String className) throws Exception {
        Path sourceDir = Files.createDirectories(tempDir.resolve("src"));
        Path outputDir = Files.createDirectories(tempDir.resolve("classes"));
        Path sourceFile = sourceDir.resolve(className + ".java");
        Files.writeString(sourceFile, """
                package %s;
                public class %s {
                    private int value;
                    public int getValue() { return value; }
                }
                """.formatted(packageName, className), StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "tests require a JDK compiler");
        int exit = compiler.run(null, null, null,
                "--release", "17",
                "-d", outputDir.toString(),
                sourceFile.toString());
        assertEquals(0, exit, "test class should compile");
        return Files.readAllBytes(outputDir.resolve(packageName.replace('.', '/'))
                .resolve(className + ".class"));
    }
}
