package com.bingbaihanji.bdec.dex;

import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 单一保护区内各路径独立终止. 按物理边界切片, 按异常表顺序发射捕获臂. */
final class DexTerminalTry {
    private final DexCode code;
    private final short[] words;
    private final DexTypedSsa ssa;
    private final Map<Integer, DexExceptionGraph.Node> nodes;
    private final DexTryOutput out;

    DexTerminalTry(DexCode code, DexTypedSsa ssa, Map<Integer, DexExceptionGraph.Node> nodes, DexTryOutput out) {
        this.code = code;
        words = code.units();
        this.ssa = ssa;
        this.nodes = nodes;
        this.out = out;
    }

    // 只有末指令为 throw 的独立处理器才走本路径. 不把多字指令的操作数当作终结指令.
    static boolean supports(short[] words, List<DexCode.Handler> handlers, Map<Integer, DexExceptionGraph.Node> nodes) {
        int end = handlers.getFirst().end();
        return nodes.containsKey(words.length - 1) && (words[words.length - 1] & 255) == 0x27
                && handlers.stream().allMatch(h -> (words[h.target()] & 255) == 0x0d)
                && (handlers.size() == 1 && handlers.getFirst().target() > end
                || nodes.containsKey(end - 1) && (words[end - 1] & 255) == 0x27);
    }

    // 卫语句的抛出尾块位于处理器之后, 但不能被保护区捕获. 正常返回同样留在区间外.
    private void guardedRethrow(DexTypedRegisters slots, DexCode.Handler region) {
        int pc = 0;
        while (pc < region.start() && !DexCondition.supports(words[pc] & 255)) {
            var current = nodes.get(pc);
            require(current != null && current.next().equals(List.of(pc + current.width())));
            pc += current.width();
        }
        require(pc < region.start() && !region.type().contains("$") && code.exceptions().contains(region.type())
                && ssa.declaresCatch(region.start(), region.type()));
        var test = DexCondition.read(words, pc, code.registers()).orElseThrow(IllegalArgumentException::new);
        require(test.target() > region.target() + 1 && test.target() < words.length
                && nodes.containsKey(test.target() - 1) && (words[test.target() - 1] & 255) == 0x27);
        out.append(0, pc, slots, false, 0);
        out.mark(pc, false);
        out.write("    if (" + DexPureChoice.predicate(slots, test, false) + ") {");
        path(test.target(), words.length, slots.copy(), 1);
        out.write("    }");
        out.append(pc + nodes.get(pc).width(), region.start(), slots, false, 0);
        var exceptional = exceptionalEntry(slots, region);
        out.write("    try {");
        out.append(region.start(), region.end(), slots, false, 1);
        capture(region, test.target(), exceptional);
        out.write("    }");
        int last = region.target() - 1;
        require(words[last] == 0x0e && (last == region.end() || last == region.end() + 1 && words[last - 1] == 0));
        if (last > region.end()) {
            out.mark(last - 1, true);
        }
        out.mark(last, false);
        out.write("    return;");
    }

    // 处理器只能沿用保护区入口处未被覆盖的完整定义, 不能读到失败的调用结果或半初始化对象.
    void emit(DexTypedRegisters slots, String result) {
        var handlers = code.handlers();
        var region = handlers.getFirst();
        if (handlers.size() == 1 && region.target() > region.end()) {
            require(result.equals("V"));
            guardedRethrow(slots, region);
            return;
        }
        require(handlers.stream().noneMatch(h -> h.type().contains("$")));
        DexCatchArms.checkTyped(handlers);
        out.append(0, region.start(), slots, false, 0);
        var targets = new TreeSet<Integer>();
        for (var handler : handlers) {
            require(handler.start() == region.start() && handler.end() == region.end()
                    && targets.add(handler.target()));
        }
        require(targets.first() == region.end());
        targets.add(words.length);
        var exceptional = exceptionalEntry(slots, region);
        out.write("    try {");
        path(region.start(), region.end(), slots, 1);
        for (var handler : handlers) {
            capture(handler, targets.higher(handler.target()), exceptional);
        }
        out.write("    }");
    }

    // 宽值的任一半被覆盖, 原来的完整定义都不再能作为所有异常边的共同输入.
    private DexTypedRegisters exceptionalEntry(DexTypedRegisters slots, DexCode.Handler region) {
        var exceptional = slots.copy();
        ssa.overwritten(region.start(), region.end()).stream().forEach(exceptional::invalidate);
        return exceptional;
    }

    // 每个捕获变量只在当前臂有效, 不与其他处理器共享可变的槽表.
    private void capture(DexCode.Handler handler, int end, DexTypedRegisters exceptional) {
        int target = handler.target();
        var caught = exceptional.copy();
        caught.put(Short.toUnsignedInt(words[target]) >>> 8, "L" + handler.type() + ";", "caught");
        out.mark(target, true);
        out.write("    } catch (" + DexTypes.sourceName(handler.type()) + " caught) {");
        path(target + 1, end, caught, 1);
    }

    // 跳转臂必须在自身区间内终止, 否则不能将顺序臂提升到 if 之后. 不复制共享尾部.
    private void path(int start, int end, DexTypedRegisters slots, int depth) {
        require(depth <= 16);
        int pc = start;
        while (pc < end) {
            var node = nodes.get(pc);
            require(node != null && pc + node.width() <= end);
            int op = words[pc] & 255;
            if (DexCondition.supports(op)) {
                var test = DexCondition.read(words, pc, code.registers()).orElseThrow(IllegalArgumentException::new);
                require(test.target() < end);
                out.append(start, pc, slots, false, depth);
                String indent = "    ".repeat(depth + 1);
                out.mark(pc, false);
                out.write(indent + "if (" + DexPureChoice.predicate(slots, test, false) + ") {");
                path(test.target(), end, slots.copy(), depth + 1);
                out.write(indent + "}");
                end = test.target();
                start = pc + node.width();
            } else if (op == 0x27 || op >= 0x0e && op <= 0x11) {
                require(pc + 1 == end && node.next().isEmpty());
                if (op == 0x27) {
                    out.append(start, pc, slots, false, depth);
                    int slot = Short.toUnsignedInt(words[pc]) >>> 8;
                    String type = slots.descriptor(slot);
                    require(ssa.acceptsType(type, "Ljava/lang/Throwable;")
                            && (ssa.acceptsType(type, "Ljava/lang/RuntimeException;")
                            || ssa.acceptsType(type, "Ljava/lang/Error;")
                            || code.exceptions().stream().anyMatch(t -> type.equals("L" + t + ";"))));
                    out.mark(pc, false);
                    out.write("    ".repeat(depth + 1) + "throw " + slots.read(slot, type) + ";");
                } else {
                    out.append(start, end, slots, true, depth);
                }
                return;
            } else {
                require(node.next().size() == 1 && node.next().getFirst() == pc + node.width());
            }
            pc += node.width();
        }
        throw new IllegalArgumentException();
    }
}
