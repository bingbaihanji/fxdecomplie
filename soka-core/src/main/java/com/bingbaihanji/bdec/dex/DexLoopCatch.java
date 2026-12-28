package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 受保护循环的正常图与异常出口. 不将处理器指令计入循环回边或正常路径写集. */
record DexLoopCatch(DexNaturalLoops.Loop loop, DexCode.Handler handler, DexFrontend.Protection protection) {
    // D8 将处理器放在回跳与循环后继之间, 也可直接让异常边和正常边共享返回指令.
    static DexLoopCatch analyze(DexCode code, DexExceptionGraph graph) {
        require(code.handlers().size() == 1);
        var handler = code.handlers().getFirst();
        require(handler.type() != null);
        DexCatchArms.checkTyped(code.handlers());
        var indexes = new HashMap<Integer, Integer>();
        var normal = new ArrayList<DexExceptionGraph.Node>();
        int exit = -1;
        boolean protectedSite = false;
        for (var node : graph.nodes()) {
            int pc = node.pc();
            indexes.put(pc, indexes.size());
            if (pc < handler.target()) {
                for (int target : node.next()) {
                    if (target >= handler.target()) {
                        require(exit < 0 || target == exit);
                        exit = target;
                    }
                }
            }
            if (!node.handlers().isEmpty()) {
                require(node.handlers().equals(code.handlers()));
                protectedSite = true;
            }
        }
        require(protectedSite && exit >= handler.target() && handler.end() <= handler.target());
        for (var node : graph.nodes()) {
            if (node.pc() < handler.target() || node.pc() >= exit) {
                normal.add(new DexExceptionGraph.Node(node.pc(), node.width(), node.next(), List.of()));
            }
        }
        var loops = DexNaturalLoops.analyze(new DexExceptionGraph(normal));
        require(loops.size() == 1);
        var loop = loops.getFirst();
        require(loop.exits().contains(exit) && handler.start() >= loop.header());
        // 只有新增覆盖的指令都不会抛出异常时, 才能把 DEX 的窄区间提升为包住整个循环的 try.
        for (var node : normal) {
            int pc = node.pc();
            if (pc >= loop.header() && pc < handler.target() && DexExceptionGraph.canThrow(code.units()[pc] & 255)) {
                require(pc >= handler.start() && pc < handler.end());
            }
        }
        if (exit == handler.target()) {
            require(isReturn(code.units()[exit] & 255));
        } else {
            require(isReturn(code.units()[exit - 1] & 255) && indexes.containsKey(exit - 1));
        }
        var protection = new DexFrontend.Protection(indexes.get(handler.start()), indexes.get(handler.end()),
                indexes.get(handler.target()), handler.type());
        return new DexLoopCatch(loop, handler, protection);
    }

    // 不允许把 throw 或无条件跳转当作方法返回.
    static boolean isReturn(int op) {
        return op >= 0x0e && op <= 0x11;
    }
}
