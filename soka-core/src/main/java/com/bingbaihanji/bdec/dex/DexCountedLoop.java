package com.bingbaihanji.bdec.dex;

import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 单归纳变量自然循环. 从图上验证出口和更新位置, 直线片段沿用类型化求值器. */
final class DexCountedLoop {
    private final DexCode code;
    private final DexTypedSsa ssa;
    private final DexTypedMethod method;
    private final String result;
    private final StringBuilder text;
    private final short[] words;
    private final Map<Integer, Integer> lines = new HashMap<>();
    private final Set<Integer> structural = new HashSet<>();
    private int row = 2;

    // 不跨方法保留分析状态.
    DexCountedLoop(DexCode code, DexTypedSsa ssa, DexTypedMethod method, String result, String header) {
        this.code = code;
        this.ssa = ssa;
        this.method = method;
        this.result = result;
        text = new StringBuilder(header);
        words = code.units();
    }

    // 只接管连续的单回边区间. 多个 break 可汇到同一个后继, continue 必须经过更新点.
    DexFrontend.Preview emit(DexTypedRegisters slots, Set<String> reserved) {
        var loops = DexNaturalLoops.analyze(ssa.graph());
        require(!loops.isEmpty());
        var live = ssa.loopInputs();
        if (loops.size() != 1 || !simple(loops.getFirst(), live)) {
            return new DexLoopRegions(code, ssa, method, result, text.toString(), reserved, live).emit(slots, loops);
        }
        var loop = loops.getFirst();
        require(loop.latches().size() == 1 && loop.exits().size() == 1);
        int latch = loop.latches().iterator().next();
        int exit = loop.exits().iterator().next();
        int start = loop.header();
        int step = latch - 2;
        require(step > start && loop.body().contains(step) && (words[step] & 255) == 0xd8);
        int index = Short.toUnsignedInt(words[step]) >>> 8;
        int delta = words[step + 1] >> 8;
        require(delta != 0 && (words[step + 1] & 255) == index);
        int op = words[latch] & 255;
        boolean post = DexCondition.supports(op);
        require(post || op >= 0x28 && op <= 0x2a);
        boolean skip = false;
        for (var node : ssa.graph().nodes()) {
            int pc = node.pc();
            require(loop.body().contains(pc) == (pc >= start && pc <= latch));
            if (pc == latch) {
                require(pc + node.width() == exit && node.next().getLast() == start);
            } else if (node.next().size() == 2) {
                int target = node.next().getLast();
                require(pc >= start && pc < step && (target == exit || target == step && !post));
                skip |= target == step;
            }
        }
        append(method.segment(0, start, result, slots, false), false);
        String initial = slots.read(index, "I");
        ssa.enterLoop(loop, step, index, slots);
        // 同时避开调用限定名首段和实际参数名, 保留静态调用的包名解析.
        String counter = "loopIndex";
        for (int suffix = 1; reserved.contains(counter); suffix++) {
            counter = "loopIndex" + suffix;
        }
        line("    int " + counter + " = " + initial + ";");
        slots.put(index, "I", counter);
        String update = counter + (delta == 1 ? "++" : delta == -1 ? "--" : " += " + delta);
        if (skip) {
            lines.put(step, row);
            line("    for (; ; " + update + ") {");
        } else {
            line(post ? "    do {" : "    while (true) {");
        }
        var body = slots.copy();
        int from = start;
        for (var node : ssa.graph().nodes()) {
            int pc = node.pc();
            if (pc >= start && pc < step && node.next().size() == 2) {
                append(method.segment(from, pc, result, body, false), true);
                var test = condition(pc);
                lines.put(pc, row);
                String action = test.target() == exit ? "break" : "continue";
                line("        if (" + DexPureChoice.predicate(body, test, false) + ") " + action + ";");
                from = pc + node.width();
            }
        }
        append(method.segment(from, step, result, body, false), true);
        if (!skip) {
            lines.put(step, row);
            line("        " + update + ";");
        }
        lines.put(latch, row);
        if (post) {
            // do-while 的条件位于循环体作用域之外, 仅允许读取入口不变量与更新后的归纳变量.
            line("    } while (" + DexPureChoice.predicate(slots, condition(latch), false) + ");");
        } else {
            structural.add(latch);
            line("    }");
        }
        append(method.segment(exit, words.length, result, slots, true), false);
        require(lines.size() == ssa.graph().nodes().size());
        return new DexFrontend.Preview(text.append("}\n").toString(), lines, structural, List.of());
    }

    // 保留已有的单计数器输出和行表. 嵌套, 多回边, 额外 PHI 或内部汇合单独结构化.
    private boolean simple(DexNaturalLoops.Loop loop, Map<Integer, BitSet> live) {
        if (loop.latches().size() != 1 || loop.exits().size() != 1) {
            return false;
        }
        int step = loop.latches().iterator().next() - 2;
        if (!loop.body().contains(step) || (words[step] & 255) != 0xd8) {
            return false;
        }
        int index = Short.toUnsignedInt(words[step]) >>> 8;
        // 不依赖归纳变量的后测条件可能折叠为常真表达式, 改用循环体内的条件退出.
        if (DexCondition.supports(words[step + 2] & 255)) {
            var test = condition(step + 2);
            if (test.left() != index && test.right() != index) {
                return false;
            }
        }
        // do-while 内定义的最后一次值可能只在出口活跃, 不能沿用循环前快照.
        int exit = loop.exits().iterator().next();
        var outputs = ssa.overwritten(loop.header(), exit);
        outputs.and(live.get(exit));
        outputs.clear(index);
        if (!outputs.isEmpty()) {
            return false;
        }
        var inputs = live.get(loop.header());
        for (int slot = inputs.nextSetBit(0); slot >= 0; slot = inputs.nextSetBit(slot + 1)) {
            if (slot != index && ssa.hasCarriedValue(loop.header(), slot)) {
                return false;
            }
        }
        for (var node : ssa.graph().nodes()) {
            if (node.next().size() == 2 && node.pc() != step + 2) {
                int target = node.next().getLast();
                if (target != step && !loop.exits().contains(target)) {
                    return false;
                }
            }
        }
        return true;
    }

    // 条件的目标由图核准, 末尾比较允许回边.
    private DexCondition condition(int pc) {
        return DexCondition.readSigned(words, pc, code.registers()).orElseThrow(IllegalArgumentException::new);
    }

    // 保留原始 PC, 只将片段的行号换算为方法内绝对行号.
    private void append(DexFrontend.Preview part, boolean nested) {
        part.lines().forEach((pc, relative) -> lines.put(pc, row + relative - 1));
        structural.addAll(part.structural());
        part.source().lines().forEach(source -> line(nested ? "    " + source : source));
    }

    // 所有分段共享同一文本预算.
    private void line(String source) {
        text.append(source).append('\n');
        require(text.length() <= 65536);
        row++;
    }
}
