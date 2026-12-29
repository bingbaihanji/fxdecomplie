package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 类型化调用的异常分派. 每条异常边使用调用前的槽定义, 不传播未完成的 move-result. */
final class DexTypedTry {
    private final short[] words;
    // 同步区和普通异常分派共享同一次指令解码与活跃性分析.
    private final DexCode code;
    private final DexTypedSsa ssa;
    private final DexTypedMethod method;
    private final String result;
    private final List<DexCode.Handler> handlers;
    private final Map<Integer, Integer> indexes = new HashMap<>();
    private final Map<Integer, DexExceptionGraph.Node> nodes = new HashMap<>();
    private final Map<Integer, Integer> lines = new HashMap<>();
    private final Set<Integer> structural = new HashSet<>();
    private final StringBuilder source;
    private int line = 2;
    // 汇合点只可使用进入 try 前可见且所有汇合路径均保留的值.
    private DexTypedRegisters shared;
    private int join = -1;

    // 校验异常边界与有序分派, 不把非连续的保护区提升成大 try.
    DexTypedTry(DexCode code, String result, DexTypedMethod method, String header, DexTypedSsa ssa) {
        this.method = method;
        this.result = result;
        words = code.units();
        this.code = code;
        this.ssa = ssa;
        handlers = code.handlers();
        source = new StringBuilder(header);
        var first = handlers.getFirst();
        for (var node : ssa.graph().nodes()) {
            indexes.put(node.pc(), indexes.size());
            nodes.put(node.pc(), node);
        }
        require(nodes.values().stream().anyMatch(node -> !node.handlers().isEmpty()));
        if (handlers.size() <= 2 && first.type() == null) {
            return;
        }
        require(handlers.size() <= 16 && handlers.stream().allMatch(h -> h.type() != null && h.target() >= h.end()));
        if (multipleRanges()) {
            // 建图已核准区间顺序和边界. 这里排除同区间多臂及分派不一致的情况.
            require(handlers.stream().allMatch(h -> h.type().equals(first.type()) && h.target() == first.target()));
            DexCatchArms.checkTyped(List.of(first));
        }
    }

    // 仅对单个空臂证明受检异常. Thread.join() 是 final, 子类符号引用也必须有真实的 Thread 父边.
    private void checkTyped(DexCode.Handler region) {
        if (handlers.size() != 1 || !"java/lang/InterruptedException".equals(region.type())) {
            DexCatchArms.checkTyped(handlers);
            return;
        }
        int pc = region.start();
        require(result.equals("V") && (op(pc) == 0x6e || op(pc) == 0x74));
        require(region.end() == pc + nodes.get(pc).width());
        var call = ssa.call(pc);
        var target = call.method();
        require(target.accessFlags() == -1 && target.name().equals("join") && target.descriptor().equals("()V")
                && ssa.acceptsType(call.receiverType(), "Ljava/lang/Thread;"));

        // release 直接共用 return, debug 在正常边跳过 move-exception. 跳转目标仍由 exit 核对.
        int last = words.length - 1;
        require(words[last] == 0x0e);
        if (region.end() == last) {
            require(region.target() == last);
        } else {
            int jump = op(region.end());
            require(jump >= 0x28 && jump <= 0x2a && region.target() == last - 1 && op(region.target()) == 0x0d);
        }
    }

    // 同一范围的不同捕获类型仍由原有的有序分派处理.
    private boolean multipleRanges() {
        return handlers.getFirst().start() != handlers.getLast().start();
    }

    // 委托调用不在 try 内. 只复用单个具名捕获和正常汇合的发射路径, 不能吞掉构造前缀.
    DexFrontend.Preview emitConstructor(DexTypedRegisters slots, int start, DexFrontend.Preview prelude) {
        var region = handlers.getFirst();
        require(handlers.size() == 1 && region.type() != null && region.start() >= start
                && words[words.length - 1] == 0x0e && joinedRange(region));
        lines.putAll(prelude.lines());
        structural.addAll(prelude.structural());
        line = (int) prelude.source().lines().count() + 1;
        return joinedVoid(region, slots, start);
    }

