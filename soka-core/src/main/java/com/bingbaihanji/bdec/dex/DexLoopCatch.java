package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 受保护循环的正常图与异常出口. 不将处理器指令计入循环回边或正常路径写集. */
record DexLoopCatch(DexNaturalLoops.Loop loop, int bodyEnd, int reset, List<Arm> arms,
                    List<DexFrontend.Protection> protections) {
    /** end 不含跳向共享返回的 goto, 但包含独立的 return. */
    record Arm(DexCode.Handler handler, int end, boolean returning, boolean jump) {}

    // D8 将处理器放在回跳与循环后继之间, 也可直接让异常边和正常边共享返回指令.
    static DexLoopCatch analyze(DexCode code, DexExceptionGraph graph) {
        require(!code.handlers().isEmpty() && code.handlers().size() <= 16);
        var handler = code.handlers().getFirst();
        var targets = new TreeSet<Integer>();
        for (var arm : code.handlers()) {
            require(arm.type() != null && arm.start() == handler.start() && arm.end() == handler.end());
            require(targets.add(arm.target()));
        }
        int bodyEnd = targets.first();
        checkTypes(code, graph);
        var indexes = new HashMap<Integer, Integer>();
        var normal = new ArrayList<DexExceptionGraph.Node>();
        int exit = -1;
        boolean protectedSite = false;
        for (var node : graph.nodes()) {
            int pc = node.pc();
            indexes.put(pc, indexes.size());
            if (pc < bodyEnd) {
                for (int target : node.next()) {
                    if (target >= bodyEnd) {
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
        require(protectedSite && exit >= bodyEnd && handler.end() <= bodyEnd);
        for (var node : graph.nodes()) {
            if (node.pc() < bodyEnd || node.pc() >= exit) {
                normal.add(new DexExceptionGraph.Node(node.pc(), node.width(), node.next(), List.of()));
            }
        }
        var loops = DexNaturalLoops.analyze(new DexExceptionGraph(normal));
        require(loops.size() == 1 || loops.size() == 2);
        var loop = loops.getLast();
        int reset = -1;
        if (loops.size() == 2) {
            // 外回边仅重置一个常量, 内回边直接进入同一轮测试. 不能吞掉其他前置动作.
            var outer = loops.getFirst();
            reset = outer.header();
            require((code.units()[reset] & 255) == 0x12 && reset + 1 == loop.header()
                    && outer.latches().size() == 1 && loop.latches().size() == 1
                    && outer.body().containsAll(loop.body()) && outer.exits().contains(exit));
            int back = outer.latches().iterator().next();
            require(back < loop.latches().iterator().next() && graph.nodes().get(indexes.get(back)).next()
                    .equals(List.of(reset)));
            loop = new DexNaturalLoops.Loop(loop.header(), loop.latches(), loop.body(), outer.exits());
        }
        require(loop.exits().contains(exit) && handler.start() >= loop.header());
        // 只有新增覆盖的指令都不会抛出异常时, 才能把 DEX 的窄区间提升为包住整个循环的 try.
        for (var node : normal) {
            int pc = node.pc();
            if (pc >= loop.header() && pc < bodyEnd && DexExceptionGraph.canThrow(code.units()[pc] & 255)) {
                require(pc >= handler.start() && pc < handler.end());
            }
        }
        require(targets.last() <= exit);
        var arms = new ArrayList<Arm>();
        var protections = new ArrayList<DexFrontend.Protection>();
        // 物理边界由下一个入口决定, 发射和保护表仍按原始分派顺序排列.
        for (var arm : code.handlers()) {
            Integer next = targets.higher(arm.target());
            arms.add(readArm(code.units(), graph, indexes, arm, next == null ? exit : next, exit));
            protections.add(new DexFrontend.Protection(indexes.get(arm.start()), indexes.get(arm.end()),
                    indexes.get(arm.target()), arm.type()));
        }
        return new DexLoopCatch(loop, bodyEnd, reset, List.copyOf(arms), List.copyOf(protections));
    }

    // 仅允许独立直线臂. 跳过的共享尾部只能是 nop, 不允许跳过副作用或绕过值合流.
    private static Arm readArm(short[] words, DexExceptionGraph graph, Map<Integer, Integer> indexes,
                               DexCode.Handler handler, int end, int exit) {
        int start = handler.target();
        if (start == exit) {
            require(isReturn(words[exit] & 255));
            return new Arm(handler, exit, false, false);
        }
        for (int i = indexes.get(start); i < indexes.get(end); i++) {
            var node = graph.nodes().get(i);
            int pc = node.pc();
            int op = words[pc] & 255;
            if (pc + node.width() == end) {
                if (isReturn(op)) {
                    return new Arm(handler, end, true, false);
                }
                boolean jump = op >= 0x28 && op <= 0x2a;
                require(node.next().size() == 1 && (jump || end == exit));
                int target = node.next().getFirst();
                require(target >= exit && words[words.length - 1] == 0x0e);
                for (int j = exit; j < words.length - 1; j++) {
                    require(words[j] == 0);
                }
                return new Arm(handler, jump ? pc : end, false, jump);
            }
            require((op < 0x28 || op > 0x2a) && node.next().equals(List.of(pc + node.width())));
        }
        throw new IllegalArgumentException();
    }

    // 受检异常需要受保护的精确静态调用证据, 不能仅凭方法名放行.
    private static void checkTypes(DexCode code, DexExceptionGraph graph) {
        var ordinary = new ArrayList<DexCode.Handler>();
        boolean interrupted = false;
        for (var handler : code.handlers()) {
            if (!"java/lang/InterruptedException".equals(handler.type())) {
                ordinary.add(handler);
                continue;
            }
            require(!interrupted && ordinary.stream().noneMatch(h -> h.type().equals("java/lang/Exception")));
            interrupted = true;
            require(graph.nodes().stream().anyMatch(node -> {
                int pc = node.pc();
                int op = code.units()[pc] & 255;
                if (node.handlers().isEmpty() || op != 0x71 && op != 0x77) {
                    return false;
                }
                var method = code.methods().get(Short.toUnsignedInt(code.units()[pc + 1]));
                return method != null && method.accessFlags() == -1 && method.owner().equals("java/lang/Thread")
                        && method.name().equals("sleep") && method.descriptor().equals("(J)V");
            }));
        }
        DexCatchArms.checkTyped(ordinary);
    }

    // 不允许把 throw 或无条件跳转当作方法返回.
    static boolean isReturn(int op) {
        return op >= 0x0e && op <= 0x11;
    }
}
