package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntUnaryOperator;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 回调中的引用实参链. 每次调用必须消费上一结果和本段全部字面量, 不合并并列的副作用. */
record DexCapturedArguments(DexCode code, short[] words, DexTypedSsa ssa, DexWorkspace workspace,
                            String owner, DexTypedRegisters slots, int receiver) {
    /** 定义地址用于验证实际到达版本, 源码行按从外到内的书写次序保留. */
    private record Value(int definition, List<Integer> rows) {}

    // 只在无保护区的直线片段内处理. 每层只允许字符串字面量和已定型的 null 参与参数重排.
    int read(int start, int end, IntUnaryOperator constant, Map<Integer, Integer> lines, int line) {
        require(code.handlers().isEmpty() && start + 2 <= end);
        slots.invalidate(receiver);
        var pending = new HashMap<Integer, Value>();
        int captured = capture(start);
        pending.put(captured, new Value(start, List.of(start)));
        int pc = start + 2;
        while (pc < end && pc - start <= 128) {
            int word = Short.toUnsignedInt(words[pc]);
            int op = word & 255;
            if (pc == start + 2) {
                require(op == 0x6e || op == 0x74);
            } else if (op == 0x1a || op == 0x12) {
                pc = literal(pc, end, word, pending, constant);
                continue;
            }
            require(pc + 3 <= end);
            DexConstructorPairs.checkPadding(words, pc);
            var call = ssa.call(pc);
            var rows = new ArrayList<Integer>();
            if (op == 0x70 || op == 0x76) {
                require(pc > start + 2 && call.receiver() == receiver);
                arguments(pc, call, pending, rows, true);
                for (int row : rows) {
                    lines.put(row, ++line);
                    if (DexInvokeDecoder.typedWidth(words[row] & 255) == 3) {
                        lines.put(row + 3, line);
                    }
                }
                return pc;
            }
            require(pc + 4 <= end && (words[pc + 3] & 255) == 0x0c && call.result().startsWith("L")
                    && ssa.sourceType(pc) == null);
            boolean stat = op == 0x71 || op == 0x77;
            require(stat || pc == start + 2);
            require(DexInvokeDecoder.validTarget(call.method(), owner, stat, false));
            DexSdkCall.verify(workspace, owner, call.method(), stat);
            String target;
            if (stat) {
                target = "\n        " + workspace.type(call.receiverType(), owner) + ".";
            } else {
                require(call.receiver() == captured && call.arguments().isEmpty());
                target = consume(pc, captured, call.receiverType(), pending, rows) + "\n        .";
            }
            rows.add(pc);
            var args = arguments(pc, call, pending, rows, false);
            int dest = Short.toUnsignedInt(words[pc + 3]) >>> 8;
            require(dest != receiver);
            slots.put(dest, call.result(), target + call.method().name() + "(" + String.join(",", args) + ")");
            pending.put(dest, new Value(pc + 3, rows));
            pc += 4;
        }
        throw new IllegalArgumentException();
    }

    // 只接受常量池中存在的字符串或 SSA 已唯一确定类型的空引用, 不折叠其他引用加载.
    private int literal(int pc, int end, int word, Map<Integer, Value> pending, IntUnaryOperator constant) {
        boolean string = (word & 255) == 0x1a;
        int slot = string ? word >>> 8 : word >>> 8 & 15;
        require(slot != receiver && pending.putIfAbsent(slot, new Value(pc, List.of(pc))) == null);
        if (string) {
            require(pc + 2 <= end);
            var literal = code.strings().get(Short.toUnsignedInt(words[pc + 1]));
            require(literal != null);
            slots.put(slot, "Ljava/lang/String;", "\n        " + DexTypes.quote(literal));
            return pc + 2;
        }
        require(word >>> 12 == 0 && ssa.constantType(pc).startsWith("L") && !ssa.sharedNull(pc));
        require(constant.applyAsInt(pc) == 1);
        var type = slots.descriptor(slot);
        slots.put(slot, type, "\n        " + slots.read(slot, type));
        return pc + 1;
    }

    // 捕获必须来自创建点的不可变绑定, 且读取的确是回调原始 this 而非同类型形参.
    private int capture(int pc) {
        int index = Short.toUnsignedInt(words[pc + 1]);
        var ref = code.fieldRefs().get(index);
        int self = code.registers() - code.inputs();
        int source = Short.toUnsignedInt(words[pc]) >>> 12;
        int dest = words[pc] >>> 8 & 15;
        require(!code.fields().containsKey(index) && ref != null && ref.owner().equals(owner)
                && ref.descriptor().startsWith("L") && dest != receiver && workspace.capturedType(ref).isEmpty()
                && ssa.joins().origins(pc, source).equals(Set.of(-1 - self))
                && slots.read(source, "L" + owner + ";").equals("this"));
        String value = workspace.captured(ref);
        require(value != null && !value.isEmpty());
        slots.put(dest, ref.descriptor(), "\n        " + value);
        return dest;
    }

    // 每次调用都要用完当前所有版本. 构造器的最终参数留给统一发射路径, 其余槽立即失效.
    private List<String> arguments(int pc, DexTypedCall call, Map<Integer, Value> pending, List<Integer> rows,
                                   boolean init) {
        var args = new ArrayList<String>();
        for (var arg : call.arguments()) {
            String value = consume(pc, arg.slot(), arg.type(), pending, rows);
            if (!init) {
                args.add(value.replace("\n", "\n    "));
            }
        }
        require(pending.isEmpty());
        return args;
    }

    // 不允许重复使用或跨调用保留临时定义. 同槽写回必须先消费旧值.
    private String consume(int pc, int slot, String type, Map<Integer, Value> pending, List<Integer> rows) {
        var value = pending.remove(slot);
        require(value != null && ssa.joins().origins(pc, slot).equals(Set.of(value.definition()))
                && !ssa.liveness().isLive(pc + 3, slot));
        rows.addAll(value.rows());
        String expression = slots.read(slot, type);
        if ((words[pc] & 255) != 0x70 && (words[pc] & 255) != 0x76) {
            slots.invalidate(slot);
        }
        return expression;
    }
}