    // 所有分支必须终止或汇合, 并且每条原始指令恰有一个来源位置.
    DexFrontend.Preview emit(DexTypedRegisters slots) {
        var region = handlers.getFirst();
        if (region.type() == null) {
            if (handlers.size() == 2) {
                return splitMonitor(slots, region);
            }
            if (result.equals("V") && region.target() > region.end() && op(region.end()) >= 0x28
                    && op(region.end()) <= 0x2a) {
                return new DexGuardedCleanup(code, ssa, method, nodes).emit(slots, source.toString(), protections());
            }
            return region.target() > region.end() ? finallyReturn(slots, region) : synchronizedReturn(slots, region);
        }
        if (handlers.size() == 1 && result.equals("V") && words[words.length - 1] == 0x0e
                && !region.type().equals("java/lang/InterruptedException") && joinedRange(region)) {
            return joinedVoid(region, slots, 0);
        }
        append(0, region.start(), slots, false, 0);
        if (multipleRanges()) {
            return emitShared(slots, region);
        }
        checkTyped(region);
        shared = slots.copy();
        var exceptional = slots.copy();
        write("    try {");
        int pc = region.start();
        boolean guarded = false;
        while (pc < region.end()) {
            var node = nodes.get(pc);
            if (op(pc) == 0x38) {
                require(!guarded);
                guarded = true;
                mark(pc, false);
                int reg = Short.toUnsignedInt(words[pc]) >>> 8;
                String type = slots.descriptor(reg);
                require(type.equals("Z") || type.startsWith("L") || type.startsWith("["));
                exit(node.next().getLast(), slots);
                write("        if (" + slots.read(reg, type) + (type.equals("Z") ? "" : " != null") + ") {");
                pc += node.width();
            } else {
                // catch 只可读取每个可抛出点之前都有效的版本. check-cast 失败时原槽仍是旧引用.
                int opcode = op(pc);
                var effect = DexEffects.of(opcode);
                boolean produces = effect.invocation() || DexFilledArray.supports(opcode);
                require(produces || opcode == 0x1f || opcode == 0x20
                        || effect.initializesClass() && (effect.fieldRead() || effect.fieldWrite())
                        || DexIntDecoder.literalOp(opcode) || DexNumeric.width(opcode) != 0);
                if (effect.canThrow()) {
                    require(node.handlers().equals(handlers));
                    exceptional.retain(slots);
                } else {
                    require(effect.discardable() && node.handlers().isEmpty());
                }
                int next = pc + node.width();
                if (produces && next < words.length && op(next) >= 10 && op(next) <= 12) {
                    next++;
                }
                require(next <= region.end());
                append(pc, next, slots, false, guarded ? 2 : 1);
                pc = next;
            }
        }
        // 分支独占的返回属于当前 if, 只有共享的 void 出口需要延后写出.
        if (!result.equals("V") || op(pc) == 0x0e && pc < words.length - 1) {
            append(pc, pc + 1, slots, true, guarded ? 2 : 1);
        } else {
            exit(pc, slots);
        }
        if (guarded) {
            write("        }");
        }
        for (var handler : handlers) {
            arm(handler, exceptional.copy());
        }
        write("    }");
        if (join >= 0) {
            if (join > 0 && structural.contains(join - 1) && words[join - 1] == 0) {
                mark(join - 1, true);
            }
            append(join, words.length, shared, true, 0);
        }
        return finish();
    }

    // 直线保护区和处理器共享后续代码. D8 也可能让两个出口直接共用 return.
    private boolean joinedRange(DexCode.Handler region) {
        int end = region.end();
        if (end >= words.length || !nodes.containsKey(end)) {
            return false;
        }
        boolean skip = op(end) >= 0x28 && op(end) <= 0x2a;
        if (!(skip || words[end] == 0x0e) || !skip && region.target() != end && region.target() != end + 1) {
            return false;
        }
        return nodes.values().stream().filter(n -> n.pc() >= region.start() && n.pc() < end)
                .allMatch(n -> n.next().equals(List.of(n.pc() + n.width())));
    }

