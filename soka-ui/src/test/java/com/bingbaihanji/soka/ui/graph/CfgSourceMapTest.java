package com.bingbaihanji.soka.ui.graph;

import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.bingbaihanji.soka.decompiler.BdecDecompiler;
import com.bingbaihanji.soka.service.navigation.JavaFlowSource;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 验证真实地址, 结构语句和无独立源码的跳板不会混淆. */
class CfgSourceMapTest {
    private static final MethodFlow FLOW = new MethodFlow("()V", List.of(
            new MethodFlow.Instruction("goto", "goto :next", 0, -1),
            new MethodFlow.Instruction("return-void", "return-void", 2, -1)),
            Map.of(0, MethodFlow.jump(0, 1, false), 1, List.of()), List.of());
    private static final String SOURCE = "void run() {\n    return;\n}";
    private static final List<DexDecompiler.Position> POINTS = List.of(new DexDecompiler.Position("A", "run()V", 2, 1));
    private final CfgSourceMap links = new CfgSourceMap(CfgAnalyzer.analyzeDex("A", "run", FLOW));

    @Test
    void nativePreviewUsesCodeUnitsNotInstructionOrdinals() throws Exception {
        try (var in = getClass().getResourceAsStream("/dex/Tiny.dex")) {
            byte[] bytes = in.readAllBytes();
            var flow = CfgAnalyzer.dexMethod(bytes, "Tiny", "calc", "(II)I");
            assertEquals(List.of(0, 1, 3), flow.instructions().stream().map(MethodFlow.Instruction::dexOffset).toList());
            var preview = BdecDecompiler.preview(bytes, "Tiny", "calc", flow).orElseThrow();
            assertEquals(List.of(1, 2, 3), preview.rows());
            assertTrue(preview.lines().get(3).strip().startsWith("return "));
            var wrong = new MethodFlow(flow.descriptor(), flow.instructions().reversed(), Map.of(), List.of());
            assertTrue(BdecDecompiler.preview(bytes, "Tiny", "calc", wrong).isEmpty());
            var branch = CfgAnalyzer.dexMethod(bytes, "Tiny", "test", "(I)I");
            var fork = BdecDecompiler.preview(bytes, "Tiny", "test", branch).orElseThrow();
            // 指令顺序和源码顺序不同. 两个返回块各自保留真实的行, 不按行号排序.
            assertEquals(3, CfgAnalyzer.analyzeDex("Tiny", "test", branch).blocks().size());
            assertTrue(fork.lines().get(fork.rows().get(0)).strip().startsWith("if"));
            assertTrue(fork.rows().get(1) > fork.rows().get(3));
            var merge = CfgAnalyzer.dexMethod(bytes, "Tiny", "safe", "(II)I");
            var guarded = BdecDecompiler.preview(bytes, "Tiny", "safe", merge).orElseThrow();
            assertTrue(guarded.lines().get(guarded.rows().get(1)).contains(" / "));
            assertTrue(guarded.rows().stream().noneMatch(i -> guarded.lines().get(i).strip().startsWith("joined")));
            var handler = CfgAnalyzer.dexMethod(bytes, "Tiny", "fail", "(I)I");
            assertTrue(BdecDecompiler.preview(bytes, "Tiny", "fail", handler).isEmpty());
        }
    }

    @Test
    void nativeFieldReadsMatchSmaliOrderAndRejectUnsupportedAccess() throws Exception {
        try (var in = getClass().getResourceAsStream("/dex/Members.dex")) {
            byte[] bytes = in.readAllBytes();
            var flow = CfgAnalyzer.dexMethod(bytes, "Members", "ordered", "(I)I");
            var preview = BdecDecompiler.preview(bytes, "Members", "ordered", flow).orElseThrow();
            assertEquals(List.of(0, 2, 4, 6, 7, 9, 10, 11),
                    flow.instructions().stream().map(MethodFlow.Instruction::dexOffset).toList());
            assertEquals(1, CfgAnalyzer.analyzeDex("Members", "ordered", flow).blocks().size());
            var tokens = List.of("this.stamp", "this.items", "[p0]", " + ", "this.stamp", " / ", " + ", "return ");
            int previous = -1;
            for (int i = 0; i < tokens.size(); i++) {
                int row = preview.rows().get(i);
                assertTrue(row > previous);
                assertTrue(preview.lines().get(row).contains(tokens.get(i)));
                previous = row;
            }
            for (String name : List.of("write", "floatLength")) {
                var other = CfgAnalyzer.dexMethod(bytes, "Members", name, name.equals("write") ? "(I)I" : "()I");
                var source = BdecDecompiler.preview(bytes, "Members", name, other).orElseThrow();
                assertTrue(source.lines().get(source.rows().getFirst()).contains(
                        name.equals("write") ? "this.count = p0" : "this.samples"));
            }
            var unsupported = CfgAnalyzer.dexMethod(bytes, "Members", "readStatic", "()I");
            assertTrue(BdecDecompiler.preview(bytes, "Members", "readStatic", unsupported).isEmpty());
            assertFalse(CfgAnalyzer.analyzeDex("Members", "readStatic", unsupported).blocks().isEmpty());
        }
    }

