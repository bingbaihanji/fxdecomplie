package com.bingbaihanji.bdec.dex;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 恢复条件检查绕过保护区, 正常路径共享字段清理, 异常路径清理后原样重抛的控制流. */
record DexGuardedCleanup(DexCode code, DexTypedSsa ssa, DexTypedMethod method,
                         Map<Integer, DexExceptionGraph.Node> nodes) {
    // 保留两份写入和两组精确地址, 不把保护区外可能抛异常的检查提升到 try 内.
    DexFrontend.Preview emit(DexTypedRegisters slots, String header, List<DexFrontend.Protection> protections) {
        var region = code.handlers().getFirst();
        var jump = nodes.get(region.end());
        require(code.handlers().size() == 1 && region.type() == null && jump != null && jump.next().size() == 1
                && jump.pc() + jump.width() == region.target());
        int join = jump.next().getFirst();
        int handler = region.target();
        int rethrow = join - 1;
        verifyCopies(handler, rethrow, join);

        var out = new DexLoopOutput(header, Set.of());
        int first = firstGuard(region.start());
        out.append(method.segment(0, first, "V", slots, false));
        // 只有在所有跳出点和异常前状态都可用的值才能用来清理. 不以寄存器号相等代替版本证明.
        var cleanup = slots.copy();
        ssa.overwritten(first, handler).stream().forEach(cleanup::invalidate);
        cleanup.invalidate(Short.toUnsignedInt(code.units()[handler]) >>> 8);
        guards(out, slots, first, region.start(), join);
        out.open("try {");
        int depth = out.depth();
        guards(out, slots, region.start(), region.end(), join);
        out.mark(jump.pc(), true);
        while (out.depth() > depth) {
            out.close();
        }
        out.mark(handler, false);
        out.nextArm("catch (java.lang.Throwable caught)");
        out.append(method.segment(handler + 1, rethrow, "V", cleanup.copy(), false));
        out.mark(rethrow, false);
        out.line("throw caught;");
        while (out.depth() > 1) {
            out.close();
        }
        out.append(method.segment(join, code.units().length, "V", cleanup, true));
        return out.finish(nodes.keySet(), protections);
    }

    // 两个出口逐条核对实例写入种类, 接收者, 值和字段索引. 静态限定名可能被异常变量遮蔽.
    private void verifyCopies(int handler, int rethrow, int join) {
        var words = code.units();
        require(nodes.containsKey(rethrow) && rethrow > handler + 1 && (words[handler] & 255) == 0x0d
                && (words[rethrow] & 255) == 0x27 && (words[handler] >>> 8) == (words[rethrow] >>> 8));
        int normal = join;
        for (int pc = handler + 1; pc < rethrow; pc += 2, normal += 2) {
            int op = words[pc] & 255;
            require(nodes.containsKey(pc) && nodes.containsKey(normal) && op >= 0x59 && op <= 0x5f
                    && words[pc] == words[normal] && words[pc + 1] == words[normal + 1]);
        }
        while (normal < words.length - 1 && words[normal] == 0) {
            normal++;
        }
        require(normal == words.length - 1 && words[normal] == 0x0e);
    }

    // 首个条件之前的定义支配所有出口. 没有外部条件时使用保护区入口.
    private int firstGuard(int end) {
        for (var node : ssa.graph().nodes()) {
            if (node.pc() >= end || node.next().size() == 2) {
                return node.pc();
            }
            require(node.next().equals(List.of(node.pc() + node.width())));
        }
        throw new IllegalArgumentException();
    }

    // 只接受同一清理目标的前向条件. 保持原始短路次序, 不把嵌套臂的临时值带到清理代码.
    private void guards(DexLoopOutput out, DexTypedRegisters slots, int start, int end, int join) {
        int segment = start;
        for (int pc = start; pc < end; ) {
            var node = nodes.get(pc);
            int next = pc + node.width();
            require(!node.next().isEmpty() && node.next().getFirst() == next && next <= end);
            if (node.next().size() != 1) {
                var test = DexCondition.read(code.units(), pc, code.registers()).orElseThrow(IllegalArgumentException::new);
                require(test.target() == join && out.depth() < 16);
                out.append(method.segment(segment, pc, "V", slots, false));
                out.mark(pc, false);
                out.open("if (" + DexPureChoice.predicate(slots, test, true) + ") {");
                segment = next;
            }
            pc = next;
        }
        out.append(method.segment(segment, end, "V", slots, false));
    }
}