    // 不把任务提交后的后续调用移入 try. catch 只看得到在所有抛出点均未覆盖的入口值.
    private DexFrontend.Preview joinedVoid(DexCode.Handler region, DexTypedRegisters slots, int start) {
        int end = region.end();
        int handler = region.target();
        int last = words.length - 1;
        if (!region.type().contains("$") && nodes.values().stream().anyMatch(n -> n.pc() >= region.start()
                && n.pc() < end && (op(n.pc()) == 0x6e || op(n.pc()) == 0x74)
                && ssa.declaresCatch(n.pc(), region.type()))) {
            require(DexTypes.validOwner(region.type()));
        } else {
            checkTyped(region);
        }
        guards(start, region.start(), slots, words.length - 1);
        var exceptional = slots.copy();
        var after = slots.copy();
        // 即使 new 和构造被折叠, 也不能让处理器读取尚未初始化的对象.
        ssa.overwritten(region.start(), end).stream().forEach(exceptional::invalidate);
        write("    try {");
        append(region.start(), end, slots, false, 1);
        if (end == last) {
            require(handler == last);
            join = last;
        } else if (words[end] == 0x0e) {
            mark(end, false);
            write("        return;");
            join = last;
        } else {
            require(handler == end + nodes.get(end).width());
            join = nodes.get(end).next().getFirst();
            require(join >= handler && join <= last);
            mark(end, true);
        }
        if (handler < join && op(handler) == 0x0d) {
            mark(handler, true);
            exceptional.put(Short.toUnsignedInt(words[handler]) >>> 8, "L" + region.type() + ";", "caught");
            handler++;
        }
        write("    } catch (" + DexTypes.sourceName(region.type()) + " caught) {");
        append(handler, join, exceptional, false, 1);
        write("    }");
        after.retain(slots);
        after.retain(exceptional);
        guards(join, last, after, last);
        append(last, words.length, after, true, 0);
        return finish();
    }

    // 只把直接通往空返回的条件转为卫语句, 其他分支不能被当作直线代码吞掉.
    private void guards(int start, int end, DexTypedRegisters slots, int returnStart) {
        int last = words.length - 1;
        int from = start;
        for (int pc = start; pc < end;) {
            var node = nodes.get(pc);
            require(node != null);
            int next = pc + node.width();
            if (!DexCondition.supports(op(pc))) {
                pc = next;
                continue;
            }
            append(from, pc, slots, false, 0);
            var test = DexCondition.read(words, pc, code.registers()).orElseThrow(IllegalArgumentException::new);
            boolean inverse = test.target() != last && test.target() != returnStart;
            mark(pc, false);
            write("    if (" + DexPureChoice.predicate(slots, test, inverse) + ") {");
            if (inverse) {
                require(next < end && test.target() <= end);
                while (next < test.target() && op(next) >= 1 && op(next) <= 9) {
                    mark(next, true);
                    next += nodes.get(next).width();
                }
                require(next < end && test.target() == next + nodes.get(next).width());
                require(words[next] == 0x0e || op(next) >= 0x28 && op(next) <= 0x2a
                        && nodes.get(next).next().getFirst() == last);
                mark(next, words[next] != 0x0e);
                next = test.target();
            }
            write("        return;");
            write("    }");
            from = pc = next;
        }
        append(from, end, slots, false, 0);
    }