    @Test
    void nativeCallPairsShareExactlyOneRowAndBlock() throws Exception {
        try (var in = getClass().getResourceAsStream("/dex/Calls.dex")) {
            byte[] bytes = in.readAllBytes();
            var flow = CfgAnalyzer.dexMethod(bytes, "Calls", "orDefault", "()I");
            var graph = CfgAnalyzer.analyzeDex("Calls", "orDefault", flow);
            var preview = BdecDecompiler.preview(bytes, "Calls", "orDefault", flow).orElseThrow();
            assertEquals(List.of(0, 2, 5, 6, 8, 10, 13, 14),
                    flow.instructions().stream().map(MethodFlow.Instruction::dexOffset).toList());
            assertEquals(6, preview.rows().stream().distinct().count());
            for (int index : List.of(1, 5)) {
                int row = preview.rows().get(index);
                assertEquals(row, preview.rows().get(index + 1));
                assertTrue(preview.lines().get(row).contains(index == 1 ? "parseInt(" : "this.twice("));
                var matches = graph.blocks().values().stream().filter(block ->
                        preview.rows().subList(block.start(), block.end()).contains(row)).toList();
                assertEquals(1, matches.size());
                assertTrue(matches.getFirst().start() <= index && matches.getFirst().end() > index + 1);
            }
            var split = new MethodFlow(flow.descriptor(), flow.instructions(),
                    Map.of(3, MethodFlow.jump(3, 6, true)), List.of());
            assertTrue(BdecDecompiler.preview(bytes, "Calls", "orDefault", split).isEmpty());
        }
    }

    @Test
    void nativeTransferPreservesEachWriteAndLoopCall() throws Exception {
        try (var in = getClass().getResourceAsStream("/dex/Transfers.dex")) {
            byte[] bytes = in.readAllBytes();
            var shift = CfgAnalyzer.dexMethod(bytes, "Transfers", "shift", "(II)I");
            var preview = BdecDecompiler.preview(bytes, "Transfers", "shift", shift).orElseThrow();
            var writes = java.util.stream.IntStream.range(0, shift.instructions().size())
                    .filter(i -> shift.instructions().get(i).opcode().equals("iput"))
                    .mapToObj(preview.rows()::get).toList();
            assertEquals(3, writes.stream().distinct().count());
            assertTrue(preview.lines().get(writes.getFirst()).contains("this.page = "));
            assertTrue(preview.lines().get(writes.get(1)).contains("this.row = "));
            assertTrue(preview.lines().get(writes.getLast()).contains("this.row = "));
            var scan = CfgAnalyzer.dexMethod(bytes, "Transfers", "scan", "(I)I");
            var loop = BdecDecompiler.preview(bytes, "Transfers", "scan", scan).orElseThrow();
            assertEquals(scan.instructions().size() - 1, loop.rows().stream().distinct().count());
            assertEquals(1, loop.lines().stream().filter(line -> line.contains("Transfers.test(")).count());
        }
    }

