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
    // 捕获臂只接收各抛出点执行前的活跃值, 绝不能读取失败指令的目标寄存器.
    private DexLoopCatch guard;
    private List<Join> exceptional;
    // 仅在快速路径中允许分支落到共享的默认值入口.
    private DexTryPrefix prefix;
    private Join fastExit;
    private int normalEnd;
    private DexFrontend.Preview throwExit;
    private int checks;
    private ForwardExit forward;
    // 末尾回跳之前内嵌的共享返回区间, 与循环体互斥.
    private DexLoopTail embedded;
    // 同步块的异常边已核准为解锁并原样重抛, 不参与普通 catch 的值合流.
    private boolean monitor;

    /** 共享后继之前的条件跳板. 只有已核准的 goto 可以提前离开当前词法块. */
    private record ForwardExit(int jump, String label, Join out) {}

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

    // 保护表保留原始指令区间, 不以 Java 的 try 词法范围反推 PC.
    DexFrontend.Preview emitGuarded(DexTypedRegisters slots, DexLoopCatch plan) {
        guard = plan;
        return emit(slots, List.of(plan.loop()));
    }

    // 异常路径沿用保护区之前的定义, 仅在活跃值没有被覆盖时成立.
    DexFrontend.Preview emitPrefix(DexTypedRegisters slots, DexTryPrefix plan) {
        prefix = plan;
        return emit(slots, plan.loops());
    }

    // 快速路径, 跳过路径和异常路径在循环之前合流. 共享默认值只能在未走快速出口时执行.
    private DexTypedRegisters fastPath(DexTypedRegisters slots) {
        int start = prefix.start();
        var prior = previous.get(start);
        boolean guarded = prior != null && prior.next().size() == 2;
        int before = guarded ? prior.pc() : start;
        var initial = sequence(0, before, slots, null);
        int fallback = prefix.fallback();
        int exit = prefix.exit();
        require(!ssa.overwritten(start, code.handlers().getFirst().end()).intersects(live.get(fallback)));
        // 被忽略的 move-exception 不得覆盖共享后继仍要读取的值.
        int afterJump = prefix.normalEnd() + nodes.get(prefix.normalEnd()).width();
        require(!ssa.overwritten(afterJump, fallback).intersects(live.get(fallback)));
        var join = new Join(start, exit, exit, initial);
        open("fastPath: {");
        if (guarded) {
            var branch = condition(before);
            require(branch.target() == fallback);
            mark(before, false);
            open("if (" + DexPureChoice.predicate(initial, branch, true) + ") {");
        }
        open("try {");
        fastExit = join;
        var normal = sequence(start, prefix.normalEnd(), initial.copy(), null);
        if (fastExit != null) {
            leaveFastPath(normal);
        }
        for (var handler : code.handlers()) {
            depth--;
            int pc = handler.target();
            while (pc < fallback && !lines.containsKey(pc)) {
                mark(pc, true);
                pc = nodes.get(pc).next().getFirst();
            }
            open("} catch (" + DexTypes.sourceName(handler.type()) + " caught) {");
            line("// Continue with the fallback path.");
        }
        close();
        if (guarded) {
            close();
        }
        join.transfer(sequence(fallback, exit, initial.copy(), null));
        close();
        return join.state;
    }

    // 正常跳转越过共享默认值, 不能让 try 中的标志更新被默认值覆盖.
    private void leaveFastPath(DexTypedRegisters state) {
        fastExit.transfer(state);
        mark(prefix.normalEnd(), true);
        line("break fastPath;");
        fastExit = null;
    }

    // 锁前求值只执行一次, 所有正常循环出口在释放锁前合流.
    DexFrontend.Preview emitMonitorLoop(DexTypedRegisters slots) {
        require(result.equals("V"));
        var plan = DexMonitorLoop.analyze(code, ssa);
        registerLoops(plan.loops());
        normalEnd = words.length;
        append(method.segment(0, plan.enter(), result, slots, false));
        String type = slots.descriptor(plan.lock());
        require(type.startsWith("L") || type.startsWith("["));
        mark(plan.enter(), false);
        open("synchronized (" + slots.read(plan.lock(), type) + ") {");
        monitor = true;
        sequence(plan.enter() + 1, plan.exit(), slots, null);
        mark(plan.exit(), true);
        for (int pc = plan.handler(); pc < plan.handler() + 3; pc++) {
            mark(pc, true);
        }
        close();
        mark(plan.exit() + 1, false);
        line("return;");
        return finish(plan.protections());
    }

    // 锁内定义只有一条正常边能传入锁外循环. 早退及异常均先解锁再执行相同的清理.
    DexFrontend.Preview emitMonitor(DexTypedRegisters slots, DexMonitorFinally plan) {
        monitor = true;
        registerLoops(plan.loops());
        normalEnd = words.length;
        append(method.segment(0, plan.start(), result, slots, false));
        var cleanup = method.segment(plan.cleanup(), plan.cleanup() + 3, result, slots.copy(), false);
        open("try {");
        append(method.segment(plan.start(), plan.enter(), result, slots, false));
        int lock = Short.toUnsignedInt(words[plan.enter()]) >>> 8;
        String type = slots.descriptor(lock);
        require(type.startsWith("L") || type.startsWith("["));
        mark(plan.enter(), false);
        open("synchronized (" + slots.read(lock, type) + ") {");
        int test = plan.test();
        int resume = condition(test).target();
        var inside = slots.copy();
        append(method.segment(plan.enter() + 1, test, result, inside, false));
        mark(test, false);
        open("if (" + DexPureChoice.predicate(inside, condition(test), true) + ") {");
        mark(test + 2, true);
        mark(resume - 1, false);
        line("return;");
        close();
        append(method.segment(resume, plan.exit(), result, inside, false));
        int outside = plan.exit() + 1;
        var join = new Join(plan.enter() + 1, outside, outside, slots);
        join.transfer(inside);
        mark(plan.exit(), true);
        for (int pc = plan.inner(); pc < plan.inner() + 3; pc++) {
            mark(pc, true);
        }
        close();
        sequence(outside, plan.cleanup(), join.state, null);
        for (int pc = plan.cleanup() + 3; pc < plan.inner(); pc++) {
            mark(pc, true);
        }
        close();
        mark(plan.inner() + 3, true);
        open("finally {");
        mark(test + 3, true);
        mark(plan.inner() + 4, true);
        append(cleanup);
        mark(words.length - 1, true);
        close();
        return finish(plan.protections());
    }

    // 额外出口只允许内联返回或跳到当前主出口的直线分支, 实际消费时再核对条件边界.
    private void registerLoops(List<DexNaturalLoops.Loop> loops) {
        for (var loop : loops) {
            if (loops.size() == 1 && code.handlers().isEmpty() && loop.latches().size() == 1
                    && bodyEnd(loop) == words.length && !loop.exits().isEmpty()) {
                embedded = DexLoopTail.analyze(loop, nodes, previous, words);
                headers.put(loop.header(), loop);
                continue;
            }
            int exit = normalExit(loop);
            int end = extent(loop, exit);
            require(end > loop.header());
            for (int pc : nodes.keySet()) {
                if (loop.body().contains(pc) != (pc >= loop.header() && pc < end)) {
                    require(pc < end && pc > loop.header());
                    if (prefix == null && (guard == null || guard.arms().size() == 1)
                            && !linearBreak(loop, pc, exit)) {
                        require(loop.exits().contains(pc) && (DexLoopCatch.isReturn(words[pc] & 255)
                                || isGoto(pc) && nodes.get(pc).next().getFirst() == exit));
                    }
                }
            }
            headers.put(loop.header(), loop);
        }
    }

    // 逐节点验证空洞: 入口必须来自实际出口边, 中间只能顺序执行, 末尾必须跳往共享出口.
    private boolean linearBreak(DexNaturalLoops.Loop loop, int pc, int exit) {
        if (!code.handlers().isEmpty()) {
            return false;
        }
        var prior = previous.get(pc);
        if (!loop.exits().contains(pc) && (prior == null || loop.body().contains(prior.pc())
                || isGoto(prior.pc()) || !prior.next().equals(List.of(pc)))) {
            return false;
        }
        var node = nodes.get(pc);
        int next = pc + node.width();
        return isGoto(pc) ? node.next().equals(List.of(exit))
                : next < exit && !loop.body().contains(next) && node.next().equals(List.of(next));
    }

    // 无同步清理的常规循环入口.
    DexFrontend.Preview emit(DexTypedRegisters slots, List<DexNaturalLoops.Loop> loops) {
        registerLoops(loops);
        normalEnd = words.length;
        if (code.handlers().isEmpty() && (words[normalEnd - 1] & 255) == 0x27) {
            // 只有独立于正常返回的直线抛出尾部才允许作为提前退出路径.
            normalEnd = ssa.graph().nodes().stream().mapToInt(DexExceptionGraph.Node::pc)
                    .filter(pc -> DexLoopCatch.isReturn(words[pc] & 255)).max()
                    .orElseThrow(IllegalArgumentException::new) + 1;
        }
        if (prefix == null) {
            sequence(0, normalEnd, slots, null);
        } else {
            sequence(prefix.exit(), words.length, fastPath(slots), null);
        }
        if (normalEnd < words.length) {
            require(throwExit != null && depth == checks + 1);
            for (int i = 0; i < checks; i++) {
                close();
            }
            append(throwExit);
        }
        return finish(prefix != null ? prefix.protections() : guard == null ? List.of() : guard.protections());
    }

    // 每个指令地址必须恰好消费一次, 声明统一置于方法开头.
    private DexFrontend.Preview finish(List<DexFrontend.Protection> protections) {
        require(lines.keySet().equals(nodes.keySet()) && headers.isEmpty() && depth == 1);
        lines.replaceAll((pc, line) -> Math.min(line, row - 1) + declarations.size());
        String source = header + String.join("", declarations) + body + "}\n";
        require(source.length() <= 65536);
        return new DexFrontend.Preview(source, lines, structural, protections);
    }

    // 两个互斥循环可共享同一个返回, 前一循环的词法区间仅到自身回跳为止.
    private int extent(DexNaturalLoops.Loop loop, int exit) {
        if (guard != null) {
            return guard.bodyEnd();
        }
        if (code.handlers().isEmpty() && loop.latches().size() == 1 && exit == words.length - 1
                && DexLoopCatch.isReturn(words[exit] & 255) && bodyEnd(loop) < exit) {
            return bodyEnd(loop);
        }
        return exit;
    }

    // 主出口位于回跳指令之后, 其余内联返回必须在循环体内完整消费.
    private int normalExit(DexNaturalLoops.Loop loop) {
        if (embedded != null) {
            return embedded.exit();
        }
        if (prefix != null) {
            int end = bodyEnd(loop);
            int exit = end;
            for (int pc : loop.exits()) {
                require(pc <= end);
                if (pc < end) {
                    while (pc < end && !isGoto(pc)) {
                        require(nodes.get(pc).next().size() == 1);
                        pc += nodes.get(pc).width();
                    }
                    require(pc < end);
                    int target = nodes.get(pc).next().getFirst();
                    require(target >= end && (exit == end || exit == target));
                    exit = target;
                }
            }
            return exit;
        }
        return loop.exits().stream().mapToInt(Integer::intValue).max().orElseThrow(IllegalArgumentException::new);
    }

    // 回跳之后可能有只在遍历耗尽时执行的默认值定义.
    private int bodyEnd(DexNaturalLoops.Loop loop) {
        require(loop.latches().size() == 1);
        var latch = nodes.get(loop.latches().iterator().next());
        return latch.pc() + latch.width();
    }

    /** 内层分支只能跳向当前层的循环头或出口. */
    private record Frame(Join entry, Join exit, int exhausted, boolean consumesElement, Set<Integer> exits) {
        // 每条实际回边独立核准, 不能用其他回边的 PHI 更新代替当前边的进展.
        void repeat(DexTypedRegisters state) {
            require(entry.transfer(state) || consumesElement);
        }
    }

    // 在同一词法作用域按原顺序输出直线片段, 条件和嵌套循环递归处理.
    private DexTypedRegisters sequence(int start, int end, DexTypedRegisters state, Frame frame) {
        require(depth <= 24 && start <= end && (end == words.length || nodes.containsKey(end)));
        int pc = start;
        while (pc < end) {
            var nested = headers.remove(pc);
            if (nested != null) {
                int exit = normalExit(nested);
                require(exit <= end);
                state = loop(nested, exit, state);
                if (embedded != null) {
                    require(frame == null && end == words.length && depth == 1);
                    int last = embedded.after() - 1;
                    var done = sequence(exit, last, state, null);
                    append(method.segment(last, last + 1, result, done, true));
                    return state;
                }
                pc = exit;
                continue;
            }
            if (words[pc] == 0) {
                mark(pc++, true);
                continue;
            }
            int from = pc;
            while (pc < end && !headers.containsKey(pc)) {
                var node = nodes.get(pc);
                if (!node.handlers().isEmpty() && fastExit == null && !monitor) {
                    if (guard != null && pc == from + 2 && (words[from] & 255) == 0x22
                            && ((words[pc] & 255) == 0x70 || (words[pc] & 255) == 0x76)) {
                        // 相邻 new 和构造调用共享快照, 未初始化的目标不得在任何异常入口活跃.
                        int slot = Short.toUnsignedInt(words[from]) >>> 8;
                        require(ssa.call(pc).method().name().equals("<init>"));
                        require(node.handlers().stream().noneMatch(h -> live.get(h.target()).get(slot)));
                        pc += node.width();
                        continue;
                    }
                    if (pc != from) {
                        break;
                    }
                    require(exceptional != null);
                    for (var snapshot : exceptional) {
                        snapshot.transfer(state);
                    }
                }
                int op = words[pc] & 255;
                if (node.next().size() != 1 || op >= 0x28 && op <= 0x2a) {
                    break;
                }
                pc += node.width();
            }
            // 最后一个直线段连同 return 一起发射, 保留相邻字段读取的单次求值和行表.
            if (end == normalEnd && pc == end - 1 && DexLoopCatch.isReturn(words[pc] & 255)) {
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
            if (frame != null && embedded != null && pc == embedded.condition()) {
                require(target == embedded.after() && target <= end);
                open("if (" + DexPureChoice.predicate(state, test, true) + ") {");
                frame.exit.transfer(state);
                line("break;");
                close();
                pc = target;
                continue;
            }
            // 互斥分支中的第一段循环直接跳到共享返回, 不得穿入第二段循环.
            var first = headers.get(pc + 2);
            if (first != null && frame == null && code.handlers().isEmpty() && first.latches().size() == 1
                    && bodyEnd(first) == target && target < end && normalExit(first) == end - 1
                    && DexLoopCatch.isReturn(words[end - 1] & 255)) {
                headers.remove(pc + 2);
                open("if (" + DexPureChoice.predicate(state, test, true) + ") {");
                var done = loop(first, end - 1, state.copy());
                sharedReturn(end - 1, done);
                close();
                pc = target;
                continue;
            }
            if (target == normalEnd && normalEnd < words.length) {
                // 正常路径逐层深入且最终返回. 共享抛出尾部的每条入边都须生成相同实参.
                require(start == 0 && end == normalEnd && frame == null && depth == checks + 1 && checks < 16);
                var part = method.segment(target, words.length, result, state.copy(), true);
                require(throwExit == null || throwExit.source().equals(part.source()));
                throwExit = part;
                open("if (" + DexPureChoice.predicate(state, test, true) + ") {");
                checks++;
                pc += 2;
                continue;
            }
            if (fastExit != null && target == prefix.fallback() && end == prefix.normalEnd()) {
                require(start == prefix.start() && !ssa.overwritten(start, pc).intersects(live.get(target)));
                open("if (" + DexPureChoice.predicate(state, test, true) + ") {");
                var selected = state.copy();
                append(method.segment(pc + 2, end, result, selected, false));
                leaveFastPath(selected);
                close();
                return state;
            }
            if (target > pc + 2 && target <= end
                    && previous.get(target).pc() == target - 1
                    && DexLoopCatch.isReturn(words[target - 1] & 255)) {
                open("if (" + DexPureChoice.predicate(state, test, true) + ") {");
                var selected = state.copy();
                var second = previous.get(target - 1);
                if (second.pc() >= pc + 2 && second.next().size() == 2) {
                    // 两个条件都跳到同一正文, 仅连续落空时提前返回. 第二次求值不能提升到外层.
                    require(frame == null && start == 0 && end == words.length && code.handlers().isEmpty());
                    require(second.next().getLast() == target);
                    // 共享正文沿用首次判断前的快照, 因此不允许第二次求值改变其活跃输入.
                    require(!ssa.overwritten(pc + 2, second.pc()).intersects(live.get(target)));
                    append(method.segment(pc + 2, second.pc(), result, selected, false));
                    mark(second.pc(), false);
                    open("if (" + DexPureChoice.predicate(selected, condition(second.pc()), true) + ") {");
                    append(method.segment(target - 1, target, result, selected, true));
                    close();
                } else if (exceptional != null || frame == null && code.handlers().isEmpty()
                        && (containsLoop(pc, target) || nodes.get(pc + 2).next().size() == 2)) {
                    selected = sequence(pc + 2, target - 1, selected, frame);
                    append(method.segment(target - 1, target, result, selected, true));
                } else {
                    append(method.segment(pc + 2, target, result, selected, true));
                }
                close();
                pc = target;
                continue;
            }
            // if 跳过一条 goto 时, 落空边才执行转移. 条件和 goto 各自保留原始地址.
            var fallthrough = nodes.get(pc + 2);
            boolean skipped = target <= end && isGoto(pc + 2) && pc + 2 + fallthrough.width() == target;
            int jump = skipped ? fallthrough.next().getFirst() : target;
            if (skipped && forward != null && forward.jump() == pc + 2) {
                require(jump == forward.out().pc && target == end);
                open("if (" + DexPureChoice.predicate(state, test, true) + ") {");
                forward.out().transfer(state);
                mark(pc + 2, true);
                line("break " + forward.label() + ";");
                close();
                return state;
            }
            if (skipped && frame == null && jump < words.length && jump > target
                    && (jump < end || jump == end + 1 && code.handlers().isEmpty() && result.equals("V")
                    && words[end] == 0x0e && words[jump] == 0x0e)
                    && (jump == normalEnd - 1 || code.handlers().isEmpty())
                    && DexLoopCatch.isReturn(words[jump] & 255)) {
                // goto 直接到达单条返回, 用当前快照返回, 不执行被跳过的循环.
                open("if (" + DexPureChoice.predicate(state, test, true) + ") {");
                mark(pc + 2, true);
                sharedReturn(jump, state);
                close();
                pc = target;
                continue;
            }
            if (frame != null && guard != null && guard.reset() >= 0 && target > pc + 2 && target <= end
                    && isGoto(previous.get(target).pc()) && previous.get(target).next().equals(List.of(guard.reset()))) {
                // 这条回边额外经过 const/4. 先完成分支副作用再重置, 其余路径沿用当前计数.
                int tail = previous.get(target).pc();
                open("if (" + DexPureChoice.predicate(state, test, true) + ") {");
                var taken = sequence(pc + 2, tail, state.copy(), frame);
                int reset = guard.reset();
                require(ssa.constantType(reset).equals("I") && !ssa.sharedInteger(reset));
                taken.put(words[reset] >>> 8 & 15, "I", Integer.toString(words[reset] >> 12));
                frame.repeat(taken);
                mark(tail, true);
                line("continue;");
                close();
                pc = target;
                continue;
            }
            if (frame != null && (prefix != null || guard != null && guard.arms().size() > 1
                    || code.handlers().isEmpty() && frame.exits.contains(pc + 2))
                    && target > pc + 2 && target <= end
                    && isGoto(previous.get(target).pc())
                    && previous.get(target).next().getFirst() == frame.exit.pc) {
                var taken = state.copy();
                open("if (" + DexPureChoice.predicate(state, test, true) + ") {");
                int tail = previous.get(target).pc();
                if (guard != null) {
                    taken = sequence(pc + 2, tail, taken, frame);
                } else {
                    append(method.segment(pc + 2, tail, result, taken, false));
                }
                frame.exit.transfer(taken);
                mark(tail, true);
                line("break;");
                close();
                pc = target;
                continue;
            }
            if (frame != null && jump == frame.exhausted && jump != frame.exit.pc) {
                require(!skipped);
                var taken = state.copy();
                open("if (" + DexPureChoice.predicate(state, test, false) + ") {");
                append(method.segment(jump, frame.exit.pc, result, taken, false));
                frame.exit.transfer(taken);
                line("break;");
                close();
                pc += 2;
                continue;
            }
            if (frame != null && embedded != null && jump == embedded.skipped()) {
                jump = frame.exit.pc;
            }
            if (frame != null && (jump == frame.entry.pc || jump == frame.exit.pc)) {
                boolean again = jump == frame.entry.pc;
                open("if (" + DexPureChoice.predicate(state, test, skipped) + ") {");
                if (again) {
                    frame.repeat(state);
                } else {
                    frame.exit.transfer(state);
                }
                if (skipped) {
                    mark(pc + 2, true);
                }
                line(again ? "continue;" : "break;");
                close();
                pc = skipped ? target : pc + 2;
                continue;
            }
            // 菱形第一臂内的条件可以直接跳向臂尾 goto 的同一后继.
            target = localJoin(target, end);
            require(target > pc && target <= end);
            // 只能合并向前跳板. 直接跳到回跳指令可能绕过共享更新点.
            require(target != end || frame == null || !isGoto(end) || nodes.get(end).next().getFirst() > end);
            // 前向跳过 else 的 goto 与条件共同界定菱形. 不跨越循环边界.
            var tail = previous.get(target);
            if (tail.next().size() == 2 && tail.next().getLast() > target && tail.next().getLast() <= end
                    && tail.pc() > pc + 2 && !headers.containsKey(tail.pc())) {
                state = shortCircuit(pc, test, tail, state, frame);
                pc = tail.next().getLast();
                continue;
            }
            boolean diamond = isGoto(tail.pc()) && tail.next().getFirst() > target
                    && (frame == null || tail.next().getFirst() != frame.exit.pc);
            int merge = diamond ? localJoin(tail.next().getFirst(), end) : target;
            require(merge <= end && (frame == null || merge != frame.exit.pc));
            if (diamond && tail.pc() > pc + 2 && previous.get(tail.pc()).next().size() == 2
                    && previous.get(tail.pc()).next().getLast() == target) {
                state = forwardExit(pc, test, tail.pc(), merge, state, frame);
                pc = merge;
                continue;
            }
            var join = new Join(pc, merge, merge, state);
            int thenStart = pc + 2;
            String predicate = DexPureChoice.predicate(state, test, true);
            if (diamond && skipped) {
                // 落空路径只有跳板. 反转判断避免空分支, 但不能丢失未进入正文的 PHI 输入.
                open("if (" + DexPureChoice.predicate(state, test, false) + ") {");
                mark(tail.pc(), true);
                join.transfer(sequence(target, merge, state.copy(), frame));
                if (!join.changes.isEmpty()) {
                    depth--;
                    open("} else {");
                    join.transfer(state);
                }
                close();
                state = join.state;
                pc = merge;
                continue;
            }
            if (diamond && code.handlers().isEmpty()) {
                int check = guardedBranch(pc, tail.pc(), target);
                if (check >= 0) {
                    predicate = guardedPredicate(predicate, thenStart, check, state);
                    thenStart = condition(check).target();
                }
            }
            // 相邻条件跳到同一 else 时, 第二个判断不可单独落入第一臂的尾跳板.
            if (monitor && code.handlers().size() == 1 && diamond && thenStart < tail.pc()
                    && !headers.containsKey(thenStart) && nodes.get(thenStart).next().size() == 2
                    && condition(thenStart).target() == target) {
                // 短路表达式共享一行, 第二个条件只提供结构定位.
                mark(thenStart, true);
                predicate += " && " + DexPureChoice.predicate(state, condition(thenStart), true);
                thenStart += 2;
            }
            open("if (" + predicate + ") {");
            join.transfer(sequence(thenStart, diamond ? tail.pc() : target, state.copy(), frame));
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

    // 第二个判断可经跳板进入同一 else. 正文和 else 都不能读取短路路径中才定义的值.
    private int guardedBranch(int pc, int tail, int target) {
        int check = pc + 2;
        while (check < tail && nodes.get(check).next().size() == 1 && !isGoto(check)) {
            check += nodes.get(check).width();
        }
        if (check >= tail || nodes.get(check).next().size() != 2 || !isGoto(check + 2)
                || !nodes.get(check + 2).next().equals(List.of(target)) || containsLoop(pc, check + 2)) {
            return -1;
        }
        int bodyStart = condition(check).target();
        if (bodyStart != check + 2 + nodes.get(check + 2).width() || bodyStart >= tail) {
            return -1;
        }
        var written = ssa.overwritten(pc + 2, check);
        require(!written.intersects(live.get(bodyStart)) && !written.intersects(live.get(target)));
        return check;
    }

    // 短路条件内的数组读取和调用只在第一项成立时执行, 两个条件独立映射.
    private String guardedPredicate(String predicate, int start, int check, DexTypedRegisters state) {
        String flag = freshName();
        line("boolean " + flag + " = " + predicate + ";");
        open("if (" + flag + ") {");
        var checked = state.copy();
        append(method.segment(start, check, result, checked, false));
        mark(check, false);
        mark(check + 2, true);
        line(flag + " = " + DexPureChoice.predicate(checked, condition(check), false) + ";");
        close();
        return flag;
    }

    // 内层分支与外层臂末的无条件跳板指向同一更新点, 先在跳板处合流, 不重复消费更新指令.
    private int localJoin(int target, int end) {
        return target > end && end < normalEnd && isGoto(end) && nodes.get(end).next().getFirst() == target
                ? end : target;
    }

    // 返回臂内的循环仍然要消费完整的自然循环区间.
    private boolean containsLoop(int pc, int target) {
        return headers.keySet().stream().anyMatch(h -> h > pc && h < target);
    }

    // 复制的返回语句按当前边的快照求值, 不把同一地址的两份源码误标为精确定位.
    private void sharedReturn(int jump, DexTypedRegisters state) {
        var part = method.segment(jump, jump + 1, result, state.copy(), true);
        part.source().lines().forEach(source -> line(source.substring(4)));
        structural.add(jump);
    }

    // 两个条件都能直接进入共享正文, 但第二个条件的落空边要跳过正文.
    private DexTypedRegisters forwardExit(int pc, DexCondition test, int jump, int merge,
                                          DexTypedRegisters state, Frame frame) {
        require(forward == null && code.handlers().isEmpty());
        int target = test.target();
        var out = new Join(pc, merge, merge, state);
        var entry = new Join(pc, target, target, state);
        forward = new ForwardExit(jump, freshName(), out);
        open(forward.label() + ": {");
        open("if (" + DexPureChoice.predicate(state, test, true) + ") {");
        entry.transfer(sequence(pc + 2, target, state.copy(), frame));
        require(out.ready);
        forward = null;
        if (!entry.changes.isEmpty()) {
            depth--;
            open("} else {");
            entry.transfer(state);
        }
        close();
        out.transfer(sequence(target, merge, entry.state, frame));
        close();
        return out.state;
    }

    // A 命中直接进入正文, 否则先执行 B 的计算并按其结果跳过正文.
    private DexTypedRegisters shortCircuit(int pc, DexCondition test, DexExceptionGraph.Node tail,
                                            DexTypedRegisters state, Frame frame) {
        int bodyStart = test.target();
        int merge = tail.next().getLast();
        var written = ssa.overwritten(pc + 2, tail.pc());
        require(!written.intersects(live.get(bodyStart)) && !written.intersects(live.get(merge)));
        String flag = freshName();
        line("boolean " + flag + " = " + DexPureChoice.predicate(state, test, false) + ";");
        open("if (!" + flag + ") {");
        // 第二个条件求值也可能抛出异常, 必须沿实际路径更新异常快照.
        var checked = sequence(pc + 2, tail.pc(), state.copy(), frame);
        mark(tail.pc(), false);
        line(flag + " = " + DexPureChoice.predicate(checked, condition(tail.pc()), true) + ";");
        close();
        var join = new Join(bodyStart, merge, merge, state);
        open("if (" + flag + ") {");
        join.transfer(sequence(bodyStart, merge, state.copy(), frame));
        if (!join.changes.isEmpty()) {
            depth--;
            open("} else {");
            join.transfer(state);
        }
        close();
        return join.state;
    }

    // 回边和出口各有独立的 PHI. 条件回边在本轮局部变量仍可见时求值.
    private DexTypedRegisters loop(DexNaturalLoops.Loop loop, int exit, DexTypedRegisters state) {
        int bodyEnd = prefix != null || embedded != null ? bodyEnd(loop) : extent(loop, exit);
        var tail = previous.get(bodyEnd);
        require(bodyEnd == exit || isGoto(tail.pc()));
        require(loop.latches().contains(tail.pc()) && tail.next().getLast() == loop.header());
        var entry = new Join(loop.header(), bodyEnd, loop.header(), state);
        var out = new Join(loop.header(), prefix == null ? bodyEnd : exit, exit, state);
        var frame = new Frame(entry, out, prefix == null ? exit : bodyEnd, consumesElement(loop, exit), loop.exits());
        entry.transfer(state);
        if (guard != null) {
            exceptional = new ArrayList<>();
            for (var arm : guard.arms()) {
                var handler = arm.handler();
                var snapshot = new Join(loop.header(), handler.end(), handler.target(), entry.state);
                // Java 不分析异常发生前必经的赋值, 每臂必须有独立的入口定义.
                snapshot.transfer(entry.state);
                exceptional.add(snapshot);
            }
            open("try {");
        }
        open("while (true) {");
        var end = sequence(loop.header(), tail.pc(), entry.state.copy(), frame);
        if (isGoto(tail.pc())) {
            frame.repeat(end);
            mark(tail.pc(), true);
        } else {
            mark(tail.pc(), false);
            open("if (" + DexPureChoice.predicate(end, condition(tail.pc()), true) + ") {");
            out.transfer(end);
            line("break;");
            close();
            frame.repeat(end);
        }
        close();
        if (guard != null) {
            emitCatch(exit, out);
        }
        require(out.ready);
        return out.state;
    }

    // 只接受必经前缀: hasNext, move-result, if-eqz 出口, next. 成功路径在任何分叉前已取值.
    private boolean consumesElement(DexNaturalLoops.Loop loop, int exit) {
        int start = loop.header();
        int next = start + 6;
        if (guard != null || !loop.body().contains(next) || !iteratorCall(start, "hasNext", "()Z")
                || (words[start + 3] & 255) != 0x0a || (words[start + 4] & 255) != 0x38
                || words[start + 3] >> 8 != words[start + 4] >> 8 || condition(start + 4).target() != exit
                || !iteratorCall(next, "next", "()Ljava/lang/Object;")) {
            return false;
        }
        // 同槽但跨轮被重新赋值也不能证明是同一迭代器. SSA 的覆盖集包含宽写入的尾槽.
        int receiver = ssa.call(start).receiver();
        return receiver == ssa.call(next).receiver() && !ssa.overwritten(start, exit).get(receiver);
    }

    // 只信任已解码的 Iterator 接口调用, 不以同名方法或相似的返回类型替代协议.
    private boolean iteratorCall(int pc, String name, String descriptor) {
        int op = words[pc] & 255;
        if (op != 0x72 && op != 0x78) {
            return false;
        }
        var target = ssa.call(pc).method();
        return target.owner().equals("java/util/Iterator") && target.name().equals(name)
                && target.descriptor().equals(descriptor);
    }

    // 按异常表顺序发射, 不把物理相邻的下一臂当作落空路径.
    private void emitCatch(int exit, Join out) {
        for (int i = 0; i < guard.arms().size(); i++) {
            var arm = guard.arms().get(i);
            var handler = arm.handler();
            int pc = handler.target();
            var saved = exceptional.get(i).state;
            depth--;
            open("} catch (" + DexTypes.sourceName(handler.type()) + " caught) {");
            if (pc < arm.end() && (words[pc] & 255) == 0x0d) {
                saved.put(Short.toUnsignedInt(words[pc]) >>> 8, "L" + handler.type() + ";", "caught");
                mark(pc++, true);
            }
            if (pc < arm.end()) {
                append(method.segment(pc, arm.end(), result, saved, arm.returning()));
            }
            if (arm.jump()) {
                mark(arm.end(), true);
            }
            if (!arm.returning()) {
                require(handler.target() == exit || result.equals("V"));
                out.transfer(saved);
            }
        }
        exceptional = null;
        close();
    }

    /** 仅为本区间内重定义且在目标处活跃的槽分配 PHI, 每个前驱均须提供可赋值的值. */
    private final class Join {
        private final int pc;
        private final DexTypedRegisters state;
        private final BitSet changes;
        private boolean ready;

        // 清除作用域内临时定义, 防止错误沿用执行前的寄存器或残缺宽值.
        Join(int start, int end, int pc, DexTypedRegisters before) {
            this.pc = pc;
            state = before.copy();
            changes = ssa.overwritten(start, end);
            changes.stream().forEach(state::invalidate);
            changes.and(live.get(pc));
            live.get(pc).stream().forEach(slot -> ssa.verifyLive(pc, slot));
        }

        // 先保存所有 RHS 再提交, 避免交叉 move 或共享旧定义被顺序赋值破坏.
        boolean transfer(DexTypedRegisters incoming) {
            var copies = new ArrayList<String>();
            var pendingWrites = new HashSet<String>();
            for (int slot = changes.nextSetBit(0); slot >= 0; slot = changes.nextSetBit(slot + 1)) {
                String actual = incoming.descriptor(slot);
                String type = ready ? state.descriptor(slot) : actual;
                if (!ready && actual.length() > 1) {
                    // 泛型循环不能只凭擦除结果声明 PHI, 避免把类型变量改写成 Object.
                    require(code.signature().isEmpty());
                    type = ssa.loopReference(pc, slot);
                }
                require(ssa.acceptsType(actual, type));
                String javaType = DexTypedMethod.type(type);
                if (!ready) {
                    String name = freshName();
                    declarations.add("    " + javaType + " " + name + ";\n");
                    state.put(slot, type, name);
                }
                String dest = state.read(slot, type);
                String value = incoming.read(slot, actual);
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
            copies.forEach(DexLoopRegions.this::line);
            ready = true;
            return !copies.isEmpty();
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
