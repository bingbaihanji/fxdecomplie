package com.bingbaihanji.bdec.dex;

import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 末尾回跳之前的单一返回区间. 循环内只发射退出边, 带副作用的返回前缀在循环后只执行一次. */
record DexLoopTail(int condition, int exit, int after, int skipped) {
    // 所有非循环指令都必须位于共享尾部或是指向该尾部的单条跳板.
    static DexLoopTail analyze(DexNaturalLoops.Loop loop, Map<Integer, DexExceptionGraph.Node> nodes,
                               Map<Integer, DexExceptionGraph.Node> previous, short[] words) {
        int exit = loop.exits().stream().mapToInt(Integer::intValue).max().orElseThrow();
        // 对齐 nop 也可能只有落空边经过, 跳板直接指向第一条有效指令.
        int skipped = -1;
        if (previous.get(exit) != null && words[previous.get(exit).pc()] == 0
                && loop.exits().contains(previous.get(exit).pc())) {
            skipped = exit;
            exit = previous.get(exit).pc();
        } else if (words[exit] == 0) {
            skipped = exit + 1;
        }
        var branch = previous.get(exit);
        require(branch != null && loop.body().contains(branch.pc()) && branch.next().size() == 2);
        int after = branch.next().getLast();
        require(after > exit && loop.body().contains(after) && nodes.containsKey(after - 1)
                && DexLoopCatch.isReturn(words[after - 1] & 255));
        for (var node : nodes.values()) {
            int pc = node.pc();
            if (pc < loop.header()) {
                continue;
            }
            if (pc >= exit && pc < after) {
                // 尾部可以包含多个前向分支, 但不能回跳或重新进入循环.
                require(!loop.body().contains(pc));
                require(!node.next().isEmpty() || DexLoopCatch.isReturn(words[pc] & 255));
                for (int target : node.next()) {
                    require(target > pc && target < after);
                }
            } else if (!loop.body().contains(pc)) {
                int op = words[pc] & 255;
                require(loop.exits().contains(pc) && op >= 0x28 && op <= 0x2a
                        && (node.next().getFirst() == exit || node.next().getFirst() == skipped));
            }
        }
        return new DexLoopTail(branch.pc(), exit, after, skipped);
    }
}
