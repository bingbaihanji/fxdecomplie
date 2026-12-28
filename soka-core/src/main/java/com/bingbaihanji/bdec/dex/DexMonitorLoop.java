package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static com.bingbaihanji.bdec.dex.DexMonitorFinally.register;
import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 单个同步块的正常出口和异常解锁. 只对去掉清理臂后的正常图分析循环. */
record DexMonitorLoop(int enter, int exit, int handler, int lock, List<DexNaturalLoops.Loop> loops,
                      List<DexFrontend.Protection> protections) {
    // D8 可合并正文与清理区, 但不能让原异常的重抛再次进入清理区.
    static DexMonitorLoop analyze(DexCode code, DexTypedSsa ssa) {
        var table = code.handlers();
        require(table.size() == 1);
        var first = table.getFirst();
        int enter = first.start() - 1;
        int handler = first.target();
        short[] words = code.units();
        require(first.type() == null && enter >= 0);
        require(first.end() == handler + 2 && handler + 3 == words.length);
        int exit = handler - 2;
        require(enter + 1 < exit && words[handler - 1] == 0x0e);
        var indexes = new HashMap<Integer, Integer>();
        var normal = new ArrayList<DexExceptionGraph.Node>();
        for (var node : ssa.graph().nodes()) {
            int pc = node.pc();
            indexes.put(pc, indexes.size());
            int op = words[pc] & 255;
            if (op == 0x1d || op == 0x1e) {
                require(pc == enter || pc == exit || pc == handler + 1);
            }
            if (pc >= handler) {
                continue;
            }
            // 只有进入指令可落入锁内, 正文不得早退或跳过解锁.
            if (pc > enter && pc < exit) {
                require(!node.next().isEmpty());
                for (int next : node.next()) {
                    require(next > enter && next <= exit);
                }
                require(!DexExceptionGraph.canThrow(op) || node.handlers().equals(List.of(first)));
            } else if (pc <= enter || pc == exit) {
                require(node.next().equals(List.of(pc + node.width())));
            }
            normal.add(new DexExceptionGraph.Node(pc, node.width(), node.next(), List.of()));
        }
        require(indexes.keySet().containsAll(List.of(enter, exit, handler - 1, handler + 1, handler + 2)));
        int lock = register(words, enter, 0x1d);
        int saved = register(words, handler, 0x0d);
        require(lock != saved && register(words, handler + 2, 0x27) == saved);
        require(register(words, exit, 0x1e) == lock && register(words, handler + 1, 0x1e) == lock);
        require(!ssa.overwritten(enter + 1, exit).get(lock));
        var loops = DexNaturalLoops.analyze(new DexExceptionGraph(normal));
        require(!loops.isEmpty());
        var protection = new DexFrontend.Protection(indexes.get(first.start()), indexes.get(first.end()),
                indexes.get(handler), null);
        return new DexMonitorLoop(enter, exit, handler, lock, loops, List.of(protection));
    }
}
