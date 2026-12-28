package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 先尝试快速路径再进入自然循环. 异常臂只能丢弃异常并进入同一后继. */
record DexTryPrefix(int start, int normalEnd, int fallback, int exit, List<DexNaturalLoops.Loop> loops,
                    List<DexFrontend.Protection> protections) {
    // 忽略处理器前缀建立正常图, 原始 SSA 和行表仍使用完整指令图.
    static DexTryPrefix analyze(DexCode code, DexTypedSsa ssa) {
        var handlers = code.handlers();
        require(handlers.stream().allMatch(h -> h.type() != null));
        DexCatchArms.checkTyped(handlers);
        var first = handlers.getFirst();
        int entry = handlers.stream().mapToInt(DexCode.Handler::target).min().orElseThrow();
        require(first.end() <= entry && handlers.stream().allMatch(h -> h.start() == first.start()
                && h.end() == first.end() && !h.type().contains("$")));
        var words = code.units();
        var nodes = new HashMap<Integer, DexExceptionGraph.Node>();
        var indexes = new HashMap<Integer, Integer>();
        int normalEnd = -1;
        for (var node : ssa.graph().nodes()) {
            int pc = node.pc();
            nodes.put(pc, node);
            indexes.put(pc, indexes.size());
            if (pc + node.width() == entry) {
                normalEnd = pc;
            }
            // 允许 Java try 多包住尾部纯分支, 不能扩大可抛出指令的覆盖范围.
            if (pc >= first.end() && pc < entry) {
                require(!DexExceptionGraph.canThrow(words[pc] & 255));
            }
        }
        require(normalEnd >= first.end() && jump(words, normalEnd));
        int exit = nodes.get(normalEnd).next().getFirst();
        require(exit >= entry);
        var skipped = new HashSet<Integer>();
        var protections = new ArrayList<DexFrontend.Protection>();
        int fallback = -1;
        for (var handler : handlers) {
            int at = handler.target();
            protections.add(new DexFrontend.Protection(indexes.get(first.start()), indexes.get(first.end()),
                    indexes.get(at), handler.type()));
            if ((words[at] & 255) == 0x0d) {
                skipped.add(at++);
            }
            if (at < exit && jump(words, at)) {
                skipped.add(at);
                at = nodes.get(at).next().getFirst();
            }
            require(at <= exit && (fallback < 0 || fallback == at));
            fallback = at;
        }
        var normal = new ArrayList<DexExceptionGraph.Node>();
        for (var node : ssa.graph().nodes()) {
            int pc = node.pc();
            require(skipped.contains(pc) == (pc >= entry && pc < fallback));
            if (!skipped.contains(pc)) {
                normal.add(new DexExceptionGraph.Node(pc, node.width(), node.next(), List.of()));
            }
        }
        var loops = DexNaturalLoops.analyze(new DexExceptionGraph(normal));
        require(!loops.isEmpty() && loops.getFirst().header() >= exit);
        return new DexTryPrefix(first.start(), normalEnd, fallback, exit, loops, List.copyOf(protections));
    }

    // 仅允许无条件跳转, 不把处理器中的其他动作静默删除.
    private static boolean jump(short[] words, int pc) {
        int op = words[pc] & 255;
        return op >= 0x28 && op <= 0x2a;
    }
}
