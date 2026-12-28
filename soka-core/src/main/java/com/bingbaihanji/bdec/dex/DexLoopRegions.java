package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 结构化连续的自然循环和循环内菱形. 每条实际边单独写入汇合变量, 不猜测入口默认值. */
final class DexLoopRegions {
    private final DexCode code;
    private final DexTypedSsa ssa;
    private final DexTypedMethod method;
    private final String result;
    private final String header;
    private final short[] words;
    private final Set<String> reserved;
    private final Map<Integer, BitSet> live;
    private final Map<Integer, DexExceptionGraph.Node> nodes = new HashMap<>();
    private final Map<Integer, DexExceptionGraph.Node> previous = new HashMap<>();
    private final Map<Integer, DexNaturalLoops.Loop> headers = new HashMap<>();
    private final Map<Integer, Integer> lines = new HashMap<>();
    private final Set<Integer> structural = new HashSet<>();
    private final List<String> declarations = new ArrayList<>();
    private final StringBuilder body = new StringBuilder();
    private int row = 2;
    private int depth = 1;
    private int suffix;

    // 索引指令边界, 不在操作数字中寻找 goto 或分支.
    DexLoopRegions(DexCode code, DexTypedSsa ssa, DexTypedMethod method, String result, String header,
                   Set<String> reserved, Map<Integer, BitSet> live) {
        this.code = code;
        this.ssa = ssa;
        this.method = method;
        this.result = result;
        this.header = header;
        this.reserved = reserved;
        this.live = live;
        words = code.units();
        for (var node : ssa.graph().nodes()) {
            nodes.put(node.pc(), node);
            previous.put(node.pc() + node.width(), node);
        }
    }

    // 仅消费有完整退出路径的区域. 每条指令必须恰好归属一个语句或结构位置.
    DexFrontend.Preview emit(DexTypedRegisters slots, List<DexNaturalLoops.Loop> loops) {
        for (var loop : loops) {
            require(loop.exits().size() == 1);
            int end = loop.exits().iterator().next();
            require(end > loop.header());
            for (int pc : nodes.keySet()) {
                require(loop.body().contains(pc) == (pc >= loop.header() && pc < end));
            }
            headers.put(loop.header(), loop);
        }
        sequence(0, words.length, slots, null);
        require(lines.size() == nodes.size() && headers.isEmpty());
        lines.replaceAll((pc, line) -> Math.min(line, row - 1) + declarations.size());
        String source = header + String.join("", declarations) + body + "}\n";
        require(source.length() <= 65536);
        return new DexFrontend.Preview(source, lines, structural, List.of());
    }

    /** 内层分支只能跳向当前层的循环头或出口. */
    private record Frame(Join entry, Join exit) {}

    // 在同一词法作用域按原顺序输出直线片段, 条件和嵌套循环递归处理.
    private DexTypedRegisters sequence(int start, int end, DexTypedRegisters state, Frame frame) {
        require(depth <= 24 && start <= end && (end == words.length || nodes.containsKey(end)));
        int pc = start;
        while (pc < end) {
            var nested = headers.remove(pc);
            if (nested != null) {
                int exit = nested.exits().iterator().next();
                require(exit <= end);
                state = loop(nested, exit, state);
                pc = exit;
                continue;
            }
            int from = pc;
            while (pc < end && !headers.containsKey(pc)) {
                var node = nodes.get(pc);
                int op = words[pc] & 255;
                if (node.next().size() != 1 || op >= 0x28 && op <= 0x2a) {
                    break;
                }
                pc += node.width();
            }
            // 最后一个直线段连同 return 一起发射, 保留相邻字段读取的单次求值和行表.
            if (end == words.length && pc == end - 1) {
                append(method.segment(from, end, result, state, true));
                return state;
            }
            if (from < pc) {
                append(method.segment(from, pc, result, state, false));
                continue;
            }
            var test = condition(pc);
            int target = test.target();
            mark(pc, false);
            if (frame != null && (target == frame.entry.pc || target == frame.exit.pc)) {
                boolean again = target == frame.entry.pc;
                open("if (" + DexPureChoice.predicate(state, test, false) + ") {");
                (again ? frame.entry : frame.exit).transfer(state);
                line(again ? "continue;" : "break;");
                close();
                pc += 2;
                continue;
            }
            require(target > pc && target <= end && !(target == end && isGoto(end)));
            // 前向跳过 else 的 goto 与条件共同界定菱形. 不跨越循环边界.
            var tail = previous.get(target);
            boolean diamond = isGoto(tail.pc()) && tail.next().getFirst() > target;
            int merge = diamond ? tail.next().getFirst() : target;
            require(merge <= end && (frame == null || merge != frame.exit.pc));
            var join = new Join(pc, merge, merge, state);
            open("if (" + DexPureChoice.predicate(state, test, true) + ") {");
            join.transfer(sequence(pc + 2, diamond ? tail.pc() : target, state.copy(), frame));
            if (diamond) {
                mark(tail.pc(), true);
            }
            if (diamond || !join.changes.isEmpty()) {
                depth--;
                open("} else {");
                join.transfer(diamond ? sequence(target, merge, state.copy(), frame) : state);
            }
            close();
            state = join.state;
            pc = merge;
        }
        require(pc == end);
        return state;
    }