    // 分离的异常释放区不属于锁后正文. 只将锁内定义且锁外仍活跃的值提升到外层作用域.
    private DexFrontend.Preview splitMonitor(DexTypedRegisters slots, DexCode.Handler region) {
        int enter = region.start() - 1;
        int exit = region.end() - 1;
        int handler = region.target();
        var cleanup = handlers.getLast();
        int release = cleanup.start();
        int tail = cleanup.end() + 1;
        require(result.equals("V") && enter >= 0 && exit > enter && handler > exit + 1
                && tail < words.length && words[words.length - 1] == 0x0e && words[handler - 1] == 0x0e);
        require(cleanup.type() == null && cleanup.target() == handler && release > handler
                && cleanup.end() == release + 1 && op(enter) == 0x1d && op(exit) == 0x1e
                && op(handler) == 0x0d && op(release) == 0x1e && op(release + 1) == 0x27);
        int lock = register(enter);
        require(register(exit) == lock && register(release) == lock && register(handler) != lock
                && !ssa.overwritten(region.start(), exit).get(lock));
        DexMonitorRelease.verify(code, ssa, nodes.keySet(), handler, release + 1, lock);
        guards(0, enter, slots, tail);
        String type = slots.descriptor(lock);
        require(type.startsWith("L") || type.startsWith("["));
        String expression = slots.read(lock, type);
        var body = method.segment(region.start(), exit, result, slots, false);
        var exports = ssa.overwritten(region.start(), exit);
        exports.and(ssa.liveness().snapshot(exit + 1));
        var copies = new ArrayList<String>();
        for (int slot = exports.nextSetBit(0); slot >= 0; slot = exports.nextSetBit(slot + 1)) {
            String descriptor = slots.descriptor(slot);
            require(slots.generic(slot).isEmpty() && !slots.isSharedNull(slot));
            String name = "value" + (words.length + slot);
            write("    " + DexTypedMethod.type(descriptor) + " " + name + ";");
            copies.add("        " + name + " = " + slots.read(slot, descriptor) + ";");
            slots.put(slot, descriptor, name);
        }
        mark(enter, false);
        write("    synchronized (" + expression + ") {");
        append(body, 1);
        copies.forEach(this::write);
        mark(exit, true);
        for (int pc = handler; pc < tail; pc += nodes.get(pc).width()) {
            mark(pc, true);
        }
        write("    }");
        append(exit + 1, handler, slots, true, 0);
        // 仅丢弃直达 void 返回前的无副作用移动, 不能吞掉实际清理代码.
        for (int pc = tail; pc < words.length - 1; pc += nodes.get(pc).width()) {
            require(op(pc) >= 1 && op(pc) <= 9);
            mark(pc, true);
        }
        mark(words.length - 1, true);
        return finish();
    }

    // 正常路径在清理后返回, 异常路径执行相同的清理再重抛. 两份清理都必须位于保护区外.
    private DexFrontend.Preview finallyReturn(DexTypedRegisters slots, DexCode.Handler region) {
        int handler = region.target();
        int returning = handler - 1;
        int rethrow = words.length - 1;
        int length = returning - region.end();
        require(length > 0 && length % 3 == 0 && rethrow == handler + 1 + length);
        require(op(returning) >= 0x0e && op(returning) <= 0x11 && op(handler) == 0x0d
                && op(rethrow) == 0x27 && register(rethrow) == register(handler));

        append(0, region.start(), slots, false, 0);
        // 只允许读取进入 try 前就存在, 且在所有可能的异常点和正常出口都未被覆盖的值.
        var cleanup = slots.copy();
        ssa.overwritten(region.start(), region.end()).stream().forEach(cleanup::invalidate);
        cleanup.invalidate(register(handler));
        write("    try {");
        append(region.start(), region.end(), slots, false, 1);
        // return 只引用已经绑定的值, 不将任何产生返回值的指令移出原保护区.
        append(returning, handler, slots, true, 1);
        mark(handler, true);
        mark(rethrow, true);
        write("    } finally {");
        for (int pc = region.end(); pc < returning; pc += 3) {
            int copy = handler + 1 + pc - region.end();
            // 校验分派, 方法索引和解码后的所有输入, 不允许清理序列重新定义任何寄存器.
            require(DexInvokeDecoder.typedWidth(op(pc)) == 3 && op(pc) == op(copy)
                    && words[pc + 1] == words[copy + 1] && ssa.call(pc).equals(ssa.call(copy))
                    && ssa.call(pc).result().equals("V"));
            mark(copy, true);
            append(pc, pc + 3, cleanup, false, 1);
            structural.add(pc);
        }
        write("    }");
        return finish();
    }

