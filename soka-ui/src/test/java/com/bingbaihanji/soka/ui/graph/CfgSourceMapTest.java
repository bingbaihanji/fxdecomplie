package com.bingbaihanji.soka.ui.graph;

import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.bingbaihanji.soka.decompiler.BdecDecompiler;
import com.bingbaihanji.soka.decompiler.BdecDecompiler.MethodPreview;
import com.bingbaihanji.soka.service.navigation.JavaFlowSource;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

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
            var fail = BdecDecompiler.preview(bytes, "Tiny", "fail", handler).orElseThrow();
            assertTrue(fail.structural().isEmpty());
            assertTrue(fail.lines().get(fail.rows().get(1)).contains(" / "));
            assertTrue(fail.lines().get(fail.rows().get(1) + 1).contains("catch (java.lang.ArithmeticException"));
            assertTrue(fail.lines().get(fail.rows().getLast()).strip().startsWith("return "));
        }
    }

    // 两种 D8 布局都要保留构造行的所有块, 但只有初始化调用是精确来源.
    @Test
    void nativeProtectedRowsKeepEveryMatchingBlock() throws Exception {
        for (boolean debug : List.of(true, false)) {
            String sample = debug ? "/dex/Protected-debug.dex" : "/dex/Protected-release.dex";
            try (var in = getClass().getResourceAsStream(sample)) {
                byte[] bytes = in.readAllBytes();
                var create = protectedPreview(bytes, "create", List.of(7, 10, 13, 14));
                assertTrue(create.lines().get(create.rows().getFirst()).contains("new Probe("));
                assertEquals(create.rows().getFirst(), create.rows().get(6));
                var locked = protectedPreview(bytes, "locked", List.of(0, 1, 3, 5));
                assertTrue(locked.lines().get(locked.rows().getFirst()).contains("synchronized (this)"));
                assertSharedRow(locked, "}", 3, 5, 6, 7);

                // 期望值按原始 code-unit 地址列出, 不把处理器前缀和异常清理副本算作精确指令.
                var check = protectedPreview(bytes, "check", debug
                        ? List.of(0, 1, 4, 5, 6, 14, 17, 20, 21, 22, 24, 26, 27, 30, 33, 34, 37,
                                49, 52, 65, 68, 69, 76, 79)
                        : List.of(0, 1, 4, 5, 13, 16, 19, 20, 21, 24, 25, 28, 31, 42, 45, 50, 53, 54, 59, 62));
                int allocation = debug ? 5 : 4;
                assertSharedRow(check, "new Probe(", allocation, allocation + 5);
                assertTrue(check.lines().get(check.rows().get(debug ? 22 : 17)).contains("Protected.close("));
                if (debug) {
                    assertSharedRow(check, "finally", 24, 25, 26, 27, 28);
                    assertSharedRow(check, "IllegalArgumentException", 38, 39, 40, 50, 51, 52, 53, 54, 55);
                    assertSharedRow(check, "SecurityException", 35, 36, 37, 41, 42, 43, 44, 45, 46);
                } else {
                    assertSharedRow(check, "finally", 19, 20, 21, 22);
                    assertSharedRow(check, "IllegalArgumentException", 36, 37, 38, 39);
                    assertSharedRow(check, "SecurityException", 29, 30, 31, 32);
                }
            }
        }
    }

    // 按指令序号检查共享的结构锚点, 不依赖声明行数.
    private static void assertSharedRow(MethodPreview preview, String token, int first, int... others) {
        int row = preview.rows().get(first);
        assertTrue(preview.lines().get(row).contains(token));
        for (int index : others) {
            assertEquals(row, preview.rows().get(index));
        }
    }

    // 从真实 Smali 构图并逐行反查, 同一行的结构块不能借用其他块的精确标记.
    private static MethodPreview protectedPreview(byte[] bytes, String name, List<Integer> exactOffsets)
            throws Exception {
        var flow = CfgAnalyzer.dexMethod(bytes, "Protected", name, name.equals("check") ? "(IIII)I" : "(I)I");
        var graph = CfgAnalyzer.analyzeDex("Protected", name, flow);
        var map = new CfgSourceMap(graph);
        var preview = BdecDecompiler.preview(bytes, "Protected", name, flow).orElseThrow();
        var code = flow.instructions();
        assertEquals(code.size(), preview.rows().size());
        assertEquals(exactOffsets, IntStream.range(0, code.size()).filter(i -> !preview.structural().contains(i))
                .mapToObj(i -> code.get(i).dexOffset()).toList(), name);
        for (int row : preview.rows().stream().distinct().toList()) {
            assertTrue(row >= 0 && row < preview.lines().size());
            var matches = graph.blocks().values().stream()
                    .filter(b -> preview.rows().subList(b.start(), b.end()).contains(row)).toList();
            var indices = IntStream.range(0, code.size()).filter(i -> preview.rows().get(i) == row).boxed().toList();
            assertEquals(Set.copyOf(indices.stream().flatMap(i -> map.atInstruction(i).stream()).toList()),
                    Set.copyOf(matches));
            var exact = indices.stream().filter(i -> !preview.structural().contains(i)).toList();
            for (var block : matches) {
                assertEquals(exact.stream().anyMatch(i -> block.start() <= i && i < block.end()),
                        preview.exactAt(row, block.start(), block.end()));
            }
            if (name.equals("check") && preview.lines().get(row).contains("new Probe(")) {
                assertEquals(3, matches.size());
            }
            if (exact.size() > 1 || !exact.isEmpty() && code.get(exact.getLast()).opcode().equals("move-result")) {
                assertEquals(List.of(exact.getFirst(), exact.getFirst() + 1), exact);
                assertEquals(map.atInstruction(exact.getFirst()), map.atInstruction(exact.getLast()));
                assertTrue(code.get(exact.getFirst()).opcode().startsWith("invoke-"));
                assertEquals("move-result", code.get(exact.getLast()).opcode());
            }
        }
        return preview;
    }

    // 指令完全相同也不能接受损坏的保护范围或颠倒的同区间捕获顺序.
    @Test
    void nativePreviewRejectsCorruptOrReorderedHandlers() throws Exception {
        try (var in = getClass().getResourceAsStream("/dex/Protected-debug.dex")) {
            byte[] bytes = in.readAllBytes();
            var check = CfgAnalyzer.dexMethod(bytes, "Protected", "check", "(IIII)I");
            var handlers = new ArrayList<>(check.handlers());
            Collections.swap(handlers, 0, 1);
            var wrong = new MethodFlow(check.descriptor(), check.instructions(), check.transfers(), handlers);
            assertTrue(BdecDecompiler.preview(bytes, "Protected", "check", wrong).isEmpty());

            // locked 的指令起点是 1036, 9 个代码单元加对齐后为 try_item, 将 insn_count 清零.
            var locked = CfgAnalyzer.dexMethod(bytes, "Protected", "locked", "(I)I");
            int count = 1036 + 20 + 4;
            assertEquals(5, bytes[count]);
            bytes[count] = 0;
            assertTrue(BdecDecompiler.preview(bytes, "Protected", "locked", locked).isEmpty());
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
            var staticRead = CfgAnalyzer.dexMethod(bytes, "Members", "readStatic", "()I");
            var source = BdecDecompiler.preview(bytes, "Members", "readStatic", staticRead).orElseThrow();
            assertEquals("sget", staticRead.instructions().getFirst().opcode());
            assertTrue(source.lines().get(source.rows().getFirst()).contains(" = Members.shared;"));
            assertTrue(source.rows().getFirst() < source.rows().getLast());
            var unsupported = CfgAnalyzer.dexMethod(bytes, "Members", "floatAt", "(I)I");
            assertTrue(BdecDecompiler.preview(bytes, "Members", "floatAt", unsupported).isEmpty());
            assertFalse(CfgAnalyzer.analyzeDex("Members", "floatAt", unsupported).blocks().isEmpty());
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
