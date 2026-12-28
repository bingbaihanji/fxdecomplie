package com.bingbaihanji.bdec.dex;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 单一受保护区间的类型化调用. 每条异常边使用调用前的槽定义, 不传播未完成的 move-result. */
final class DexTypedTry {
    private final short[] words;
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
    DexTypedTry(DexCode code, String result, DexTypedMethod method, String header, DexExceptionGraph graph) {
        this.method = method;
        this.result = result;
        words = code.units();
        handlers = code.handlers();
        source = new StringBuilder(header);
        var first = handlers.getFirst();
        require(handlers.size() <= 16 && handlers.stream().allMatch(h -> h.type() != null
                && h.start() == first.start() && h.end() == first.end() && h.target() >= h.end()));
        for (var node : graph.nodes()) {
            indexes.put(node.pc(), indexes.size());
            nodes.put(node.pc(), node);
        }
        require(nodes.values().stream().anyMatch(node -> !node.handlers().isEmpty()));
        DexCatchArms.checkTyped(handlers);
    }

    // 所有分支必须终止或汇合, 并且每条原始指令恰有一个来源位置.
    DexFrontend.Preview emit(DexTypedRegisters slots) {
        var region = handlers.getFirst();
        append(0, region.start(), slots, false, 0);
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
        require(nodes.keySet().equals(lines.keySet()));
        var protections = handlers.stream().map(h -> new DexFrontend.Protection(indexes.get(h.start()),
                indexes.get(h.end()), indexes.get(h.target()), h.type())).toList();
        return new DexFrontend.Preview(source.append("}\n").toString(), lines, structural, protections);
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
        var part = method.segment(start, end, result, slots, returning);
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
