package com.bingbaihanji.bdec.dex;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 在生成循环前验证回跳, 退出区间和嵌套层次. 不依赖源码发射状态. */
record DexLoopLayout(Map<Integer, Range> ranges, Set<Integer> labeled, Set<Integer> alternatives,
                     DexLoopTail embedded) {
    /** 主出口可能在循环体以外, 不可用它替代实际回边的末端. */
    record Range(int exit, int end) {}

    // 只对有严格包含关系的自然循环允许跨层退出, 记录目标而不是猜测标签层数.
    static DexLoopLayout analyze(List<DexNaturalLoops.Loop> loops, DexCode code, short[] words,
                                 Map<Integer, DexExceptionGraph.Node> nodes,
                                 Map<Integer, DexExceptionGraph.Node> previous, DexLoopCatch guard, DexTryPrefix prefix) {
        var ranges = new HashMap<Integer, Range>();
        var alternatives = new HashSet<Integer>();
        var labeled = new HashSet<Integer>();
        DexLoopTail embedded = null;
        for (var loop : loops) {
            if (loops.size() == 1 && code.handlers().isEmpty() && loop.latches().size() == 1
                    && bodyEnd(loop, nodes) == words.length && !loop.exits().isEmpty()) {
                embedded = DexLoopTail.analyze(loop, nodes, previous, words);
                ranges.put(loop.header(), new Range(embedded.exit(), words.length));
                continue;
            }
            int exit = normalExit(loop, prefix, nodes, words);
            if (code.handlers().isEmpty() && loop.latches().size() == 1) {
                int after = bodyEnd(loop, nodes);
                for (var outer : loops) {
                    if (outer.header() >= loop.header() || !outer.body().contains(loop.header())) {
                        continue;
                    }
                    var parent = ranges.get(outer.header());
                    if (loop.exits().contains(outer.header())) {
                        labeled.add(outer.header());
                    }
                    if (exit == parent.exit && after < parent.end && loop.exits().contains(after)) {
                        labeled.add(outer.header());
                        exit = after;
                    }
                }
            }
            int end = extent(loop, exit, code, words, nodes, guard);
            // 条件的落空边进入循环, 跳转边恰好绕过整个循环. 唯一出口跳过替代臂.
            var branch = previous.get(loop.header());
            if (guard == null && prefix == null && branch != null && branch.next().size() == 2
                    && loop.latches().size() == 1 && loop.exits().equals(Set.of(exit))
                    && branch.next().getLast() == bodyEnd(loop, nodes) && branch.next().getLast() < exit
                    && !DexLoopCatch.isReturn(words[exit] & 255)) {
                alternatives.add(loop.header());
                end = branch.next().getLast();
            }
            require(end > loop.header());
            for (int pc : nodes.keySet()) {
                if (loop.body().contains(pc) != (pc >= loop.header() && pc < end)) {
                    require(pc < end && pc > loop.header());
                    if (prefix == null && (guard == null || guard.arms().size() == 1)
                            && !linearBreak(loop, pc, exit, code, words, nodes, previous)) {
                        require(loop.exits().contains(pc) && (DexLoopCatch.isReturn(words[pc] & 255)
                                || isGoto(words, pc) && nodes.get(pc).next().getFirst() == exit));
                    }
                }
            }
            ranges.put(loop.header(), new Range(exit, prefix == null ? end : bodyEnd(loop, nodes)));
        }
        return new DexLoopLayout(Map.copyOf(ranges), Set.copyOf(labeled), Set.copyOf(alternatives), embedded);
    }

    // 只有已验证的无条件分支可充当出口跳板.
    private static boolean isGoto(short[] words, int pc) {
        int op = words[pc] & 255;
        return op >= 0x28 && op <= 0x2a;
    }

    // 逐节点验证空洞: 入口必须来自实际出口边, 中间只能顺序执行, 末尾必须跳往共享出口.
    private static boolean linearBreak(DexNaturalLoops.Loop loop, int pc, int exit, DexCode code, short[] words,
                                       Map<Integer, DexExceptionGraph.Node> nodes,
                                       Map<Integer, DexExceptionGraph.Node> previous) {
        if (!code.handlers().isEmpty()) {
            return false;
        }
        var prior = previous.get(pc);
        if (!loop.exits().contains(pc) && (prior == null || loop.body().contains(prior.pc())
                || isGoto(words, prior.pc()) || !prior.next().equals(List.of(pc)))) {
            return false;
        }
        var node = nodes.get(pc);
        int next = pc + node.width();
        return isGoto(words, pc) ? node.next().equals(List.of(exit))
                : next < exit && !loop.body().contains(next) && node.next().equals(List.of(next));
    }

    // 两个互斥循环可共享同一个返回, 前一循环的词法区间仅到自身回跳为止.
    private static int extent(DexNaturalLoops.Loop loop, int exit, DexCode code, short[] words,
                              Map<Integer, DexExceptionGraph.Node> nodes, DexLoopCatch guard) {
        if (guard != null) {
            return guard.bodyEnd();
        }
        if (code.handlers().isEmpty() && loop.latches().size() == 1 && exit == words.length - 1
                && DexLoopCatch.isReturn(words[exit] & 255) && bodyEnd(loop, nodes) < exit) {
            return bodyEnd(loop, nodes);
        }
        return exit;
    }

    // 主出口位于回跳指令之后, 其余内联返回必须在循环体内完整消费.
    private static int normalExit(DexNaturalLoops.Loop loop, DexTryPrefix prefix,
                                  Map<Integer, DexExceptionGraph.Node> nodes, short[] words) {
        if (prefix != null) {
            int end = bodyEnd(loop, nodes);
            int exit = end;
            for (int pc : loop.exits()) {
                require(pc <= end);
                if (pc < end) {
                    while (pc < end && !isGoto(words, pc)) {
                        require(nodes.get(pc).next().size() == 1);
                        pc += nodes.get(pc).width();
                    }
                    require(pc < end);
                    int target = nodes.get(pc).next().getFirst();
                    require(target >= end && (exit == end || exit == target));
                    exit = target;
                }
            }
            return exit;
        }
        return loop.exits().stream().mapToInt(Integer::intValue).max().orElseThrow(IllegalArgumentException::new);
    }

    // 回跳之后可能有只在遍历耗尽时执行的默认值定义.
    static int bodyEnd(DexNaturalLoops.Loop loop, Map<Integer, DexExceptionGraph.Node> nodes) {
        require(loop.latches().size() == 1);
        var latch = nodes.get(loop.latches().iterator().next());
        return latch.pc() + latch.width();
    }
}