    @Test
    void nativeLoopAndDiamondKeepRealTransferRows() throws Exception {
        try (var in = getClass().getResourceAsStream("/dex/Tiny.dex")) {
            byte[] bytes = in.readAllBytes();
            var addresses = Map.of("loop", List.of(0, 1, 3, 5, 6), "triangle", List.of(0, 1, 3, 4, 6, 7),
                    "diamond", List.of(0, 2, 4, 5, 7, 9), "multi", List.of(0, 2, 4, 5, 7, 8, 9));
            for (var name : addresses.keySet()) {
                boolean loop = name.equals("loop") || name.equals("triangle");
                var flow = CfgAnalyzer.dexMethod(bytes, "Tiny", name, loop ? "(I)I" : "(II)I");
                assertEquals(addresses.get(name), flow.instructions().stream().map(MethodFlow.Instruction::dexOffset).toList());
                var graph = CfgAnalyzer.analyzeDex("Tiny", name, flow);
                var preview = BdecDecompiler.preview(bytes, "Tiny", name, flow).orElseThrow();
                assertEquals(flow.instructions().size(), preview.rows().stream().distinct().count());
                for (int i = 0; i < flow.instructions().size(); i++) {
                    int index = i;
                    assertEquals(1, graph.blocks().values().stream().filter(b -> b.start() <= index && index < b.end()).count());
                    String line = preview.lines().get(preview.rows().get(i)).strip();
                    String opcode = flow.instructions().get(i).opcode();
                    if (opcode.startsWith("goto")) {
                        assertEquals(loop ? "continue;" : "break;", line);
                        assertEquals(loop, flow.transfers().get(i).getFirst().index() < i);
                    } else if (opcode.startsWith("if-")) {
                        assertTrue(line.startsWith("if ("));
                    } else if (opcode.equals("return")) {
                        assertTrue(line.startsWith("return "));
                    } else {
                        assertTrue(line.contains(" = "));
                    }
                }
            }
        }
    }

    @Test
    void nativeSwitchMapsSharedTargetsButNotPayloadOrPadding() throws Exception {
        try (var in = getClass().getResourceAsStream("/dex/Tiny.dex")) {
            byte[] bytes = in.readAllBytes();
            for (String name : List.of("dense", "sparse")) {
                boolean packed = name.equals("dense");
                var flow = CfgAnalyzer.dexMethod(bytes, "Tiny", name, "(I)I");
                var preview = BdecDecompiler.preview(bytes, "Tiny", name, flow).orElseThrow();
                var targets = flow.transfers().get(0);
                assertEquals(targets.size() + 1, CfgAnalyzer.analyzeDex("Tiny", name, flow).blocks().size());
                assertEquals(packed ? 43 : 40, flow.instructions().getLast().dexOffset());
                assertEquals(flow.instructions().size(), preview.rows().stream().distinct().count());
                assertTrue(preview.lines().get(preview.rows().getFirst()).strip().startsWith("switch"));
                var fallback = targets.stream().filter(MethodFlow.Target::fallback).findFirst().orElseThrow();
                assertEquals(packed ? List.of(5) : List.of(), fallback.cases());
                var keys = packed ? List.of(1, 2) : List.of(-450, 800);
                var shared = targets.stream().filter(t -> t.cases().equals(keys)).findFirst().orElseThrow();
                int row = preview.rows().get(shared.index());
                assertEquals("case " + keys.getFirst() + ":", preview.lines().get(row - 2).strip());
                assertEquals("case " + keys.getLast() + ":", preview.lines().get(row - 1).strip());
                assertTrue(preview.lines().get(row).strip().endsWith(packed ? "= 4;" : "= 77;"));
            }
        }
    }

    @Test
    void staleAndAmbiguousOffsetsAreIgnored() {
        for (var flow : List.of(new MethodFlow("()V", List.of(), Map.of(), List.of()),
                new MethodFlow("(I)V", FLOW.instructions(), FLOW.transfers(), List.of()),
                new MethodFlow("()V", List.of(FLOW.instructions().getLast(), FLOW.instructions().getLast()),
                        FLOW.transfers(), List.of()))) {
            links.addPositions(flow, "A", "run()V", SOURCE, SOURCE, POINTS);
        }
        links.addPositions(FLOW, "A", "run()V", SOURCE.replace("return;", "call();"), SOURCE, POINTS);
        links.addPositions(FLOW, "B", "run()V", SOURCE, SOURCE, POINTS);
        assertTrue(links.atRow(1).isEmpty());
    }

    @Test
    void jumpDoesNotBorrowExactOrigin() {
        links.addPositions(FLOW, "A", "run()V", "/* FXD: note */\n" + SOURCE, SOURCE, POINTS);
        links.addStructure(FLOW, new JavaFlowSource(null, List.of()));
        var jump = links.atInstruction(0).getFirst();
        var exit = links.atInstruction(1).getFirst();
        assertEquals(List.of(jump, exit), links.atRow(2));
        assertEquals(CfgSourceMap.Origin.SYNTHETIC, links.first(jump).orElseThrow().origin());
        assertEquals(new CfgSourceMap.Line(2, true), links.first(exit).orElseThrow());
        assertTrue(links.atInstruction(2).isEmpty());
    }

