package com.bingbaihanji.soka.ui.graph;

import com.bingbaihanji.bdec.dex.DexFrontend;
import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.decompiler.BdecDecompiler;
import com.bingbaihanji.soka.service.android.ApkWorkspaceLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 整类候选仍在验收阶段, 不直接覆盖宿主当前的整类转换和导航结果. */
class NativeDexCandidateTest {
    /** 两条独立解码路径对齐每条指令及精确来源, 不把结构锚点作为插件的精确位置. */
    @Test
    void crossCheckCompleteCandidatesAgainstSmaliAndCfg() throws Exception {
        for (String mode : List.of("debug", "release")) {
            int methods = 0;
            for (String owner : List.of("Typed", "Choices", "Cleanup", "Resources", "sample/Combine")) {
                var bytes = read(owner, mode);
                var whole = DexFrontend.assessClass(List.of(bytes), owner).preview().orElseThrow();
                for (var key : whole.lines().keySet()) {
                    verify(bytes, owner, key, whole);
                    methods++;
                }
            }
            assertEquals(44, methods);
        }
    }

    /** 对照两版 Scalar 的整类候选, 逐条校验 10 个静态方法的源码和 CFG 映射. */
    @Test
    void crossCheckScalarMappings() throws Exception {
        String owner = "Scalar";
        // 固定完整签名, 避免遗漏的方法随候选一起被跳过, 也不把构造器计入样本.
        var methods = List.of("add(FF)F", "subtract(DD)D", "toFloat(I)F", "scale(F)F", "divide(D)D", "offset(J)J",
                "passTrue()Z", "echoBoolean(Z)Z", "passNull()Ljava/lang/Object;",
                "echoObject(Ljava/lang/Object;)Ljava/lang/Object;");
        for (String mode : List.of("debug", "release")) {
            var bytes = read(owner, mode);
            var whole = DexFrontend.assessClass(List.of(bytes), owner).preview().orElseThrow();
            for (String key : methods) {
                assertTrue(whole.lines().containsKey(key), mode + ": " + key);
                verify(bytes, owner, key, whole);
            }
        }
    }

    /** 泛型方法仍按擦除原型反查, 数组访问和浮点比较必须能区分源码行. */
    @Test
    void crossCheckGenericPhisAndBranchLoops() throws Exception {
        for (String mode : List.of("debug", "release")) {
            for (String owner : List.of("GenericPhi", "BranchLoops")) {
                byte[] bytes = read(owner, mode);
                var candidate = DexFrontend.assessClass(List.of(bytes), owner);
                var whole = candidate.preview().orElseThrow(() -> new AssertionError(mode + ": " + candidate));
                assertEquals(6, whole.lines().size());
                for (String key : whole.lines().keySet()) {
                    verify(bytes, owner, key, whole);
                }
                if (owner.equals("GenericPhi")) {
                    assertTrue(whole.source().contains("<T> T choose("));
                    assertTrue(whole.source().contains("java.util.List<java.lang.String> list("));
                } else {
                    var rows = whole.lines().get("search([FIF)I");
                    assertTrue(rows.get(1) < rows.get(3) && rows.get(3) < rows.get(5));
                    assertEquals(Set.of(7, 11), whole.structural().get("search([FIF)I"));
                }
            }
        }
    }

    private static void verify(byte[] bytes, String owner, String key, DexFrontend.ClassPreview whole) throws Exception {
        String name = key.substring(0, key.indexOf('('));
        var flow = CfgAnalyzer.dexMethod(bytes, owner, name, key.substring(name.length()));
        var preview = BdecDecompiler.preview(bytes, owner, name, flow).orElseThrow(() -> new AssertionError(key));
        var graph = CfgAnalyzer.analyzeDex(owner, name, flow);
        var links = new CfgSourceMap(graph);
        var rows = whole.lines().get(key);
        var inferred = whole.structural().get(key);
        var source = whole.source().lines().toList();
        var exact = rows.entrySet().stream().filter(e -> !inferred.contains(e.getKey()))
                .map(e -> new DexDecompiler.Position(owner, key, e.getKey(), e.getValue() - 1)).toList();
        links.addPositions(flow, owner, key, whole.source(), whole.source(), exact);
        assertEquals(rows.size(), flow.instructions().size(), key);
        for (int i = 0; i < flow.instructions().size(); i++) {
            int pc = flow.instructions().get(i).dexOffset();
            int row = rows.get(pc) - 1;
            assertEquals(preview.lines().get(preview.rows().get(i)).strip(), source.get(row).strip(), key);
            assertEquals(preview.structural().contains(i), inferred.contains(pc), key);
            assertFalse(links.atInstruction(i).isEmpty(), key);
            if (!inferred.contains(pc)) {
                assertTrue(links.atRow(row).containsAll(links.atInstruction(i)), key);
            }
        }
    }

