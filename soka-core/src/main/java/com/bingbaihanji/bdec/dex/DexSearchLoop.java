package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.List;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 闭合的查找循环. 多个顺序守卫共享未命中出口, 命中臂直接返回, 其余路径执行步进. */
record DexSearchLoop(List<Integer> guards, int test, int step, int latch, int exit) {
    // 复用外层输出及合流上下文, 不在子区间重编号或复制返回路径.
    static void emit(DexCode code, DexTypedSsa ssa, DexTypedMethod method, DexTypedRegisters slots, String result,
                     int start, int end, DexLoopOutput output) {
        short[] words = code.units();
        var plan = read(ssa.graph(), words, start, end);
        var joins = new DexRegionJoins(code, ssa, method, output, result);
        // 命中臂可以覆盖入口活跃槽, 但这些定义不可能经回边传入下一轮.
        var entry = joins.reaching(start, plan.exit, start, slots);
        entry.transfer(slots);
        var state = entry.state.copy();
        var fallback = joins.reaching(start, plan.exit, plan.exit, state);
        output.open("while (true) {");
        int at = start;
        for (int guard : plan.guards) {
            if (at < guard) {
                output.append(method.segment(at, guard, result, state, false));
            }
            output.mark(guard, false);
            var condition = DexCondition.read(words, guard, code.registers())
                    .orElseThrow(IllegalArgumentException::new);
            output.open("if (" + DexPureChoice.predicate(state, condition, false) + ") {");
            fallback.transfer(state);
            output.line("break;");
            output.close();
            at = guard + 2;
        }
        if (at < plan.test) {
            output.append(method.segment(at, plan.test, result, state, false));
        }
        var match = DexCondition.read(words, plan.test, code.registers()).orElseThrow(IllegalArgumentException::new);
        output.mark(plan.test, false);
        output.open("if (" + DexPureChoice.predicate(state, match, true) + ") {");
        output.append(method.segment(plan.test + 2, plan.step, result, state.copy(), true));
        output.close();
        if (plan.step < plan.latch) {
            output.append(method.segment(plan.step, plan.latch, result, state, false));
        }
        output.mark(plan.latch, true);
        entry.transfer(state);
        output.close();
        output.append(method.segment(plan.exit, end, result, fallback.state, true));
    }

    // 调用方已经核准区间只有一个入口. 此处按指令边界排除跨臂边, 隐藏跳转和多余回边.
    private static DexSearchLoop read(DexExceptionGraph graph, short[] words, int start, int end) {
        var tests = new ArrayList<Integer>();
        int step = -1;
        int latch = -1;
        int exit = -1;
        int next = start;
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if (pc < start || pc >= end) {
                continue;
            }
            require(pc == next);
            next += node.width();
            int op = words[pc] & 255;
            if (DexCondition.supports(op)) {
                require(step < 0 && node.next().size() == 2 && node.next().getFirst() == next);
                tests.add(pc);
            } else if (DexLoopCatch.isReturn(op)) {
                require(node.next().isEmpty());
                if (next < end) {
                    require(step < 0 && tests.size() >= 2);
                    step = next;
                }
            } else if (op >= 0x28 && op <= 0x2a) {
                require(step >= 0 && latch < 0 && node.next().equals(List.of(start)));
                latch = pc;
                exit = next;
            } else {
                require(node.next().equals(List.of(next)) && DexEffects.of(op) != DexEffects.CONTROL);
            }
        }
        require(next == end && exit > start && exit < end && DexLoopCatch.isReturn(words[end - 1] & 255));
        int test = tests.removeLast();
        require(test + words[test + 1] == step);
        for (int guard : tests) {
            require(guard + words[guard + 1] == exit);
        }
        return new DexSearchLoop(List.copyOf(tests), test, step, latch, exit);
    }
}
