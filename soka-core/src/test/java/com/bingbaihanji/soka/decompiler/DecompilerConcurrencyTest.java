package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.bdec.BdecResult;
import com.bingbaihanji.soka.model.workspace.FileTreeModel;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceKind;
import com.bingbaihanji.soka.api.decompiler.DecompilerContext;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.service.decompile.DecompilerRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DecompilerConcurrencyTest {

    private static final DecompilerTypeEnum JADX =
            DecompilerTypeEnum.of("JADX", "1.5.6");


    @TempDir
    Path tempDir;

    @Test
    void decompilesClassesConcurrently() throws Exception {
        assertEquals(Math.max(2, Math.min(8,
                        Runtime.getRuntime().availableProcessors() / 2)),
                DecompilerRunner.decompilerThreads());
        int count = 8;
        List<byte[]> classes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            classes.add(compileClass("Concurrent" + i));
        }
        int threads = Math.max(2, DecompilerRunner.decompilerThreads());
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<String>> futures = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte[] bytes = classes.get(i);
                String path = "com/example/Concurrent" + i + ".class";
                futures.add(executor.submit(() -> DecompilerRunner.decompileWithTimeout(
                        path, bytes, DecompilerTypeEnum.BDEC, DecompilerContext.EMPTY)));
            }
            for (int i = 0; i < count; i++) {
                String source = futures.get(i).get(60, TimeUnit.SECONDS);
                assertNotNull(source);
                assertTrue(source.contains("class Concurrent" + i), source);
            }
            // 同键并发只执行一次, 不同依赖代次及选项不能复用.
            var snapshots = new BdecSnapshots(1, 4096);
            var scope = new Object();
            var loads = new AtomicInteger();
            var start = new CountDownLatch(1);
            var results = new ArrayList<Future<BdecResult>>();
            for (int i = 0; i < count; i++) {
                results.add(executor.submit(() -> {
                    start.await();
                    return snapshots.get(scope, "A", classes.getFirst(), Map.of(),
                            () -> new BdecResult("source" + loads.incrementAndGet()));
                }));
            }
            start.countDown();
            for (var result : results) {
                assertEquals("source1", result.get(10, TimeUnit.SECONDS).decompiledCode());
            }
            assertEquals(1, loads.get());
            var bytes = classes.getFirst();
            var option = Map.of("key", "true");
            assertEquals("other", snapshots.get(scope, "A", bytes, option, () -> new BdecResult("other")).decompiledCode());
            assertEquals("evicted", snapshots.get(scope, "A", bytes, Map.of(),
                    () -> new BdecResult("evicted")).decompiledCode());
            snapshots.invalidate(scope);
            snapshots.get(scope, "A", bytes, Map.of(), () -> new BdecResult("// Bdec partial: missing"));
            snapshots.get(scope, "A", bytes, Map.of(), () -> BdecResult.error(new IllegalStateException()));
            snapshots.get(scope, "A", bytes, Map.of(), () -> new BdecResult("x".repeat(4096)));
            snapshots.get(scope, "A", bytes, Map.of(), () -> {
                snapshots.invalidate(scope);
                return new BdecResult("stale");
            });
            assertEquals("fresh", snapshots.get(scope, "A", bytes, Map.of(),
                    () -> new BdecResult("fresh")).decompiledCode());

            // 真实适配器跨上下文共享同一文本实例, 刷新和关闭都不能复用旧结果.
            String owner = "com/example/Concurrent0";
            var node = new FileTreeNode("Concurrent0.class", owner + ".class", FileTreeNode.NodeTypeEnum.CLASS_FILE);
            node.setCachedBytes(bytes);
            try (var ws = new Workspace("sample", tempDir.toFile(), new FileTreeModel(node), true,
                    null, "v1", WorkspaceKind.APK, null, List.of());
                 var browse = DecompilerRunner.contextForWorkspace(ws, Map.of());
                 var locate = DecompilerRunner.contextForWorkspace(ws, Map.of())) {
                var engine = new BdecDecompiler();
                var text = engine.decompileType(owner, bytes, browse);
                var map = BdecDecompiler.sourceMap(owner, locate, owner, "value()I", Map.of(0, 0, 1, 1, 2, 2));
                assertSame(text, map.orElseThrow().source());
                BdecDecompiler.invalidate(ws);
                assertNotSame(text, engine.decompileType(owner, bytes, locate));
                ws.close();
                assertThrows(CancellationException.class, () -> engine.decompileType(owner, bytes, browse));
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void decompilesJadxClassesConcurrentlyWithoutCorruption() throws Exception {
        int count = 2;
        List<byte[]> classes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            classes.add(compileClass("JadxConcurrent" + i));
        }
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            List<Future<String>> futures = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte[] bytes = classes.get(i);
                String path = "com/example/JadxConcurrent" + i + ".class";
                futures.add(executor.submit(() -> DecompilerRunner.decompileWithTimeout(
                        path, bytes, DecompilerFactory.resolveAvailable(JADX), DecompilerContext.EMPTY)));
            }
            for (int i = 0; i < count; i++) {
                String source = futures.get(i).get(60, TimeUnit.SECONDS);
                assertNotNull(source);
                assertTrue(source.contains("class JadxConcurrent" + i), source);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private byte[] compileClass(String className) throws Exception {
        Path sourceDir = Files.createDirectories(tempDir.resolve("src"));
        Path outputDir = Files.createDirectories(tempDir.resolve("classes"));
        Path sourceFile = sourceDir.resolve(className + ".java");
        Files.writeString(sourceFile,
                "package com.example; public class " + className + " { public int value() {return 1;} }",
                StandardCharsets.UTF_8);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "tests require a JDK compiler");
        int exit = compiler.run(null, null, null, "--release", "17",
                "-d", outputDir.toString(), sourceFile.toString());
        assertEquals(0, exit, "test class should compile");
        return Files.readAllBytes(outputDir.resolve("com/example/" + className + ".class"));
    }
}
