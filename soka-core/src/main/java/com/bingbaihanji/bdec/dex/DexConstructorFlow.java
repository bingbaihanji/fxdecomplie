package com.bingbaihanji.bdec.dex;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 构造调用后的确定赋值分析. 只接受前向边, 接收者身份由直线片段另行校验. */
final class DexConstructorFlow {
    private DexConstructorFlow() {
        throw new AssertionError();
    }

    /** 汇合时必写取交集, 可能写取并集. 不共享可变集合. */
    private record State(Set<String> definite, Set<String> possible) {
        // 分支上的二次赋值即使只在一条路径上发生也不能发布.
        State assign(String name) {
            var all = new HashSet<>(definite);
            var any = new HashSet<>(possible);
            require(any.add(name));
            all.add(name);
            return new State(all, any);
        }

        // 仅合并实际到达该入口的路径, 抛出边没有正常后继.
        State merge(State other) {
            var all = new HashSet<>(definite);
            var any = new HashSet<>(possible);
            all.retainAll(other.definite);
            any.addAll(other.possible);
            return new State(all, any);
        }
    }

    // 入口已经消费 super 或 this 调用, 不允许从正文跳回构造前缀.
    static Set<Integer> verify(DexCode code, DexExceptionGraph graph, int start, Set<String> delegated) {
        require(code.handlers().isEmpty());
        var provenReads = new HashSet<Integer>();
        var required = new HashSet<String>();
        for (var field : code.fields().values()) {
            if (field.isFinal() && !field.isStatic()) {
                require(required.add(field.name()));
            }
        }
        var entries = new HashMap<Integer, State>();
        entries.put(start, new State(delegated, delegated));
        var words = code.units();
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if (pc < start) {
                require(node.next().size() == 1 && node.next().getFirst() == pc + node.width());
                continue;
            }
            var state = entries.remove(pc);
            require(state != null);
            int op = words[pc] & 255;
            if (op >= 0x52 && op <= 0x5f) {
                var field = code.fields().get(Short.toUnsignedInt(words[pc + 1]));
                if (field != null && field.isFinal()) {
                    if (op >= 0x59) {
                        state = state.assign(field.name());
                    } else if (state.definite.contains(field.name())) {
                        // 只为已关联声明且所有前驱均已赋值的读取提供证明.
                        provenReads.add(pc);
                    }
                }
            }
            if (node.next().isEmpty()) {
                require(op == 0x27 || op == 0x0e && state.definite.containsAll(required));
            }
            for (int next : node.next()) {
                require(next > pc);
                entries.merge(next, state, State::merge);
            }
        }
        require(entries.isEmpty());
        return Set.copyOf(provenReads);
    }
}
