package com.bingbaihanji.soka.ui.graph;

import com.bingbaihanji.bdec.dex.DexFrontend;
import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.decompiler.BdecDecompiler;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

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

    private static byte[] read(String owner, String mode) throws Exception {
        String simple = owner.substring(owner.lastIndexOf('/') + 1);
        try (var input = NativeDexCandidateTest.class.getResourceAsStream("/dex/" + simple + "-" + mode + ".dex")) {
            return input.readAllBytes();
        }
    }
}