    // 只消除完整的释放与重抛序列. 返回值已经在锁内求出, 返回指令本身只读一个稳定的槽.
    private DexFrontend.Preview synchronizedReturn(DexTypedRegisters slots, DexCode.Handler h) {
        int enter = h.start() - 1;
        int handler = h.target();
        int exit = handler - 2;
        require(enter >= 0 && exit > h.start() && h.end() == words.length - 1);
        require(op(enter) == 0x1d && op(exit) == 0x1e);
        int lock = register(enter);
        require(register(exit) == lock);
        DexMonitorRelease.verify(code, ssa, nodes.keySet(), handler, h.end(), lock);
        for (var node : nodes.values()) {
            int pc = node.pc();
            if (pc >= h.start() && pc < exit && ssa.writesSlot(pc, lock)) {
                // 仅在已释放的直达返回尾部允许覆盖锁槽. lockedBody 还要确认没有其他跳入路径.
                require(nodes.containsKey(pc - 1) && op(pc - 1) == 0x1e && register(pc - 1) == lock
                        && returnedConstant(pc));
            }
        }
        if (result.equals("V") && firstControl(0, enter) < enter) {
            append(DexMonitorPrefix.emit(code, method, slots, enter, ssa), 0);
        } else {
            append(0, enter, slots, false, 0);
        }
        String type = slots.descriptor(lock);
        require(type.startsWith("L") || type.startsWith("["));
        mark(enter, false);
        write("    synchronized (" + slots.read(lock, type) + ") {");
        require(op(exit + 1) >= 0xe && op(exit + 1) <= 0x11);
        int test = firstControl(h.start(), exit);
        if (result.equals("Z") && test == exit - 5
                && (op(test) == 0x38 || op(test) == 0x39)) {
            append(h.start(), test, slots, false, 1);
            booleanReturn(slots, test, exit);
        } else {
            require(!lockedBody(h.start(), exit, slots, 1, exit));
            append(exit + 1, handler, slots, true, 1);
        }
        mark(exit, true);
        for (int pc = handler; pc <= h.end(); pc += nodes.get(pc).width()) {
            mark(pc, true);
        }
        write("    }");
        return finish();
    }

    // 以指令为单位划分直线片段, 不在调用和结果之间拆分.
    private int firstControl(int pc, int end) {
        while (pc < end) {
            int opcode = op(pc);
            if (DexCondition.supports(opcode) || opcode == 0x1e || opcode >= 0x28 && opcode <= 0x2a) {
                break;
            }
            pc += nodes.get(pc).width();
        }
        require(pc <= end);
        return pc;
    }

