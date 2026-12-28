package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexExceptionGraph.Node;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 按正常控制流识别单入口自然循环, 所有地址均为代码单元 PC. */
final class DexNaturalLoops {
    // 嵌套循环会反复包含同一指令, 按所有循环体的实际展开量计费.
    private static final int MAX_BODY_ENTRIES = 65_536;

    // 禁止实例化.
    private DexNaturalLoops() {
        throw new AssertionError();
    }

    /** 同头回边共用一个循环体, exits 只包含跳出循环的目标地址. */
    record Loop(int header, Set<Integer> latches, Set<Integer> body, Set<Integer> exits) {
        // 固定分析结果, 不保留调用方的可变集合.
        Loop {
            latches = Set.copyOf(latches);
            body = Set.copyOf(body);
            exits = Set.copyOf(exits);
        }
    }

    /** 按循环头地址升序返回结果. 图不完整, 不可约, 存在异常分派或超限时拒绝整张图. */
    static List<Loop> analyze(DexExceptionGraph graph) {
        require(graph != null && !graph.nodes().isEmpty() && graph.nodes().size() <= DexIntGraph.MAX_INSTRUCTIONS);
        require(graph.nodes().getFirst().pc() == 0);
        var nodes = new HashMap<Integer, Node>();
        var predecessors = new HashMap<Integer, List<Integer>>();
        long end = 0;
        for (var node : graph.nodes()) {
            // 地址可能稀疏, 不按最大 PC 分配数组. 当前指令图最多有两个正常后继.
            require(node.pc() >= end && node.width() > 0 && node.next().size() <= 2 && node.handlers().isEmpty());
            end = (long) node.pc() + node.width();
            nodes.put(node.pc(), node);
            predecessors.put(node.pc(), new ArrayList<>());
        }

        var candidates = findCandidates(nodes, predecessors);
        var loops = new ArrayList<Loop>(candidates.size());
        int remaining = MAX_BODY_ENTRIES;
        for (var entry : candidates.entrySet()) {
            int header = entry.getKey();
            var latches = entry.getValue();
            var body = collectBody(header, latches, predecessors, remaining);
            remaining -= body.size();
            // 合并完成后再判断出口, 避免把通往另一条回边的路径当成跳出.
            var exits = new HashSet<Integer>();
            for (int pc : body) {
                for (int target : nodes.get(pc).next()) {
                    if (!body.contains(target)) {
                        exits.add(target);
                    }
                }
            }
            loops.add(new Loop(header, latches, body, exits));
        }
        return List.copyOf(loops);
    }

    // 深度优先遍历时同步建立前驱表, 只有指向当前路径祖先的边才可能是支配回边.
    private static Map<Integer, Set<Integer>> findCandidates(Map<Integer, Node> nodes,
                                                             Map<Integer, List<Integer>> predecessors) {
        var candidates = new TreeMap<Integer, Set<Integer>>();
        // 插入顺序即当前路径, 每个地址保存下一条待访问边的下标.
        var active = new LinkedHashMap<Integer, Integer>();
        var finished = new HashSet<Integer>();
        active.put(0, 0);
        while (!active.isEmpty()) {
            var frame = active.lastEntry();
            int pc = frame.getKey();
            var next = nodes.get(pc).next();
            int cursor = frame.getValue();
            if (cursor == next.size()) {
                active.remove(pc);
                finished.add(pc);
                continue;
            }
            // 保存下一条待访问的边, 避免长指令链耗尽调用栈.
            active.put(pc, cursor + 1);
            int target = next.get(cursor);
            require(nodes.containsKey(target));
            predecessors.get(target).add(pc);
            if (active.containsKey(target)) {
                candidates.computeIfAbsent(target, ignored -> new HashSet<>()).add(pc);
            } else if (!finished.contains(target)) {
                active.put(target, 0);
            }
        }
        require(finished.size() == nodes.size());
        return candidates;
    }

    // 从所有回边源反向搜索, 在循环头截断. 若仍能抵达入口, 则存在绕过循环头的路径, 图不可约.
    private static Set<Integer> collectBody(int header, Set<Integer> latches,
                                            Map<Integer, List<Integer>> predecessors, int remaining) {
        require(remaining > 0);
        var body = new HashSet<Integer>();
        body.add(header);
        var pending = new ArrayDeque<>(latches);
        while (!pending.isEmpty()) {
            int pc = pending.pop();
            if (body.add(pc)) {
                require(pc != 0 && body.size() <= remaining);
                pending.addAll(predecessors.get(pc));
            }
        }
        return body;
    }

    // 拒绝不满足分析前提的图, 与指令图读取器保持一致.
    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException();
        }
    }
}