    @Test
    void singleBooleanReturnKeepsValueBlocksSeparateFromTrampoline() {
        var map = booleanReturn("v0", 17, 5, "iget-boolean");
        assertEquals(5, map.atRow(1).size());
        assertTrue(map.first(map.atInstruction(0).getFirst()).orElseThrow().exact());
        assertEquals(CfgSourceMap.Origin.SYNTHETIC, map.first(map.atInstruction(2).getFirst()).orElseThrow().origin());
        for (int i : List.of(3, 5, 6)) {
            assertEquals(new CfgSourceMap.Line(1, false), map.first(map.atInstruction(i).getFirst()).orElseThrow());
        }
    }

    @Test
    void unrelatedValuesAndUnsafeBooleanBranchesDoNotInheritReturnRow() {
        for (var map : List.of(booleanReturn("v1", 17, 5, "iget-boolean"),
                booleanReturn("v0", 18, 5, "iget-boolean"), booleanReturn("v0", 17, 0, "iget-boolean"),
                booleanReturn("v0", 17, 5, "invoke-static"))) {
            assertTrue(map.first(map.atInstruction(6).getFirst()).isEmpty());
        }
    }

    private static CfgSourceMap booleanReturn(String register, int line, int jumpIndex, String read) {
        var flow = new MethodFlow("()Z", List.of(
                new MethodFlow.Instruction(read, read + " v0, p0, LA;->flag:Z", 0, 17),
                new MethodFlow.Instruction("if-eqz", "if-eqz v0, :zero", 2, 17),
                new MethodFlow.Instruction("goto", "goto :one", 4, 17),
                new MethodFlow.Instruction("const/4", "const/4 v0, 0", 5, 17),
                new MethodFlow.Instruction("goto", "goto :exit", 6, 17),
                new MethodFlow.Instruction("const/4", "const/4 " + register + ", 1", 7, line),
                new MethodFlow.Instruction("return", "return v0", 8, 17)),
                Map.of(1, MethodFlow.jump(1, 3, true), 2, MethodFlow.jump(2, jumpIndex, false),
                        4, MethodFlow.jump(4, 6, false), 6, List.of()), List.of());
        var map = new CfgSourceMap(CfgAnalyzer.analyzeDex("A", "test", flow));
        String source = "boolean test() {\n    return flag;\n}";
        map.addPositions(flow, "A", "test()Z", source, source, List.of(new DexDecompiler.Position("A", "test()Z", 0, 1)));
        var target = new JavaSymbolResolver.Target(new JavaSymbolResolver.Symbol("A", "test", "()Z"),
                new JavaSymbolResolver.Declaration(1, 0, 0, source.length(), 3), false);
        map.addStructure(flow, new JavaFlowSource(target,
                List.of(new JavaFlowSource.Point(JavaFlowSource.Kind.RETURN, 1, null, -1))));
        return map;
    }

    @Test
    void implicitExitAndExplicitReturnHaveDifferentOrigins() {
        var target = new JavaSymbolResolver.Target(new JavaSymbolResolver.Symbol("A", "run", "()V"),
                new JavaSymbolResolver.Declaration(1, 0, 0, SOURCE.length(), 3), false);
        var exit = links.atInstruction(1).getFirst();
        links.addStructure(FLOW, new JavaFlowSource(target, List.of()));
        assertEquals(CfgSourceMap.Origin.SYNTHETIC, links.lineAt(exit, 2).orElseThrow().origin());
        var explicit = new CfgSourceMap(CfgAnalyzer.analyzeDex("A", "run", FLOW));
        explicit.addStructure(FLOW, new JavaFlowSource(target,
                List.of(new JavaFlowSource.Point(JavaFlowSource.Kind.RETURN, 1, null, -1))));
        assertEquals(CfgSourceMap.Origin.STRUCTURE, explicit.lineAt(exit, 1).orElseThrow().origin());
        explicit.addPositions(FLOW, "A", "run()V", SOURCE, SOURCE, POINTS);
        assertTrue(explicit.first(exit).orElseThrow().exact());
    }
}