    /** 共享的清理调用只能作为多个出口的结构位置, 不能默认选择一个精确块. */
    @Test
    void sharedCleanupDoesNotInventAnExactBlock() throws Exception {
        for (String mode : List.of("debug", "release")) {
            var bytes = read("Cleanup", mode);
            var flow = CfgAnalyzer.dexMethod(bytes, "Cleanup", "multi", "(I)I");
            var preview = BdecDecompiler.preview(bytes, "Cleanup", "multi", flow).orElseThrow();
            var links = new CfgSourceMap(CfgAnalyzer.analyzeDex("Cleanup", "multi", flow));
            var blocks = new HashSet<CfgAnalyzer.Range>();
            var offsets = new HashSet<Integer>();
            for (int i = 0; i < preview.rows().size(); i++) {
                int row = preview.rows().get(i);
                if (preview.lines().get(row).contains("Actions.clean(")) {
                    assertTrue(preview.structural().contains(i));
                    offsets.add(flow.instructions().get(i).dexOffset());
                    blocks.addAll(links.atInstruction(i));
                }
            }
            assertEquals(Set.of(6, 15), offsets);
            assertEquals(2, blocks.size());
        }
    }

    /** 无法证明匿名类捕获槽的源码名称时, 保留 CFG 和 Smali, 不生成不可编译的片段. */
    @Test
    void capturedLocalKeepsOnlyTheVerifiedGraph() throws Exception {
        for (String mode : List.of("debug", "release")) {
            var bytes = read("Capture", mode);
            var flow = CfgAnalyzer.dexMethod(bytes, "Capture$1", "hasNext", "()Z");
            assertFalse(CfgAnalyzer.analyzeDex("Capture$1", "hasNext", flow).blocks().isEmpty());
            assertTrue(BdecDecompiler.preview(bytes, "Capture$1", "hasNext", flow).isEmpty());
        }
    }

    /** 用真实 APK 工作区的延迟读取路径校验分离 DEX, 同名类冲突和关闭后的回退. */
    @Test
    void resolveAcrossDexOnlyInUniqueActiveWorkspace(@TempDir Path dir) throws Exception {
        String owner = "sample/Across";
        String descriptor = "(Lsample/AcrossChild;)I";
        for (String mode : List.of("debug", "release")) {
            byte[] main = read("Across", mode);
            byte[] deps = read("AcrossDeps", mode);
            var flow = CfgAnalyzer.dexMethod(main, owner, "viaTag", descriptor);
            for (int count : List.of(2, 3)) {
                var apk = dir.resolve(mode + count + ".apk");
                try (var zip = new ZipOutputStream(Files.newOutputStream(apk))) {
                    for (int i = 1; i <= count; i++) {
                        zip.putNextEntry(new ZipEntry(i == 1 ? "classes.dex" : "classes" + i + ".dex"));
                        zip.write(i == 1 ? main : deps);
                        zip.closeEntry();
                    }
                }
                var workspace = ApkWorkspaceLoader.load(apk.toFile(), mode);
                try (workspace) {
                    var result = BdecDecompiler.previewWorkspace(workspace, main, owner, "viaTag", flow);
                    assertEquals(count == 2, result.isPresent());
                    if (result.isPresent()) {
                        assertTrue(result.get().lines().stream().anyMatch(line -> line.contains("(sample.AcrossTag)")));
                        assertEquals(flow.instructions().size(), result.get().rows().size());
                    }
                }
                assertTrue(BdecDecompiler.previewWorkspace(workspace, main, owner, "viaTag", flow).isEmpty());
            }
        }
    }

    /** 让宿主独立解码异常区间, 捕获回调和各类清理出口, 不依赖同一套编解码自证. */
    @Test
    void crossCheckExceptionAndCaptureMappings() throws Exception {
        for (String mode : List.of("debug", "release")) {
            for (String owner : List.of("Guarded", "Recover", "LoopExit", "sample/Deferred")) {
                byte[] bytes = read(owner, mode);
                var whole = DexFrontend.assessClass(List.of(bytes), owner).preview().orElseThrow();
                for (String key : whole.lines().keySet()) {
                    verify(bytes, owner, key, whole);
                }
            }
        }
    }

    // 加载受控 DEX 样本.
    private static byte[] read(String owner, String mode) throws Exception {
        String simple = owner.substring(owner.lastIndexOf('/') + 1);
        try (var input = NativeDexCandidateTest.class.getResourceAsStream("/dex/" + simple + "-" + mode + ".dex")) {
            return input.readAllBytes();
        }
    }
}
