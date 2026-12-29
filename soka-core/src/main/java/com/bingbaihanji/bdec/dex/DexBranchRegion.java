package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 只分析无异常边的分支边界和活跃输入. 不发射源码, 不改变寄存器快照. */
final class DexBranchRegion {
    private final Map<Integer, DexExceptionGraph.Node> nodes;
    private final Map<Integer, DexExceptionGraph.Node> previous;
    private final DexTypedSsa ssa;
    private final Map<Integer, BitSet> live;
    private final short[] words;
    private DexRegionGraph graph;

    // 复用方法级索引. 仅在需要跨基本块证明时计算支配关系.
    DexBranchRegion(Map<Integer, DexExceptionGraph.Node> nodes, Map<Integer, DexExceptionGraph.Node> previous,
                    DexTypedSsa ssa, short[] words) {
        this.nodes = nodes;
        this.previous = previous;
        this.ssa = ssa;
        live = ssa.loopInputs();
        this.words = words;
    }

    // 只对可达的正常控制流查询支配证据.
    private DexRegionGraph graph() {
        if (graph == null) {
            graph = new DexRegionGraph(ssa.graph());
        }
        return graph;
    }

    // 跳板之前只能是由该条件独占的直线臂, 跳板之后必须直接回到循环头或执行返回.
    int transfer(int pc, int target, int end, int header) {
        if (target <= pc + 2 || target > end) {
            return -1;
        }
        var tail = previous.get(target);
        if (!isGoto(tail.pc()) || tail.pc() == pc + 2) {
            return -1;
        }
        int dest = tail.next().getFirst();
        if (header >= 0 ? dest != header : dest <= end || !DexLoopCatch.isReturn(words[dest] & 255)) {
            return -1;
        }
        for (int at = pc + 2; at < tail.pc();) {
            var node = nodes.get(at);
            at += node.width();
            if (!node.next().equals(List.of(at))) {
                return -1;
            }
        }
        return graph().dominates(pc, tail.pc()) && graph().postDominates(tail.pc(), pc + 2) ? tail.pc() : -1;
    }

    // 不能因为分支前有调用或字段读取就把整个返回臂交给直线发射器.
    boolean hasBranch(int start, int end) {
        for (int at = start; at < end;) {
            var node = nodes.get(at);
            if (node.next().size() == 2) {
                return true;
            }
            at += node.width();
        }
        return false;
    }

    // 连续落空才执行提前返回. 任一跳出路径都必须能沿用首次判断前的活跃槽.
    List<Integer> returnGuards(int pc, int target) {
        var tests = new ArrayList<Integer>();
        for (int at = pc + 2; at < target - 1;) {
            var node = nodes.get(at);
            if (isGoto(at) || node.next().isEmpty() || node.next().getFirst() != at + node.width()) {
                return List.of();
            }
            if (node.next().size() == 2) {
                if (node.next().getLast() != target || tests.size() >= 12) {
                    return List.of();
                }
                tests.add(at);
            }
            at += node.width();
        }
        if (tests.isEmpty() || ssa.overwritten(pc + 2, tests.getLast()).intersects(live.get(target))) {
            return List.of();
        }
        return List.copyOf(tests);
    }

    // 将 A || B || C 的各个求值区间分开. 最后一个条件的跳转方向与前面的条件相反.
    List<Integer> alternatives(int pc, int body, int last, int merge) {
        var tests = new ArrayList<Integer>();
        for (int at = pc + 2; at < last;) {
            var node = nodes.get(at);
            if (node.next().isEmpty() || node.next().getFirst() != at + node.width() || isGoto(at)) {
                return List.of();
            }
            if (node.next().size() == 2) {
                if (node.next().getLast() != body || tests.size() >= 12) {
                    return List.of();
                }
                tests.add(at);
            }
            at += node.width();
        }
        if (tests.isEmpty() || !graph().dominates(pc, body) || graph().join(pc) != merge) {
            return List.of();
        }
        tests.add(last);
        return List.copyOf(tests);
    }

    // 只在指令边界检查三种 goto 编码.
    private boolean isGoto(int pc) {
        int op = words[pc] & 255;
        return op >= 0x28 && op <= 0x2a;
    }

    // 第二个判断可经跳板进入同一 else. 正文和 else 都不能读取短路路径中才定义的值.
    int guardedBranch(int pc, int tail, int target) {
        int check = pc + 2;
        while (check < tail && nodes.get(check).next().size() == 1 && !isGoto(check)) {
            check += nodes.get(check).width();
        }
        if (check >= tail || nodes.get(check).next().size() != 2 || !isGoto(check + 2)
                || !nodes.get(check + 2).next().equals(List.of(target))) {
            return -1;
        }
        int bodyStart = nodes.get(check).next().getLast();
        if (bodyStart != check + 2 + nodes.get(check + 2).width() || bodyStart >= tail) {
            return -1;
        }
        var written = ssa.overwritten(pc + 2, check);
        require(!written.intersects(live.get(bodyStart)) && !written.intersects(live.get(target)));
        return check;
    }
}
