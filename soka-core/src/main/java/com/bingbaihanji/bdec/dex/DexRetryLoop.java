package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexRegionJoins.Join;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.TreeSet;
import java.util.function.BiFunction;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 单入口循环内的独立保护区. 条件和前置计算在 try 外, 处理器可重试, 退出循环或直接返回. */
record DexRetryLoop(int header, DexCondition condition, int test, int back, DexCode.Handler region,
                    List<Arm> arms, List<DexFrontend.Protection> protections) {
    /** 处理器物理末尾的指令, 返回时由直线发射器消费, 否则为结构跳转. */
    record Arm(DexCode.Handler handler, int last, int target) {}

    // 只选取处理器自身带回边的布局, 不截获 try 包围整个循环的原路径.
    static boolean matches(DexCode code, DexExceptionGraph graph, int header) {
        int first = code.handlers().stream().mapToInt(DexCode.Handler::target).min().orElseThrow();
        return header < code.handlers().getFirst().start() && graph.nodes().stream()
                .anyMatch(node -> node.pc() >= first && node.next().contains(header));
    }

    // 正常边只能通过无副作用的回跳指令与处理器共享尾部. 不接受不连续区间或交叉进入另一臂.
    static DexRetryLoop analyze(DexCode code, DexExceptionGraph graph, int header) {
        var words = code.units();
        var region = code.handlers().getFirst();
        var targets = new TreeSet<Integer>();
        require(code.handlers().size() <= 16);
        for (var h : code.handlers()) {
            require(h.start() == region.start() && h.end() == region.end() && h.type() != null
                    && targets.add(h.target()) && h.target() > region.end());
        }
        DexLoopCatch.checkTypes(code, graph);
        var nodes = graph.nodes();
        var indexes = new HashMap<Integer, Integer>();
        int test = -1;
        boolean throwing = false;
        for (var node : nodes) {
            int pc = node.pc();
            indexes.put(pc, indexes.size());
            if (!node.handlers().isEmpty()) {
                require(node.handlers().equals(code.handlers()));
                throwing = true;
            }
            if (pc < region.start()) {
                if (node.next().size() == 2) {
                    require(test < 0 && pc >= header);
                    test = pc;
                } else {
                    require(node.next().equals(List.of(pc + node.width())));
                }
            } else if (pc < region.end()) {
                // 正文只有前向分支, 不能绕开正常回边的 PHI 转存.
                require(!node.next().isEmpty());
                for (int next : node.next()) {
                    require(next > pc && next <= region.end());
                }
            }
        }
        require(throwing && test >= 0 && indexes.containsKey(header));
        var condition = DexCondition.readSigned(words, test, code.registers()).orElseThrow(IllegalArgumentException::new);
        int exit = condition.target();
        require(exit > targets.last() && exit == words.length - 1 && DexLoopCatch.isReturn(words[exit] & 255));
        var back = nodes.get(indexes.get(targets.first()) - 1);
        int normal = jump(words, back);
        if (normal != header) {
            // 正常路径可以直接落到末臂的 goto, 但绝不能执行该臂的其他指令.
            require(normal >= targets.first() && normal < exit && jump(words, nodes.get(indexes.get(normal))) == header);
        }
        // 正常回边前只允许不会抛出的直线后缀, 不扩大 Java try 的异常覆盖范围.
        verifyStraight(words, nodes, indexes.get(region.end()), indexes.get(back.pc()), true);
        var arms = new ArrayList<Arm>();
        var protections = new ArrayList<DexFrontend.Protection>();
        for (var h : code.handlers()) {
            Integer next = targets.higher(h.target());
            var last = nodes.get(indexes.get(next == null ? exit : next) - 1);
            verifyStraight(words, nodes, indexes.get(h.target()), indexes.get(last.pc()), false);
            int dest = DexLoopCatch.isReturn(words[last.pc()] & 255) ? -1 : jump(words, last);
            require(dest == -1 || dest == header || dest == exit);
            arms.add(new Arm(h, last.pc(), dest));
            protections.add(new DexFrontend.Protection(indexes.get(h.start()), indexes.get(h.end()),
                    indexes.get(h.target()), h.type()));
        }
        return new DexRetryLoop(header, condition, test, back.pc(), region, List.copyOf(arms), List.copyOf(protections));
    }

    // 单独核准处理器和尾部的每条内部边, 不依赖直线发射器恰好不支持某条跳转.
    private static void verifyStraight(short[] words, List<DexExceptionGraph.Node> nodes, int from, int limit,
                                       boolean outside) {
        for (int i = from; i < limit; i++) {
            var node = nodes.get(i);
            int op = words[node.pc()] & 255;
            require((op < 0x28 || op > 0x2a) && node.next().equals(List.of(node.pc() + node.width())));
            require(!outside || !DexExceptionGraph.canThrow(op));
        }
    }

    // 顺序落空不是无条件跳转, 即使后继地址恰好相同也不合并.
    private static int jump(short[] words, DexExceptionGraph.Node node) {
        int op = words[node.pc()] & 255;
        require(op >= 0x28 && op <= 0x2a && node.next().size() == 1);
        return node.next().getFirst();
    }

    // 异常路径直接转移到入口或出口, 不穿过正常路径在保护区以后的赋值.
    void emit(DexCode code, DexTypedMethod method, String result, DexTypedRegisters slots, DexLoopOutput out,
              DexRegionJoins joins, BiFunction<DexTypedRegisters, List<Join>, DexTypedRegisters> body) {
        int exit = condition.target();
        out.append(method.segment(0, header, result, slots, false));
        var entry = joins.reaching(header, exit, header, slots);
        var leave = joins.forward(header, exit, slots);
        entry.transfer(slots);
        var state = entry.state.copy();
        out.open("while (true) {");
        out.append(method.segment(header, test, result, state, false));
        out.mark(test, false);
        out.open("if (" + DexPureChoice.predicate(state, condition, false) + ") {");
        leave.transfer(state);
        out.line("break;");
        out.close();
        out.append(method.segment(test + 2, region.start(), result, state, false));
        var snapshots = new ArrayList<Join>();
        for (var arm : arms) {
            var saved = joins.at(region.start(), region.end(), arm.handler().target(), state);
            saved.transfer(state);
            snapshots.add(saved);
        }
        out.open("try {");
        var normal = body.apply(state, snapshots);
        out.append(method.segment(region.end(), back, result, normal, false));
        out.mark(back, true);
        entry.transfer(normal);
        for (int i = 0; i < arms.size(); i++) {
            var arm = arms.get(i);
            var saved = snapshots.get(i).state;
            var handler = arm.handler();
            int pc = handler.target();
            out.nextArm("catch (" + DexTypes.sourceName(handler.type()) + " caught)");
            if ((code.units()[pc] & 255) == 0x0d) {
                saved.put(Short.toUnsignedInt(code.units()[pc]) >>> 8, "L" + handler.type() + ";", "caught");
                out.mark(pc++, true);
            }
            if (arm.target() < 0) {
                out.append(method.segment(pc, arm.last() + 1, result, saved, true));
            } else {
                out.append(method.segment(pc, arm.last(), result, saved, false));
                out.mark(arm.last(), true);
                boolean repeat = arm.target() == header;
                (repeat ? entry : leave).transfer(saved);
                out.line(repeat ? "continue;" : "break;");
            }
        }
        out.close();
        out.close();
        out.append(method.segment(exit, exit + 1, result, leave.state, true));
    }
}
