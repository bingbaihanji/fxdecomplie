package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.HashMap;
import java.util.Map;

/** 在最后一个正常返回之后按真实 throw 指令划分校验失败出口. */
final class DexGuardExits {
    // 每个出口只能从完整的条件边进入, 不允许跳进另一条消息构造链.
    private final Map<Integer, Integer> ends = new HashMap<>();
    private final Map<Integer, Integer> incoming = new HashMap<>();
    // 共享出口延迟到所有成功路径之后, 只允许同一个目标及相同的抛出表达式.
    private DexFrontend.Preview shared;
    private int depth;

    // 入口必须与前一条 throw 或最后一条正常返回紧邻.
    DexGuardExits(DexExceptionGraph graph, short[] words, int normalEnd) {
        int start = normalEnd;
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if (pc < normalEnd) {
                for (int successor : node.next()) {
                    if (successor >= normalEnd) {
                        require(node.next().size() == 2 && successor == node.next().getLast());
                        incoming.merge(successor, 1, Integer::sum);
                    }
                }
            } else if ((words[pc] & 255) == 0x27) {
                require(ends.size() < 16 && node.next().isEmpty());
                ends.put(start, pc + 1);
                start = pc + 1;
            } else {
                require(node.next().size() == 1 && node.next().getFirst() == pc + node.width());
            }
        }
        require(start == words.length && ends.keySet().equals(incoming.keySet()));
    }

    // 独占出口在本次判断处抛出, 共享出口只有所有检查均通过时才继续正常路径.
    void emit(DexCondition test, DexTypedRegisters state, DexTypedMethod method, String result, DexLoopOutput output) {
        int target = test.target();
        require(ends.containsKey(target));
        var part = method.segment(target, ends.get(target), result, state, true);
        if (incoming.get(target) == 1) {
            output.open("if (" + DexPureChoice.predicate(state, test, false) + ") {");
            output.append(part);
            output.close();
            return;
        }
        require(output.depth() == depth + 1 && depth < 16 && (shared == null || shared.equals(part)));
        shared = part;
        output.open("if (" + DexPureChoice.predicate(state, test, true) + ") {");
        depth++;
    }

    // 正常路径以返回结束, 因此共享抛出语句不能被正常路径贯穿.
    void finish(DexLoopOutput output) {
        require(output.depth() == depth + 1);
        if (shared != null) {
            for (int i = 0; i < depth; i++) {
                output.close();
            }
            output.append(shared);
        }
    }
}