    // 返回 true 表示本臂已返回, 不参与后续汇合. 分支内的读取和副作用不能越过条件.
    private boolean lockedBody(int start, int end, DexTypedRegisters slots, int depth, int exit) {
        require(depth <= 16);
        while (start < end) {
            int pc = firstControl(start, end);
            if (pc < end && op(pc) >= 0x28 && op(pc) <= 0x2a) {
                // 跳到公共释放点的常量返回臂, 不在另一臂重复消费 return 指令.
                require(pc == start + 1 && op(start) == 0x12 && pc + nodes.get(pc).width() == end
                        && nodes.get(pc).next().getFirst() == exit && (register(start) & 15) == register(exit + 1));
                require(result.equals("Z") || result.startsWith("[") || result.startsWith("L"));
                mark(start, false);
                mark(pc, true);
                write("    ".repeat(depth + 1) + "return " + DexTypedMethod.literal(result, words[start] >> 12) + ";");
                return true;
            }
            append(start, pc, slots, false, depth);
            if (pc == end) {
                break;
            }
            if (op(pc) == 0x1e) {
                require(register(pc) == register(exit) && op(end - 1) == op(exit + 1));
                require(pc + 2 == end || pc + 3 == end && returnedConstant(pc + 1));
                mark(pc, true);
                if (pc + 3 == end) {
                    mark(pc + 1, true);
                    mark(pc + 2, false);
                    String literal = DexTypedMethod.literal(result, words[pc + 1] >> 12);
                    write("    ".repeat(depth + 1) + "return " + literal + ";");
                } else {
                    append(pc + 1, end, slots, true, depth);
                }
                return true;
            }
            var test = DexCondition.read(words, pc, code.registers()).orElseThrow(IllegalArgumentException::new);
            int body = pc + 2;
            int after = test.target();
            boolean bridge = op(body) >= 0x28 && op(body) <= 0x2a;
            if (bridge) {
                // 条件成立时跳过一个 goto, 否则直接到外层汇合点.
                require(body + nodes.get(body).width() == after);
                mark(body, true);
                after = nodes.get(body).next().getFirst();
                body = test.target();
            }
            require(body < after && after <= end);
            String indent = "    ".repeat(depth + 1);
            var tail = ssa.graph().nodes().get(indexes.get(after) - 1);
            if (!bridge && tail.pc() > body && op(tail.pc()) >= 0x28 && op(tail.pc()) <= 0x2a
                    && tail.next().getFirst() != exit) {
                int merge = tail.next().getFirst();
                require(after < merge && merge <= end);
                lockedChoice(pc, test, tail.pc(), merge, slots, depth);
                start = merge;
                continue;
            }
            mark(pc, false);
            write(indent + "if (" + DexPureChoice.predicate(slots, test, !bridge) + ") {");
            var branch = slots.copy();
            if (!lockedBody(body, after, branch, depth + 1, exit)) {
                slots.retain(branch);
            }
            write(indent + "}");
            start = after;
        }
        return false;
    }

    // 两臂独立求值, 只在各自末尾转存, 公共字段写入及其异常边仍留在汇合点.
    private void lockedChoice(int pc, DexCondition test, int jump, int merge, DexTypedRegisters slots, int depth) {
        String predicate = DexPureChoice.predicate(slots, test, true);
        var choice = DexMonitorChoice.decode(method, ssa, slots, result, pc, jump, test.target(), merge);
        String indent = "    ".repeat(depth + 1);
        for (var item : choice.values()) {
            write(indent + item.type() + " " + item.name() + ";");
        }
        mark(pc, false);
        write(indent + "if (" + predicate + ") {");
        append(choice.first(), depth + 1);
        for (var item : choice.values()) {
            write(indent + "    " + item.name() + " = " + item.first() + ";");
        }
        mark(jump, true);
        write(indent + "} else {");
        append(choice.second(), depth + 1);
        for (var item : choice.values()) {
            write(indent + "    " + item.name() + " = " + item.second() + ";");
        }
        write(indent + "}");
    }

    // 释放后求值仅接受不可抛出且直接返回的常量, 不把字段读取或调用移入锁内.
    private boolean returnedConstant(int pc) {
        return op(pc) == 0x12 && (op(pc + 1) == 0xf || op(pc + 1) == 0x11)
                && (register(pc) & 15) == register(pc + 1);
    }

    // 两个 const/4 恰好产生相反的布尔值, 且唯一出口只返回该槽.
    private void booleanReturn(DexTypedRegisters slots, int test, int exit) {
        require(nodes.get(test).next().getLast() == test + 4 && op(test + 3) == 0x28
                && nodes.get(test + 3).next().getFirst() == exit && op(exit + 1) == 0xf);
        int dest = register(exit + 1);
        require(dest < 16 && op(test + 2) == 0x12 && op(test + 4) == 0x12);
        boolean positive = register(test + 2) == (dest | 16);
        require(register(test + 2) == (positive ? dest | 16 : dest)
                && register(test + 4) == (positive ? dest : dest | 16));
        String type = slots.descriptor(register(test));
        require(type.startsWith("L") || type.startsWith("["));
        mark(test, false);
        for (int pc : List.of(test + 2, test + 3, test + 4, exit + 1)) {
            mark(pc, true);
        }
        write("        return " + slots.read(register(test), type)
                + (positive == (op(test) == 0x38) ? " != null;" : " == null;"));
    }

