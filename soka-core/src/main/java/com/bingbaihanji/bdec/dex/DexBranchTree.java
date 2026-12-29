package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 无异常边的前向判定树. 各路径独立求值, 不把字段读取或调用提升到短路条件之前. */
final class DexBranchTree {
    private final Map<Integer, DexExceptionGraph.Node> nodes = new HashMap<>();
    // 按地址顺序记录最后一个前驱, 包括条件边和顺序落入的边.
    private final Map<Integer, Integer> lastPredecessor = new HashMap<>();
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
            for (int next : node.next()) {
                lastPredecessor.put(next, node.pc());
            }
        }
    }

    // 整张图必须被消费, 不发布包含不可达指令的部分结果.
    DexFrontend.Preview emit(DexTypedRegisters slots) {
        path(0, slots, 1, null);
        require(lines.keySet().equals(nodes.keySet()));
        return new DexFrontend.Preview(text.append("}\n").toString(), lines, structural, List.of());
    }

    /** 未提前返回的路径在此合流, 跳转行号等共享正文开始时再定位. */
    private record Tail(int target, DexTypedRegisters inputs, List<Integer> jumps) {}

    // 条件内的路径只能提前返回或转向同一个共享尾部. 越过合流点的边必须直接返回.
    private void path(int pc, DexTypedRegisters slots, int depth, Tail tail) {
        require(depth <= 16);
        int start = pc;
        while (true) {
            if (tail != null) {
                if (pc == tail.target()) {
                    // 只有所有到达路径都未覆盖的定义才在外层可用, 包括宽值的高半槽.
                    append(method.segment(start, pc, result, slots, false), depth);
                    tail.inputs().retain(slots);
                    return;
                }
                require(pc < tail.target() || DexLoopCatch.isReturn(words[pc] & 255));
            }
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
                int target = test.target();
                int fall = node.next().getFirst();
                if (tail == null && skipsToExit(fall, target)) {
                    line(depth, "if (" + DexPureChoice.predicate(slots, test, false) + ") {");
                    start = guardedBody(target, words.length - 1, slots, depth);
                    locate(fall, row, true);
                    pc = start;
                    continue;
                }
                // 落空臂若仅有一条直达共享尾部的 goto, 反转守卫而不是生成空 if 和 else.
                boolean skip = tail != null && target < tail.target() && fall + nodes.get(fall).width() == target
                        && jumpsTo(fall, tail.target());
                line(depth, "if (" + DexPureChoice.predicate(slots, test, !skip) + ") {");
                if (tail != null && (skip || target == tail.target())) {
                    // 到达尾部的边必须在继续解释另一臂之前保存寄存器状态.
                    tail.inputs().retain(slots);
                    if (skip) {
                        tail.jumps().add(fall);
                    }
                    path(skip ? target : fall, slots, depth + 1, tail);
                    line(depth, "}");
                    return;
                }
                if (DexLoopCatch.isReturn(words[fall] & 255)) {
                    // 单指令提前返回后无需 else, 其余区域继续使用分支入口的定义.
                    path(fall, slots.copy(), depth + 1, tail);
                    line(depth, "}");
                    start = target;
                    pc = target;
                    continue;
                }
                if ((tail == null || target < tail.target()) && guardedTail(pc, target)) {
                    // 外层跳转保留原始输入, 顺序臂内部仍逐层短路求值.
                    start = guardedBody(fall, target, slots, depth);
                    pc = start;
                    continue;
                }
                path(fall, slots.copy(), depth + 1, tail);
                line(depth, "} else {");
                path(target, slots, depth + 1, tail);
                line(depth, "}");
                return;
            }
            require(node.next().size() == 1);
            if (op >= 0x28 && op <= 0x2a) {
                append(method.segment(start, pc, result, slots, false), depth);
                start = node.next().getFirst();
                if (tail != null && start == tail.target()) {
                    tail.jumps().add(pc);
                } else {
                    locate(pc, row, true);
                }
            }
            pc = node.next().getFirst();
        }
    }

    // 顺序臂只有一条跳往末尾的 goto 时, 将跳转臂作为守卫正文, 不复制共享的无值返回.
    private boolean skipsToExit(int fall, int target) {
        int exit = words.length - 1;
        return jumpsTo(fall, exit) && target < exit && words[exit] == 0x0e && lastPredecessor.get(exit) > fall;
    }

    // 只有真实的无条件跳转才能省略为空臂, 不把单后继的调用或写入当作跳板.
    private boolean jumpsTo(int pc, int target) {
        int op = words[pc] & 255;
        return op >= 0x28 && op <= 0x2a && nodes.get(pc).next().getFirst() == target;
    }

    // 从未执行正文的路径保留入口定义, 在公共尾部再合并其他路径的寄存器状态.
    private int guardedBody(int body, int exit, DexTypedRegisters slots, int depth) {
        var shared = new Tail(exit, slots, new ArrayList<>());
        path(body, slots.copy(), depth + 1, shared);
        line(depth, "}");
        for (int jump : shared.jumps()) {
            locate(jump, row, true);
        }
        return exit;
    }

    // 仅有纯指令的返回链仍可按路径独立解释. 不把紧邻条件的空 goto 臂当作守卫.
    private boolean guardedTail(int pc, int target) {
        int last = lastPredecessor.get(target);
        if (last == pc || last == pc + 2 && (words[last] & 255) >= 0x28 && (words[last] & 255) <= 0x2a) {
            return false;
        }
        while (duplicable(words[target] & 255)) {
            var next = nodes.get(target).next();
            if (next.isEmpty()) {
                return false;
            }
            target = next.getFirst();
        }
        return true;
    }

    // 片段的第一层缩进已经由直线发射器生成.
    private void append(DexFrontend.Preview part, int depth) {
        part.lines().forEach((pc, relative) -> locate(pc, row + relative - 1, part.structural().contains(pc)));
        part.source().lines().forEach(source -> line(depth - 1, source));
    }

    // 只允许复制纯尾部. 共享位置不能声称与其中任意一条路径一一对应.
    private void locate(int pc, int line, boolean inferred) {
        if (lines.putIfAbsent(pc, line) != null) {
            require(duplicable(words[pc] & 255));
            inferred = true;
        }
        if (inferred) {
            structural.add(pc);
        }
    }

    // 仅移动, 返回, 数值常量和无条件跳转允许在不同叶子中重复出现.
    private static boolean duplicable(int op) {
        return op >= 1 && op <= 9 || op >= 0xe && op <= 0x19 || op >= 0x28 && op <= 0x2a;
    }

    // 限制菱形图展开后的源码总量.
    private void line(int depth, String source) {
        text.append("    ".repeat(depth)).append(source).append('\n');
        require(text.length() <= 65536);
        row++;
    }
}
