package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 还原进入同步块前的双条件短路返回, 保留第二次求值的作用域. */
final class DexMonitorPrefix {
    // 首层缩进由直线片段提供, 片段行号从 1 开始.
    private final StringBuilder source = new StringBuilder();
    // 原始指令位置到前缀内行号的映射.
    private final Map<Integer, Integer> lines = new HashMap<>();
    // 保留直线片段中被消除的复制等结构指令.
    private final Set<Integer> structural = new HashSet<>();
    // 下一条语句所在的相对行号.
    private int row = 1;

    // 每次发射独立维护行表和缓冲区.
    private DexMonitorPrefix() {
    }

    // 调用方已核准 void 返回和同步块边界. end 指向不属于本片段的 monitor-enter.
    static DexFrontend.Preview emit(DexCode code, DexTypedMethod method, DexTypedRegisters slots,
                                    int end, DexTypedSsa ssa) {
        short[] words = code.units();
        require(end > 0 && end < words.length && (words[end] & 255) == 0x1d && ssa.loopInputs().containsKey(end));
        var tests = ssa.graph().nodes().stream().takeWhile(node -> node.pc() < end)
                .filter(node -> DexCondition.supports(words[node.pc()] & 255)).toList();
        require(tests.size() == 2);
        int first = tests.getFirst().pc();
        int second = tests.getLast().pc();
        // 两个分支都必须跳到 return-void 后的第一条指令, 不允许绕过任何公共写回.
        int join = second + 3;
        require(join <= end && words[join - 1] == 0x0e);
        var outer = condition(words, first, code.registers(), join);
        var inner = condition(words, second, code.registers(), join);

        var prefix = new DexMonitorPrefix();
        prefix.append(method.segment(0, first, "V", slots, false), 0);
        prefix.open(first, outer, slots, 1);
        var branch = slots.copy();
        prefix.append(method.segment(first + 2, second, "V", branch, false), 1);
        prefix.open(second, inner, branch, 2);
        prefix.append(method.segment(join - 1, join, "V", branch, true), 2);
        prefix.line(2, "}");
        prefix.line(1, "}");

        // 第二次求值可以重写死槽, 但汇合后仍活跃的定义必须在两条边上完全一致.
        slots.retain(branch);
        ssa.loopInputs().get(join).stream().forEach(slots::descriptor);
        prefix.append(method.segment(join, end, "V", slots, false), 0);
        return new DexFrontend.Preview(prefix.source.toString(), prefix.lines, prefix.structural, List.of());
    }

    // 只接受已建图的前向条件, 不将跳往其他位置的路径合并.
    private static DexCondition condition(short[] words, int pc, int registers, int join) {
        var test = DexCondition.read(words, pc, registers).orElseThrow(IllegalArgumentException::new);
        require(test.target() == join);
        return test;
    }

    // 顺序后继才执行下一次求值或提前返回, 因此使用分支的反向谓词.
    private void open(int pc, DexCondition test, DexTypedRegisters slots, int depth) {
        require(lines.putIfAbsent(pc, row) == null);
        line(depth, "if (" + DexPureChoice.predicate(slots, test, true) + ") {");
    }

    // 只平移直线片段的相对行号, 调用和结果仍共享同一行.
    private void append(DexFrontend.Preview part, int depth) {
        part.lines().forEach((pc, relative) -> require(lines.putIfAbsent(pc, row + relative - 1) == null));
        structural.addAll(part.structural());
        part.source().lines().forEach(statement -> line(depth, statement));
    }

    // 与类型化方法保持相同的文本长度上限.
    private void line(int depth, String statement) {
        source.append("    ".repeat(depth)).append(statement).append('\n');
        require(source.length() <= 65536);
        row++;
    }
}