    private int register(int pc) {
        return Short.toUnsignedInt(words[pc]) >>> 8;
    }

    // 每段 catch 只负责退出正常路径. 真正的处理器正文留在所有 try 外且只发射一次.
    private DexFrontend.Preview emitShared(DexTypedRegisters slots, DexCode.Handler first) {
        int target = first.target();
        int pc = first.start();
        var exceptional = slots.copy();
        String type = DexTypes.sourceName(first.type());
        boolean capture = op(target) == 0x0d;
        if (capture) {
            write("    " + type + " caught;");
        }
        write("    protectedCalls: {");
        for (var region : handlers) {
            // 间隔中的调用必须在 catch 的覆盖范围之外执行.
            append(pc, region.start(), slots, false, 1);
            protectedCalls(region, slots, exceptional);
            String failure = "value" + words.length;
            write("        } catch (" + type + " " + failure + ") {");
            if (capture) {
                write("            caught = " + failure + ";");
            }
            write("            break protectedCalls;");
            write("        }");
            pc = region.end();
        }
        // 正常路径只能独立返回, 或经一条跳板直达处理器末尾的共享空返回.
        require(pc < target);
        if (op(pc) >= 0x28 && op(pc) <= 0x2a) {
            var jump = nodes.get(pc);
            require(result.equals("V") && pc + jump.width() == target && target < words.length - 1
                    && jump.next().equals(List.of(words.length - 1)) && words[words.length - 1] == 0x0e);
            mark(pc, true);
            write("        return;");
        } else {
            require(DexLoopCatch.isReturn(op(target - 1)));
            append(pc, target, slots, true, 1);
        }
        write("    }");
        if (capture) {
            mark(target, true);
            exceptional.put(Short.toUnsignedInt(words[target]) >>> 8, "L" + first.type() + ";", "caught");
            target++;
        }
        require(DexLoopCatch.isReturn(op(words.length - 1)));
        append(target, words.length, exceptional, true, 0);
        return finish();
    }

    // 只接受完整的调用序列. 跨 try 的正常值通过显式赋值传递, 不把求值移出保护区.
    private void protectedCalls(DexCode.Handler region, DexTypedRegisters slots, DexTypedRegisters exceptional) {
        // 声明放在 try 外, 对应的复制必须紧跟在调用成功之后.
        record Call(DexFrontend.Preview part, String copy) { }
        var calls = new ArrayList<Call>();
        for (int pc = region.start(); pc < region.end();) {
            var node = nodes.get(pc);
            require(DexEffects.of(op(pc)).invocation() && node.handlers().equals(List.of(region)));
            exceptional.retain(slots);
            int next = pc + node.width();
            boolean hasResult = op(next) >= 0x0a && op(next) <= 0x0c;
            int end = hasResult ? next + 1 : next;
            require(end <= region.end());
            var part = method.segment(pc, end, result, slots, false);
            String copy = null;
            if (hasResult) {
                int slot = Short.toUnsignedInt(words[next]) >>> 8;
                String descriptor = slots.descriptor(slot);
                require(slots.generic(slot).isEmpty());
                // 名称使用指令地址范围外的编号, 避免与直线发射器生成的局部变量冲突.
                String name = "value" + (words.length + next + 1);
                write("        " + DexTypedMethod.type(descriptor) + " " + name + ";");
                copy = "            " + name + " = " + slots.read(slot, descriptor) + ";";
                slots.put(slot, descriptor, name);
            }
            calls.add(new Call(part, copy));
            pc = end;
        }
        write("        try {");
        for (var call : calls) {
            append(call.part(), 2);
            if (call.copy() != null) {
                write(call.copy());
            }
        }
    }

