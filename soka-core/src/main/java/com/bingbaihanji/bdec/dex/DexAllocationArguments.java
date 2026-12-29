package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntUnaryOperator;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 在同一直线片段内规划构造实参, 共享当前寄存器和行表, 不发射前置语句. */
record DexAllocationArguments(DexCode code, short[] words, DexTypedSsa ssa, DexWorkspace workspace,
                              String owner, DexTypedRegisters slots, Map<Integer, Integer> lines,
                              Set<Integer> structural, int line, Set<Integer> provenReads) {
    /** 仅向发射器交付核准的构造调用和已脱离临时槽的源码实参. */
    record Plan(int invoke, DexTypedCall call, List<String> values, boolean bridge, boolean multiline) {
        // 只有有序表达式路径把换行放在每个子表达式之前, 其他路径保留原有空格.
        String joined() {
            String arguments = String.join(", ", values);
            return multiline ? arguments.replace(", \n", ",\n") : arguments;
        }
    }

    // 常量前缀之后的各类表达式互斥, 各自在撤销临时槽之前完成实参读取和定位.
    Plan read(int pc, int start, int end, int receiver, String target, boolean constructor, IntUnaryOperator constant) {
        int at = constants(start, end, receiver, constant);
        require(at < end);
        int op = words[at] & 255;
        boolean factory = DexReferenceArgument.factoryWithField(words, at, end);
        Plan plan;
        int field = DexPackedArguments.referenceAfterNumbers(words, at, end);
        if (field >= 0 && (field != at || code.handlers().isEmpty())) {
            require(!constructor && !workspace.inCallback() && code.handlers().isEmpty()
                    && !DexWorkspace.anonymousCandidate(target, owner));
            var packed = DexPackedArguments.read(code, ssa, slots, at, field, end, receiver, constant);
            var call = init(pc, packed.init(), end, receiver, target);
            packed.locate(call, lines, structural, line);
            plan = arguments(packed.init(), call, false, true, packed.access().slot());
            packed.written().stream().forEach(slots::invalidate);
        } else if (DexNumeric.width(op) != 0 || DexEffects.of(op) == DexEffects.INVOKE_STATIC && !factory) {
            require(!DexWorkspace.anonymousCandidate(target, owner));
            var chain = DexConstructorArgument.read(code, ssa, workspace, owner, slots, at, end, receiver);
            var call = init(pc, chain.init(), end, receiver, target);
            require(!DexConstructorBridge.hasMarker(call.method().descriptor()) && chain.consumedOnceBy(call));
            locate(chain);
            int split = chain.callPc() < 0 ? -1 : chain.slot();
            plan = arguments(chain.init(), call, false, false, split);
            slots.invalidate(chain.slot());
        } else if (workspace.inCallback() && op == 0x54) {
            require(!constructor && !DexWorkspace.anonymousCandidate(target, owner) && at == start);
            var captured = new DexCapturedArguments(code, words, ssa, workspace, owner, slots, receiver);
            int invoke = captured.read(at, end, constant, lines, line);
            var call = init(pc, invoke, end, receiver, target);
            require(!DexConstructorBridge.hasMarker(call.method().descriptor()));
            plan = arguments(invoke, call, false, true, -1);
            call.arguments().forEach(arg -> slots.invalidate(arg.slot()));
        } else if (op == 0x1c || factory
                || op == 0x6e || op == 0x74 || DexInvokeDecoder.isSuper(op)
                || op == 0x52 || op == 0x54 || op == 0x62) {
            require(!workspace.inCallback() && !DexWorkspace.anonymousCandidate(target, owner));
            if (constructor) {
                var reads = DexConstructorFields.read(code, ssa, owner, slots, at, end, receiver, provenReads);
                var call = init(pc, reads.init(), end, receiver, target);
                require(!DexConstructorBridge.hasMarker(call.method().descriptor()));
                reads.locate(call, lines, structural, line);
                plan = arguments(reads.init(), call, false, true, -1);
                reads.discard(slots);
            } else {
                var expressions = new DexArgumentExpressions(code, words, ssa, workspace, owner, slots, receiver);
                int invoke = expressions.read(pc, at, end, constant);
                var call = init(pc, invoke, end, receiver, target);
                plan = direct(invoke, call, expressions.multiline());
                require(!plan.bridge());
                expressions.finish(invoke, call, lines, structural, line);
            }
        } else {
            plan = direct(at, init(pc, at, end, receiver, target), false);
        }
        structural.add(pc);
        lines.put(plan.invoke(), line);
        return plan;
    }

    // 只折叠无副作用的数值定义, 宽值的高位也不能覆盖未初始化对象.
    private int constants(int at, int end, int receiver, IntUnaryOperator constant) {
        while (at < end) {
            int op = words[at] & 255;
            if (op < 0x12 || op > 0x19) {
                break;
            }
            int dest = Short.toUnsignedInt(words[at]) >>> 8;
            if (op == 0x12) {
                dest &= 15;
            }
            require(dest != receiver && (op < 0x16 || dest + 1 != receiver));
            lines.put(at, line);
            structural.add(at);
            at += constant.applyAsInt(at);
        }
        // 字符串字面量必须紧邻对应的单参数构造器, 不将求值提前到 new 之前.
        if (at < end && (words[at] & 255) == 0x1a) {
            int dest = Short.toUnsignedInt(words[at]) >>> 8;
            require(dest != receiver && at + 5 <= end);
            var call = ssa.call(at + 2);
            require(call.method().descriptor().equals("(Ljava/lang/String;)V")
                    && call.arguments().getFirst().slot() == dest);
            String literal = DexTypes.quote(code.strings().get(Short.toUnsignedInt(words[at + 1])));
            slots.put(dest, "Ljava/lang/String;", literal);
            lines.put(at, line);
            structural.add(at);
            at += 2;
        }
        return at;
    }

    // 所有路径都必须在当前片段内直接初始化原分配槽, 中间不得有其他入口.
    private DexTypedCall init(int pc, int invoke, int end, int receiver, String target) {
        require(invoke + 3 <= end);
        ssa.verifySingleEntry(pc, invoke);
        int op = words[invoke] & 255;
        var call = ssa.call(invoke);
        require((op == 0x70 || op == 0x76) && call.method().owner().equals(target)
                && call.method().name().equals("<init>"));
        require(call.receiver() == receiver && call.result().equals("V"));
        return call;
    }

    // 桥接标记必须为已核准的空引用, 不占用源码实参位置.
    private Plan direct(int invoke, DexTypedCall call, boolean multiline) {
        boolean bridge = DexConstructorBridge.hasMarker(call.method().descriptor());
        if (bridge) {
            int marker = call.arguments().getLast().slot();
            require(marker != call.receiver());
            ssa.verifyNullMarker(invoke, marker, words);
            workspace.verifyBridge(call.method(), owner, code, invoke);
        }
        return arguments(invoke, call, bridge, multiline, -1);
    }

    // 按原型顺序读取每个完整参数, 禁止使用分配槽中的旧值或与其重叠的宽值.
    private Plan arguments(int invoke, DexTypedCall call, boolean bridge, boolean multiline, int split) {
        int count = call.arguments().size() - (bridge ? 1 : 0);
        var values = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) {
            var arg = call.arguments().get(i);
            require(call.receiver() < arg.slot() || call.receiver() >= arg.slot() + DexTypedRegisters.width(arg.type()));
            String value = workspace.argument(slots, arg.slot(), arg.type());
            values.add(arg.slot() == split ? "\n        " + value : value);
        }
        return new Plan(invoke, call, List.copyOf(values), bridge, multiline);
    }

    // 数值链中的调用与紧邻结果共享精确行, 构造调用仍锚定 new 所在行.
    private void locate(DexConstructorArgument chain) {
        int argumentLine = chain.callPc() < 0 ? line : line + 1;
        for (int arithmetic : chain.arithmetic()) {
            structural.add(arithmetic);
            lines.put(arithmetic, argumentLine);
        }
        if (chain.callPc() >= 0) {
            lines.put(chain.callPc(), argumentLine);
            lines.put(chain.callPc() + 3, argumentLine);
        }
    }
}