    // 回边和出口各有独立的 PHI. 条件回边在本轮局部变量仍可见时求值.
    private DexTypedRegisters loop(DexNaturalLoops.Loop loop, int exit, DexTypedRegisters state) {
        var tail = previous.get(exit);
        require(loop.latches().contains(tail.pc()) && tail.next().getLast() == loop.header());
        var entry = new Join(loop.header(), exit, loop.header(), state);
        var out = new Join(loop.header(), exit, exit, state);
        // 无跨轮活跃更新的自旋分支不属于此路径, 沿用原有拒绝策略.
        require(!entry.changes.isEmpty());
        entry.transfer(state);
        open("while (true) {");
        var end = sequence(loop.header(), tail.pc(), entry.state.copy(), new Frame(entry, out));
        if (isGoto(tail.pc())) {
            entry.transfer(end);
            mark(tail.pc(), true);
        } else {
            mark(tail.pc(), false);
            open("if (" + DexPureChoice.predicate(end, condition(tail.pc()), true) + ") {");
            out.transfer(end);
            line("break;");
            close();
            entry.transfer(end);
        }
        close();
        require(out.ready);
        return out.state;
    }

    /** 仅为本区间内重定义且在目标处活跃的槽分配 PHI, 每个前驱均须提供同类型的值. */
    private final class Join {
        private final int pc;
        private final int startPc;
        private final DexTypedRegisters state;
        private final BitSet changes;
        private boolean ready;

        // 清除作用域内临时定义, 防止错误沿用执行前的寄存器或残缺宽值.
        Join(int start, int end, int pc, DexTypedRegisters before) {
            this.pc = pc;
            startPc = start;
            state = before.copy();
            changes = ssa.overwritten(start, end);
            changes.stream().forEach(state::invalidate);
            changes.and(live.get(pc));
            live.get(pc).stream().forEach(slot -> ssa.verifyLive(pc, slot));
        }

        // 先保存所有 RHS 再提交, 避免交叉 move 或共享旧定义被顺序赋值破坏.
        void transfer(DexTypedRegisters incoming) {
            var copies = new ArrayList<String>();
            var pendingWrites = new HashSet<String>();
            for (int slot = changes.nextSetBit(0); slot >= 0; slot = changes.nextSetBit(slot + 1)) {
                String type = incoming.descriptor(slot);
                require(type.length() == 1);
                String javaType = DexTypedMethod.type(type);
                if (!ready) {
                    String name = freshName();
                    declarations.add("    " + javaType + " " + name + ";\n");
                    state.put(slot, type, name);
                }
                String dest = state.read(slot, type);
                String value = incoming.read(slot, type);
                if (!dest.equals(value)) {
                    if (pendingWrites.contains(value)) {
                        String saved = freshName();
                        line(javaType + " " + saved + " = " + value + ";");
                        value = saved;
                    }
                    pendingWrites.add(dest);
                    copies.add(dest + " = " + value + ";");
                }
            }
            // 每条回边都必须实际传递更新, 不能由另一条回边的更新替它证明进展.
            require(!ready || pc != startPc || !copies.isEmpty());
            copies.forEach(DexLoopRegions.this::line);
            ready = true;
        }
    }

    // 避开方法参数及静态调用的包名.
    private String freshName() {
        String name;
        do {
            name = "loopState" + suffix++;
        } while (reserved.contains(name));
        return name;
    }

    // 拒绝把无条件跳转或返回误判为 if.
    private DexCondition condition(int pc) {
        return DexCondition.readSigned(words, pc, code.registers()).orElseThrow(IllegalArgumentException::new);
    }

    // DEX 的三种无条件分支共享同一结构标记.
    private boolean isGoto(int pc) {
        int op = words[pc] & 255;
        return op >= 0x28 && op <= 0x2a;
    }

    // 不重复消费节点, 结构位置与精确位置分开记录.
    private void mark(int pc, boolean inferred) {
        require(lines.put(pc, row) == null);
        if (inferred) {
            structural.add(pc);
        }
    }

    // 合并直线段的相对行号和缩进, move 可以只占结构位置.
    private void append(DexFrontend.Preview part) {
        part.lines().forEach((pc, relative) -> require(lines.put(pc, row + relative - 1) == null));
        structural.addAll(part.structural());
        part.source().lines().forEach(source -> line(source.substring(4)));
    }

    // 开启一个词法作用域.
    private void open(String source) {
        line(source);
        depth++;
    }

    // 结束当前词法作用域.
    private void close() {
        depth--;
        line("}");
    }

    // 共享方法级文本预算.
    private void line(String source) {
        body.append("    ".repeat(depth)).append(source).append('\n');
        require(body.length() <= 65536);
        row++;
    }
}