    // 原表逐项转换为指令序号, 即使区间相邻也不合并.
    private DexFrontend.Preview finish() {
        require(nodes.keySet().equals(lines.keySet()));
        return new DexFrontend.Preview(source.append("}\n").toString(), lines, structural, protections());
    }

    // 保护范围对应原图中的指令序号, 与源码中保留几份清理代码无关.
    private List<DexFrontend.Protection> protections() {
        return handlers.stream().map(h -> new DexFrontend.Protection(indexes.get(h.start()),
                indexes.get(h.end()), indexes.get(h.target()), h.type())).toList();
    }

    // 处理器可以丢弃异常, 也可以通过 move-exception 显式定义一个仅在本臂可见的槽.
    private void arm(DexCode.Handler handler, DexTypedRegisters slots) {
        int pc = handler.target();
        if (op(pc) == 0x0d) {
            mark(pc, true);
            slots.put(Short.toUnsignedInt(words[pc]) >>> 8, "L" + handler.type() + ";", "caught");
            pc++;
        }
        write("    } catch (" + DexTypes.sourceName(handler.type()) + " caught) {");
        int start = pc;
        while (pc != join && pc < words.length && !terminal(pc)) {
            var node = nodes.get(pc);
            require(node != null && node.next().size() == 1 && node.next().getFirst() == pc + node.width());
            pc += node.width();
        }
        if (!result.equals("V") && pc != join && op(pc) >= 0xf && op(pc) <= 0x11) {
            append(start, pc + 1, slots, true, 1);
        } else {
            append(start, pc, slots, false, 1);
            exit(pc, slots);
        }
    }

    // 只消除直达汇合点的跳板. 共享的 void 返回保留在 try 外, 不复制后续副作用.
    private void exit(int pc, DexTypedRegisters slots) {
        if (op(pc) >= 0x28 && op(pc) <= 0x2a) {
            int next = nodes.get(pc).next().getFirst();
            require(next > pc);
            mark(pc, true);
            pc = next;
        }
        if (words[pc] == 0) {
            // 共享的 D8 对齐 nop 稍后映射到实际汇合语句, 不落在被跳过的分支内.
            structural.add(pc);
            pc++;
        }
        require((join == -1 || pc == join) && nodes.containsKey(pc));
        require(!result.equals("V") || pc == words.length - 1 && words[pc] == 0x0e);
        join = pc;
        shared.retain(slots);
    }

    // 处理器的非直线出口由外层负责消费.
    private boolean terminal(int pc) {
        int op = op(pc);
        return op == 0 || op >= 0x0e && op <= 0x11 || op >= 0x28 && op <= 0x2a;
    }

    // 复用直线寄存器解码器, 仅平移片段行号, 不重新猜测原型或定义.
    private void append(int start, int end, DexTypedRegisters slots, boolean returning, int depth) {
        require(start <= end && end <= words.length && (!returning || start < end));
        append(method.segment(start, end, result, slots, returning), depth);
    }

    // 平移已验证片段的行表, 调用和结果的精确来源保持在同一行.
    private void append(DexFrontend.Preview part, int depth) {
        var body = part.source().lines().toList();
        part.lines().forEach((pc, row) -> {
            require((row <= body.size() || row == body.size() + 1 && part.structural().contains(pc))
                    && lines.putIfAbsent(pc, line + row - 1) == null);
        });
        structural.addAll(part.structural());
        for (String statement : body) {
            write("    ".repeat(depth) + statement);
        }
    }

    // 仅对已验证的指令起点获取操作码.
    private int op(int pc) {
        require(nodes.containsKey(pc));
        return words[pc] & 255;
    }

    // 折叠的跳板和处理器入口不算精确来源.
    private void mark(int pc, boolean inferred) {
        require(lines.putIfAbsent(pc, line) == null);
        if (inferred) {
            structural.add(pc);
        }
    }

    // 行号从方法签名开始, 每次写入一个完整行.
    private void write(String statement) {
        require(source.length() + statement.length() < 65536);
        source.append(statement).append('\n');
        line++;
    }
}
