package com.bingbaihanji.bdec.dex;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 无异常边的前向判定树. 各路径独立求值, 不把字段读取或调用提升到短路条件之前. */
final class DexBranchTree {
    private final Map<Integer, DexExceptionGraph.Node> nodes = new HashMap<>();
    private final Map<Integer, Integer> lines = new HashMap<>();
    private final Set<Integer> structural = new HashSet<>();
    private final StringBuilder text;
    private final DexTypedMethod method;
    private final String result;
    private final short[] words;
    private final int registers;
    private int row = 2;
    private int budget = 1024;

    // 回边由独立循环识别器处理. 这里拒绝回边, 避免把循环错误展开为单次判断.
    DexBranchTree(DexCode code, DexExceptionGraph graph, DexTypedMethod method, String result, String header) {
        require(code.handlers().isEmpty());
        this.method = method;
        this.result = result;
        words = code.units();
        registers = code.registers();
        text = new StringBuilder(header);
        for (var node : graph.nodes()) {
            require(node.next().stream().allMatch(next -> next > node.pc()));
            nodes.put(node.pc(), node);
        }
    }

    // 整张图必须被消费, 不发布包含不可达指令的部分结果.
    DexFrontend.Preview emit(DexTypedRegisters slots) {
        path(0, slots, 1);
        require(lines.keySet().equals(nodes.keySet()));
        return new DexFrontend.Preview(text.append("}\n").toString(), lines, structural, List.of());
    }

    // 每个叶子都返回, 因而不必跨分支引入未初始化的合并局部变量.
    private void path(int pc, DexTypedRegisters slots, int depth) {
        require(depth <= 16);
        int start = pc;
        while (true) {
            require(--budget >= 0);
            var node = nodes.get(pc);
            int op = words[pc] & 255;
            if (op >= 0xe && op <= 0x11) {
                append(method.segment(start, pc + 1, result, slots, true), depth);
                return;
            }
            if (node.next().size() == 2) {
                append(method.segment(start, pc, result, slots, false), depth);
                var test = DexCondition.read(words, pc, registers).orElseThrow(IllegalArgumentException::new);
                locate(pc, row, false);
                line(depth, "if (" + DexPureChoice.predicate(slots, test, true) + ") {");
                path(node.next().getFirst(), slots.copy(), depth + 1);
                line(depth, "} else {");
                path(test.target(), slots, depth + 1);
                line(depth, "}");
                return;
            }
            require(node.next().size() == 1);
            if (op >= 0x28 && op <= 0x2a) {
                append(method.segment(start, pc, result, slots, false), depth);
                locate(pc, row, true);
                start = node.next().getFirst();
            }
            pc = node.next().getFirst();
        }
    }

    // 片段的第一层缩进已经由直线发射器生成.
    private void append(DexFrontend.Preview part, int depth) {
        part.lines().forEach((pc, relative) -> locate(pc, row + relative - 1, part.structural().contains(pc)));
        part.source().lines().forEach(source -> line(depth - 1, source));
    }

    // 只允许复制纯尾部. 共享位置不能声称与其中任意一条路径一一对应.
    private void locate(int pc, int line, boolean inferred) {
        if (lines.putIfAbsent(pc, line) != null) {
            int op = words[pc] & 255;
            require(op >= 1 && op <= 9 || op >= 0xe && op <= 0x19 || op >= 0x28 && op <= 0x2a);
            inferred = true;
        }
        if (inferred) {
            structural.add(pc);
        }
    }

    // 限制菱形图展开后的源码总量.
    private void line(int depth, String source) {
        text.append("    ".repeat(depth)).append(source).append('\n');
        require(text.length() <= 65536);
        row++;
    }
}
