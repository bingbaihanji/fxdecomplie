package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexExceptionGraph.Node;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

/** 一个正常出口和一个原异常重抛出口共用的清理动作. 所有地址均为代码单元 pc. */
record DexCleanupRegion(int start, int release, int resume, List<Integer> exceptional, String lock) {
    // 同步块从加锁指令开始, 不从首条受保护指令开始.
    private static final int MONITOR_ENTER = 0x1d;
    private static final int MONITOR_EXIT = 0x1e;

    // 保留异常臂中被折叠的全部指令地址.
    DexCleanupRegion {
        exceptional = List.copyOf(exceptional);
    }

    /** 仅完全不存在清理结构时返回空. 发现不平衡的监视器或不等价的清理臂时拒绝整个方法. */
    static Optional<DexCleanupRegion> read(DexCode code, DexExceptionGraph graph, DexProtectedValues values) {
        short[] words = code.units();
        var ranges = code.handlers().stream().filter(h -> h.type() == null).toList();
        int enter = -1;
        int exits = 0;
        for (var node : graph.nodes()) {
            int op = words[node.pc()] & 255;
            if (op == MONITOR_ENTER) {
                require(enter < 0);
                enter = node.pc();
            } else if (op == MONITOR_EXIT) {
                exits++;
            }
        }
        if (ranges.isEmpty()) {
            require(enter < 0 && exits == 0);
            return Optional.empty();
        }
        var first = ranges.getFirst();
        require(ranges.stream().allMatch(h -> h.target() == first.target()));
        require(enter < 0 ? exits == 0 : exits == 2 && enter < first.start());
        int start = enter < 0 ? first.start() : enter;
        String lock = enter < 0 ? null : reference(words, values, enter);
        var normal = findRelease(graph, words, start, first.target(), lock);
        int release = normal.pc();
        require(release > start && normal.next().equals(List.of(release + normal.width())));
        var arm = readExceptional(graph, words, values, first.target(), start, release, lock);
        var region = new DexCleanupRegion(start, release, normal.next().getFirst(), arm, lock);
        region.verifyEdges(code, graph);
        return Optional.of(region);
    }

    // 保护区间可以分段, 末尾还可有条件和复制. 首条不再由该入口清理的可抛指令才是候选调用.
    private static Node findRelease(DexExceptionGraph graph, short[] words, int start, int target, String lock) {
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if (pc < start || pc == start && lock != null) {
                continue;
            }
            int op = words[pc] & 255;
            if (!DexExceptionGraph.canThrow(op)) {
                continue;
            }
            var handlers = node.handlers();
            boolean protectedHere = handlers.size() == 1 && handlers.getFirst().type() == null
                    && handlers.getFirst().target() == target;
            if (op == MONITOR_EXIT) {
                // 图已按推进后的 pc 查表. 正常解锁可以仍指向自身的兜底入口.
                require(lock != null && (handlers.isEmpty() || protectedHere));
                return node;
            }
            if (!protectedHere) {
                require(lock == null && DexInvokeDecoder.width(op) != 0);
                return node;
            }
        }
        throw new IllegalArgumentException();
    }

    // 异常臂必须直线执行一次清理并重抛. 值分析已穿透各种宽度的复制, 无需假设寄存器不变.
    private static List<Integer> readExceptional(DexExceptionGraph graph, short[] words, DexProtectedValues values,
                                                 int target, int start, int release, String lock) {
        var pcs = new ArrayList<Integer>();
        boolean cleaned = false;
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if (pc < target) {
                continue;
            }
            pcs.add(pc);
            int op = words[pc] & 255;
            if (pc == target) {
                require(op == 0x0d);
            } else if (op == 0x27) {
                require(cleaned && reference(words, values, pc).equals("caught" + target));
                return pcs;
            } else if (op >= 1 && op <= 3) {
                // 不能折叠对可变整数槽的读取.
                require(values.readsOnly(pc, new BitSet()));
            } else if (op != 0 && (op < 7 || op > 9)) {
                require(!cleaned);
                if (lock == null) {
                    verifyCall(graph, words, values, start, release, pc);
                } else {
                    // 异常解锁不能再次进入清理臂.
                    require(op == MONITOR_EXIT && node.handlers().isEmpty());
                    require(lock.equals(reference(words, values, release)) && lock.equals(reference(words, values, pc)));
                }
                cleaned = true;
            }
        }
        throw new IllegalArgumentException();
    }

    // 35c 和 3rc 可互换, 但分派种类, 目标, 接收者及有序实参必须相同.
    private static void verifyCall(DexExceptionGraph graph, short[] words, DexProtectedValues values,
                                   int start, int release, int cleanup) {
        var call = values.call(release);
        require(call != null && !call.constructor() && call.method().descriptor().endsWith(")V"));
        require(call.equals(values.call(cleanup)) && dispatch(words, release) == dispatch(words, cleanup));

        // 仅允许原始输入和进入 try 前已完成构造的引用. 同名 v 槽在两条路径上可有不同定义.
        var stable = new HashSet<String>();
        stable.add("this");
        for (var node : graph.nodes()) {
            if (node.pc() >= start) {
                break;
            }
            if (values.pair(node.pc()) != null) {
                stable.add("object" + node.pc());
            }
        }
        require(dispatch(words, release) == 0x71 || stable.contains(call.receiver()));
        for (String argument : call.arguments()) {
            require(argument.startsWith("p") || stable.contains(argument));
        }
    }

    // 将 range 调用归一为对应的非 range 操作码.
    private static int dispatch(short[] words, int pc) {
        int op = words[pc] & 255;
        return op >= 0x74 ? op - 6 : op;
    }

    // monitor 和 throw 均以高字节指定引用槽.
    private static String reference(short[] words, DexProtectedValues values, int pc) {
        return values.reference(pc, Short.toUnsignedInt(words[pc]) >>> 8);
    }

    // 普通边严格前向. 从 start 推进时禁止提前终止和越界, 即可证明所有路径都汇合到 release.
    private void verifyEdges(DexCode code, DexExceptionGraph graph) {
        int target = exceptional.getFirst();
        int end = exceptional.getLast();
        require(end < start || target > release);
        var reached = new BitSet();
        reached.set(start);
        for (var node : graph.nodes()) {
            int pc = node.pc();
            boolean inside = pc >= start && pc < release;
            if (inside) {
                require(reached.get(pc) && !node.next().isEmpty());
            }
            for (int next : node.next()) {
                if (inside) {
                    require(next > pc && next <= release);
                    reached.set(next);
                } else {
                    require(next <= start || next > release);
                }
                if (next >= target && next <= end) {
                    require(pc >= target && next == pc + node.width());
                }
            }
            // 其他可抛位置不得复用清理入口, 包括重抛和清理调用自身.
            if (!inside || pc == start && lock != null) {
                if (pc != release || lock == null) {
                    require(node.handlers().stream().noneMatch(h -> h.type() == null));
                }
            }
        }
        require(reached.get(release));
        for (var handler : code.handlers()) {
            int entry = handler.target();
            require(entry < start || entry > release);
            require(handler.type() == null || entry < target || entry > end);
        }
    }

    // 不发布仅部分匹配的清理区.
    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException();
        }
    }
}
