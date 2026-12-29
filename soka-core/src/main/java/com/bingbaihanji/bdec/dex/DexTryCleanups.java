package com.bingbaihanji.bdec.dex;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 按异常表顺序核验互不嵌套的 finally. 尾部处理器的物理顺序不代表保护区顺序. */
final class DexTryCleanups {
    private final DexCode code;
    private final DexTypedSsa ssa;
    private final Map<Integer, Integer> indexes;
    private final short[] words;
    private final int returning;
    private final Map<Integer, Integer> rethrows;

    // 计划与核验过的同一份指令图绑定, 避免发射时切换方法或再次读取指令数组.
    DexTryCleanups(DexCode code, DexTypedSsa ssa, Map<Integer, Integer> indexes, Map<Integer, DexExceptionGraph.Node> nodes) {
        this.code = code;
        this.ssa = ssa;
        this.indexes = indexes;
        words = code.units();
        var targets = code.handlers().stream().map(DexCode.Handler::target).sorted().toList();
        returning = targets.getFirst() - 1;
        require(nodes.containsKey(returning) && DexLoopCatch.isReturn(words[returning] & 255));
        var rethrows = new HashMap<Integer, Integer>();
        int limit = words.length;
        for (int target : targets.reversed()) {
            int tail = limit - 1;
            require(tail >= target + 4 && nodes.containsKey(tail) && (words[target] & 255) == 0x0d
                    && (words[tail] & 255) == 0x27 && words[tail] >>> 8 == words[target] >>> 8);
            rethrows.put(target, tail);
            limit = target;
        }
        this.rethrows = Map.copyOf(rethrows);
        verifyCopies(nodes);
    }

    // 每个独立处理器必须完整占用 move-exception, 一组清理调用及原槽重抛.
    private void verifyCopies(Map<Integer, DexExceptionGraph.Node> nodes) {
        int next = returning;
        for (var region : code.handlers().reversed()) {
            int handler = region.target();
            int length = rethrows.get(handler) - handler - 1;
            require(length % 3 == 0 && region.end() + length <= next);
            // 保护正文只允许顺序执行, 每个区间必须有实际异常边且没有其他分派.
            boolean covered = false;
            for (int pc = region.start(); pc < region.end();) {
                var node = nodes.get(pc);
                pc += node.width();
                require(node.next().equals(List.of(pc)));
                if (!node.handlers().isEmpty()) {
                    require(node.handlers().equals(List.of(region)));
                    covered = true;
                }
            }
            require(covered);
            for (int offset = 0; offset < length; offset += 3) {
                int pc = region.end() + offset;
                int copy = handler + 1 + offset;
                int op = words[pc] & 255;
                require(DexInvokeDecoder.typedWidth(op) == 3 && op == (words[copy] & 255)
                        && words[pc + 1] == words[copy + 1] && ssa.call(pc).equals(ssa.call(copy))
                        && ssa.call(pc).result().equals("V") && nodes.get(pc).handlers().isEmpty()
                        && nodes.get(copy).handlers().isEmpty());
            }
            next = region.start();
        }
    }

    // 清理后还有普通正文时, 不能把后继的副作用或异常移入保护区.
    void emit(DexTryOutput out, DexTypedRegisters slots) {
        int start = 0;
        for (var region : code.handlers()) {
            outside(out, slots, start, region.start());
            int handler = region.target();
            int rethrow = rethrows.get(handler);
            start = region.end() + rethrow - handler - 1;
            // 两份清理只可读取所有异常点和正常出口均保持的入口定义, 含宽值高槽.
            var cleanup = slots.copy();
            ssa.overwritten(region.start(), region.end()).stream().forEach(cleanup::invalidate);
            cleanup.invalidate(Short.toUnsignedInt(words[handler]) >>> 8);
            var body = slots.copy();
            out.write("    try {");
            out.append(region.start(), region.end(), body, false, 1);
            if (start == returning) {
                out.append(start, start + 1, body, true, 1);
            } else {
                // 保护区内声明的局部值不能逃逸到后继作用域.
                slots.retain(body);
            }
            out.mark(handler, true);
            out.mark(rethrow, true);
            out.write("    } finally {");
            for (int pc = region.end(); pc < start; pc += 3) {
                out.mark(handler + 1 + pc - region.end(), true);
                out.append(pc, pc + 3, cleanup, false, 1);
                out.infer(pc);
            }
            out.write("    }");
        }
        if (start < returning) {
            outside(out, slots, start, returning);
            out.append(returning, returning + 1, slots, true, 0);
        }
    }

    // 仅恢复完全落在保护区外的平坦前向分支. 两臂都由直线解码器完整消费.
    private void outside(DexTryOutput out, DexTypedRegisters slots, int start, int end) {
        var nodes = ssa.graph().nodes();
        while (start < end) {
            int pc = start;
            while (pc < end) {
                var node = nodes.get(indexes.get(pc));
                if (node.next().size() == 2) {
                    break;
                }
                pc += node.width();
                require(pc <= end && node.next().equals(List.of(pc)));
            }
            out.append(start, pc, slots, false, 0);
            if (pc == end) {
                return;
            }
            var test = DexCondition.read(words, pc, code.registers()).orElseThrow(IllegalArgumentException::new);
            int after = test.target();
            require(pc + 2 < after && after <= end);
            var tail = nodes.get(indexes.get(after) - 1);
            int op = words[tail.pc()] & 255;
            if (op >= 0x28 && op <= 0x2a) {
                int merge = tail.next().getFirst();
                require(after < merge && merge <= end);
                out.forwardChoice(ssa, pc, test, tail.pc(), merge, slots, 0);
                start = merge;
            } else {
                out.mark(pc, false);
                out.write("    if (" + DexPureChoice.predicate(slots, test, true) + ") {");
                var branch = slots.copy();
                out.append(pc + 2, after, branch, false, 1);
                slots.retain(branch);
                out.write("    }");
                start = after;
            }
        }
    }
}
