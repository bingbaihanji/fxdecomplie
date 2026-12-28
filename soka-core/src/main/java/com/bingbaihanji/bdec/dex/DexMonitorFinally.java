package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 锁内提前返回, 锁外自然循环, 三条路径共享同一清理调用. 所有地址均沿用原始指令边界. */
record DexMonitorFinally(int start, int enter, int test, int exit, int cleanup, int inner,
                         List<DexNaturalLoops.Loop> loops, List<DexFrontend.Protection> protections) {
    // 从保护区间反推两层清理的边界. 不依据方法名或寄存器编号猜测资源协议.
    static DexMonitorFinally analyze(DexCode code, DexTypedSsa ssa) {
        var table = code.handlers();
        require(table.size() == 6 && table.stream().allMatch(h -> h.type() == null));
        var first = table.getFirst();
        var early = table.get(1);
        var locked = table.get(2);
        var rest = table.get(3);
        int enter = first.end() - 1;
        int test = early.end() - 3;
        int exit = locked.end() - 1;
        int inner = early.target();
        int outer = first.target();
        var w = code.units();
        require(first.end() == early.start() && early.start() <= test && early.end() + 4 == locked.start());
        require(locked.target() == inner && rest.target() == outer && outer == inner + 3 && outer + 5 == w.length);
        require(table.get(4).equals(new DexCode.Handler(inner + 1, inner + 2, inner, null))
                && table.get(5).equals(new DexCode.Handler(inner + 2, outer, outer, null)));
        boolean padding = ssa.graph().nodes().stream().anyMatch(n -> n.pc() == inner - 2 && w[n.pc()] == 0);
        int cleanup = inner - (padding ? 5 : 4);
        require(w[inner - 1] == 0x0e);
        require(rest.end() <= cleanup && w[early.end() + 3] == 0x0e);
        var indexes = new HashMap<Integer, Integer>();
        var normal = new ArrayList<DexExceptionGraph.Node>();
        for (var node : ssa.graph().nodes()) {
            int pc = node.pc();
            indexes.put(pc, indexes.size());
            if (pc >= inner) {
                continue;
            }
            int op = w[pc] & 255;
            if (op == 0x1d || op == 0x1e) {
                require(pc == enter || pc == test + 2 || pc == exit);
            }
            if (pc == test) {
                require(node.next().equals(List.of(test + 2, locked.start())));
            } else if (pc < exit && pc != early.end() + 3) {
                require(node.next().equals(List.of(pc + node.width())));
            } else if (pc > exit && pc < cleanup) {
                // 扩大外层 try 只可跨越不会抛错的指令. 不允许跨越锁边界或绕开清理.
                require(!node.next().isEmpty());
                for (int next : node.next()) {
                    require(next > exit && next <= cleanup);
                }
                require(!DexExceptionGraph.canThrow(op) || node.handlers().equals(List.of(rest)));
            }
            normal.add(new DexExceptionGraph.Node(pc, node.width(), node.next(), List.of()));
        }
        require(indexes.keySet().containsAll(List.of(enter, test, test + 2, exit, cleanup, inner - 1, outer + 4)));
        int lock = register(w, enter, 0x1d);
        require(register(w, test + 2, 0x1e) == lock && register(w, exit, 0x1e) == lock
                && register(w, inner + 1, 0x1e) == lock && !ssa.overwritten(enter + 1, exit).get(lock));
        int saved = register(w, inner, 0x0d);
        require(saved != lock && register(w, inner + 2, 0x27) == saved);
        require(register(w, outer, 0x0d) == register(w, outer + 4, 0x27));
        var call = ssa.call(cleanup);
        require(call.method().descriptor().equals("()V"));
        for (int pc : List.of(early.end(), cleanup, outer + 1)) {
            require((w[pc] & 255) == 0x6e && call.equals(ssa.call(pc)));
        }
        require(saved != call.receiver() && register(w, outer, 0x0d) != call.receiver()
                && !ssa.overwritten(first.start(), inner).get(call.receiver()));
        var loops = DexNaturalLoops.analyze(new DexExceptionGraph(normal));
        require(!loops.isEmpty() && loops.getFirst().header() > exit);
        var protections = table.stream().map(h -> new DexFrontend.Protection(indexes.get(h.start()),
                indexes.get(h.end()), indexes.get(h.target()), null)).toList();
        return new DexMonitorFinally(first.start(), enter, test, exit, cleanup, inner, loops, protections);
    }

    // 11x 指令必须同时匹配操作码和完整的八位槽号.
    private static int register(short[] words, int pc, int op) {
        require((words[pc] & 255) == op);
        return Short.toUnsignedInt(words[pc]) >>> 8;
    }
}
