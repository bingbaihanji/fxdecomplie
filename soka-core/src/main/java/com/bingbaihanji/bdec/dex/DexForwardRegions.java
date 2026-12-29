package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 交叉前向边的保守结构化. 每个非顺序目标对应一个有名块, 原始指令始终只发射一次. */
final class DexForwardRegions {
    private final DexCode code;
    private final DexTypedMethod method;
    private final String result;
    private final DexLoopOutput output;
    private final DexRegionJoins joins;
    private final Map<Integer, Exit> exits = new HashMap<>();

    /** 同一目标的所有跳转共用出口和合流状态. */
    private record Exit(String label, DexRegionJoins.Join join) {}

    // 每次尝试独占输出与合流变量, 不能沿用上一个发射器留下的寄存器.
    DexForwardRegions(DexCode code, DexTypedSsa ssa, DexTypedMethod method, DexTypedHeader header) {
        this.code = code;
        this.method = method;
        result = header.result();
        output = new DexLoopOutput(header.source(), header.reserved());
        joins = new DexRegionJoins(code, ssa, method, output, result);
    }

    // 从短到长闭合区间. 若新边跨过先前块的结尾, 向前扩展到该块入口, 不复制共享的副作用.
    private Map<Integer, List<Integer>> openings(short[] words) {
        var starts = new TreeMap<Integer, Integer>();
        for (var node : joins.ssa().graph().nodes()) {
            int pc = node.pc();
            int op = words[pc] & 255;
            require(node.handlers().isEmpty());
            if (DexCondition.supports(op) || op >= 0x28 && op <= 0x2a) {
                int target = node.next().getLast();
                require(target > pc);
                starts.merge(target, pc, Math::min);
            } else {
                require(DexLoopCatch.isReturn(op) || node.next().equals(List.of(pc + node.width())));
            }
        }
        var openings = new HashMap<Integer, List<Integer>>();
        for (var edge : starts.entrySet()) {
            int start = edge.getValue();
            for (var earlier : starts.headMap(edge.getKey(), false).descendingMap().entrySet()) {
                if (earlier.getKey() <= start) {
                    break;
                }
                start = Math.min(start, earlier.getValue());
            }
            edge.setValue(start);
            openings.computeIfAbsent(start, ignored -> new ArrayList<>()).addFirst(edge.getKey());
        }
        return openings;
    }

    // 直线区间必须在任意入口之前结束. 只有存在真实落空边时才能向出口补交当前快照.
    DexFrontend.Preview emit(DexTypedRegisters state) {
        var words = code.units();
        var openings = openings(words);
        var instructions = new java.util.HashSet<Integer>();
        int from = 0;
        for (var node : joins.ssa().graph().nodes()) {
            int pc = node.pc();
            instructions.add(pc);
            if (exits.containsKey(pc) || openings.containsKey(pc)) {
                if (from < pc) {
                    output.append(method.segment(from, pc, result, state, false));
                    from = pc;
                }
                state = boundary(pc, state, openings.getOrDefault(pc, List.of()));
            }
            require(state != null);
            int op = words[pc] & 255;
            if (DexLoopCatch.isReturn(op)) {
                output.append(method.segment(from, pc + 1, result, state, true));
                state = null;
            } else if (DexCondition.supports(op) || op >= 0x28 && op <= 0x2a) {
                output.append(method.segment(from, pc, result, state, false));
                state = jump(node, state);
            } else {
                continue;
            }
            from = pc + node.width();
        }
        require(state == null && exits.isEmpty());
        return output.finish(instructions, List.of());
    }

    // 同一指令既可结束前一块也可开启新块, 必须先结束旧作用域再分配新出口.
    private DexTypedRegisters boundary(int pc, DexTypedRegisters state, List<Integer> targets) {
        var exit = exits.remove(pc);
        if (exit != null) {
            if (state != null) {
                exit.join.transfer(state);
            }
            require(exit.join.ready());
            output.close();
            state = exit.join.state;
        }
        require(state != null);
        for (int target : targets) {
            require(output.depth() <= 24);
            var label = output.freshName("exit");
            exits.put(target, new Exit(label, joins.forward(pc, target, state)));
            output.open(label + ": {");
        }
        return state;
    }

    // 仅跳转边执行合流赋值. 无条件跳转切断顺序流, 下一条指令必须由已打开的目标块接管.
    private DexTypedRegisters jump(DexExceptionGraph.Node node, DexTypedRegisters state) {
        int pc = node.pc();
        boolean conditional = node.next().size() == 2;
        output.mark(pc, !conditional);
        if (conditional) {
            var test = DexCondition.read(code.units(), pc, code.registers()).orElseThrow(IllegalArgumentException::new);
            output.open("if (" + DexPureChoice.predicate(state, test, false) + ") {");
        }
        var exit = exits.get(node.next().getLast());
        require(exit != null);
        exit.join.transfer(state);
        output.line("break " + exit.label + ";");
        if (conditional) {
            output.close();
            return state;
        }
        return null;
    }
}
