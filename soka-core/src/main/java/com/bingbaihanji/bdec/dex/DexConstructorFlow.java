package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** 构造调用后的确定赋值分析. 接收者身份由直线片段另行校验. */
final class DexConstructorFlow {
    // 按出队次数和访问的边数计费, 过于复杂的图不发布部分证明.
    private static final int MAX_WORK = 65_536;

    // 禁止实例化.
    private DexConstructorFlow() {
        throw new AssertionError();
    }

    /** 按实例 final 字段紧凑编号, 只修改副本以隔离各指令的入口状态. */
    private record State(BitSet definite, BitSet possible) {
        // 可能写只增不减, 任一前驱已写就可以安全拒绝二次赋值.
        State assign(int bit) {
            require(!possible.get(bit));
            var all = (BitSet) definite.clone();
            var any = (BitSet) possible.clone();
            all.set(bit);
            any.set(bit);
            return new State(all, any);
        }

        // 仅合并实际到达的前驱, 必写取交集, 可能写取并集.
        State merge(State other) {
            var all = (BitSet) definite.clone();
            var any = (BitSet) possible.clone();
            all.and(other.definite);
            any.or(other.possible);
            return new State(all, any);
        }
    }

    // 入口已经消费 super 或 this 调用, 只把正常返回的委托事实带入正文.
    static Set<Integer> verify(DexCode code, DexExceptionGraph graph, int start, Set<String> delegated) {
        require(code.handlers().size() <= 1);
        var required = new HashSet<String>();
        var bits = new HashMap<Integer, Integer>();
        var initial = new BitSet();
        for (var entry : code.fields().entrySet()) {
            var field = entry.getValue();
            if (field.isFinal() && !field.isStatic()) {
                require(required.add(field.name()));
                int bit = bits.size();
                bits.put(entry.getKey(), bit);
                if (delegated.contains(field.name())) {
                    initial.set(bit);
                }
            }
        }

        var words = code.units();
        var body = new HashMap<Integer, DexExceptionGraph.Node>();
        for (var node : graph.nodes()) {
            require(node.handlers().isEmpty() || node.pc() >= start && node.handlers().equals(code.handlers()));
            int pc = node.pc();
            if (pc < start) {
                require(node.next().size() == 1 && node.next().getFirst() == pc + node.width());
            } else {
                require(body.put(pc, node) == null);
            }
        }
        if (!code.handlers().isEmpty()) {
            checkHandler(code, words, body, start);
        }
        var entries = propagate(words, body, start, bits, new State(initial, initial));

        // 迟到的前驱可能撤销必写事实, 只在收敛后检查出口和签发读证明.
        var provenReads = new HashSet<Integer>();
        boolean hasExit = false;
        for (var node : body.values()) {
            int pc = node.pc();
            var state = entries.get(pc);
            require(state != null);
            int op = words[pc] & 255;
            if (op >= 0x52 && op <= 0x58) {
                var bit = bits.get(Short.toUnsignedInt(words[pc + 1]));
                if (bit != null && state.definite.get(bit)) {
                    provenReads.add(pc);
                }
            }
            if (node.next().isEmpty()) {
                // 未捕获的 throw 不要求字段写全, 也不向正常出口传播.
                require(op == 0x27 || op == 0x0e && state.definite.cardinality() == required.size());
                hasExit = true;
            }
        }
        require(hasExit);
        return Set.copyOf(provenReads);
    }

    // 仅允许前缀后的单个具名 catch 和直线 try. 具体类型与卫语句由 joinedVoid 继续核准.
    private static void checkHandler(DexCode code, short[] words, Map<Integer, DexExceptionGraph.Node> body,
                                     int start) {
        var region = code.handlers().getFirst();
        int end = region.end();
        int target = region.target();
        int last = words.length - 1;
        require(region.type() != null && region.start() >= start && region.start() < end && target >= end);
        require(body.containsKey(region.start()) && body.containsKey(end) && body.containsKey(target));
        require(words[last] == 0x0e);

        // 正常出口和处理器的具体拼接由异常区域发射器校验, 此处只验证赋值边界.
        boolean dispatched = false;
        for (var node : body.values()) {
            int pc = node.pc();
            int op = words[pc] & 255;
            boolean inTry = pc >= region.start() && pc < end;
            var effect = DexEffects.of(op);
            boolean hasHandler = !node.handlers().isEmpty();
            require(hasHandler == (inTry && effect.canThrow()));
            dispatched |= hasHandler;
            if (inTry) {
                require(node.next().size() == 1 && node.next().getFirst() == pc + node.width());
            }
            if (inTry && effect.fieldWrite()) {
                var field = code.fields().get(Short.toUnsignedInt(words[pc + 1]));
                require(field == null || !field.isFinal());
            }
            // 循环与异常区域的组合不在构造器的直线捕获路径内.
            for (int next : node.next()) {
                require(next > pc);
            }
        }
        require(dispatched);
    }

    // 首次到达直接采用前驱状态, 后续仅在入口事实发生变化时重新调度.
    private static Map<Integer, State> propagate(short[] words, Map<Integer, DexExceptionGraph.Node> body,
                                                  int start, Map<Integer, Integer> bits, State initial) {
        require(body.containsKey(start));
        var entries = new HashMap<Integer, State>();
        entries.put(start, initial);
        var pending = new LinkedHashSet<Integer>();
        pending.add(start);
        int budget = MAX_WORK;
        while (!pending.isEmpty()) {
            int pc = pending.removeFirst();
            var node = body.get(pc);
            // 正文索引不含构造前缀, 允许回到 start 但不能再次执行构造调用.
            require(node != null);
            budget -= 1 + node.next().size() + node.handlers().size();
            require(budget >= 0 && !Thread.currentThread().isInterrupted());
            var incoming = entries.get(pc);
            // 指令可能尚未完成, 处理器只能看到指令执行前的赋值事实.
            for (var handler : node.handlers()) {
                offer(entries, pending, handler.target(), incoming);
            }
            var outgoing = incoming;
            int op = words[pc] & 255;
            if (op >= 0x59 && op <= 0x5f) {
                var bit = bits.get(Short.toUnsignedInt(words[pc + 1]));
                if (bit != null) {
                    outgoing = outgoing.assign(bit);
                }
            }
            for (int next : node.next()) {
                offer(entries, pending, next, outgoing);
            }
        }
        return entries;
    }

    // 两类边在目标入口使用相同的汇合规则, 等待处理的地址只入队一次.
    private static void offer(Map<Integer, State> entries, Set<Integer> pending, int target, State incoming) {
        var before = entries.get(target);
        var merged = before == null ? incoming : before.merge(incoming);
        if (!merged.equals(before)) {
            entries.put(target, merged);
            pending.add(target);
        }
    }
}
