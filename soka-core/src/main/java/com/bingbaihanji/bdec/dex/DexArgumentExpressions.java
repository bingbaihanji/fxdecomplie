package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntUnaryOperator;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 分配后求值的单槽实参. 按原型消费临时值, 逐项证明 Java 求值次序与指令次序相同. */
final class DexArgumentExpressions {
    private final DexCode code;
    private final short[] words;
    private final DexTypedSsa ssa;
    private final DexWorkspace workspace;
    private final String owner;
    private final DexTypedRegisters slots;
    private final int receiver;
    private final Map<Integer, Trace> pending = new HashMap<>();
    private final List<Integer> effects = new ArrayList<>();
    private final List<Integer> folded = new ArrayList<>();

    // 运行时先求子表达式, 源码行却先出现外层调用. 两种顺序不能混用.
    private static final class Trace {
        final List<Integer> order = new ArrayList<>();
        final List<Integer> rows = new ArrayList<>();

        void append(Trace child) {
            if (child != null) {
                order.addAll(child.order);
                rows.addAll(child.rows);
            }
        }
    }

    DexArgumentExpressions(DexCode code, short[] words, DexTypedSsa ssa, DexWorkspace workspace, String owner,
                           DexTypedRegisters slots, int receiver) {
        this.code = code;
        this.words = words;
        this.ssa = ssa;
        this.workspace = workspace;
        this.owner = owner;
        this.slots = slots;
        this.receiver = receiver;
        slots.invalidate(receiver);
    }

    // 不跨越保护区边界, 不接受异常出口可见的中间值. 限制单次折叠规模以约束嵌套字符串的开销.
    int read(int start, int pc, int end, IntUnaryOperator constant) {
        require(pc < end);
        int first = words[pc] & 255;
        if (first == 0x1c || first == 0x71 || first == 0x77) {
            var value = DexReferenceArgument.read(code, words, pc, end, ssa, workspace, owner, slots);
            reference(pc, value.dest(), value.type(), value.source());
            pc += value.width();
        } else if (DexInvokeDecoder.isSuper(first)) {
            pc = superResult(pc, end);
        } else if (first == 0x62) {
            pc = references(pc, end);
        }
        while (pc < end) {
            require(pc - start <= 128);
            int word = Short.toUnsignedInt(words[pc]);
            int op = word & 255;
            if (op == 0x70 || op == 0x76) {
                require(pc + 3 <= end);
                for (var handler : code.handlers()) {
                    if (handler.end() > start && handler.start() <= pc) {
                        require(handler.start() <= start && handler.end() >= pc + 3);
                        require(!ssa.liveness().intersects(handler.target(), ssa.overwritten(start, pc)));
                    }
                }
                return pc;
            }
            if (op == 0x6e || op == 0x74) {
                require(pc + 4 <= end && (words[pc + 3] & 255) == 0x0a);
                invoke(pc, op, Short.toUnsignedInt(words[pc + 3]) >>> 8);
                pc += 4;
            } else if (op == 0x52 || op == 0x54) {
                require(pc + 2 <= end);
                field(pc, word);
                pc += 2;
            } else if (op >= 0x12 && op <= 0x15) {
                writable(op == 0x12 ? word >>> 8 & 15 : word >>> 8);
                folded.add(pc);
                pc += constant.applyAsInt(pc);
            } else if (op == 1 || op == 2 || op == 7) {
                pc += move(pc, word, end);
            } else {
                require(op == 0xa8 || op == 0xc8);
                var math = DexNumeric.read(words, pc, code.registers());
                String expression = math.expression(slots);
                var trace = new Trace();
                consume(trace, math.left());
                consume(trace, math.right());
                writable(math.dest());
                slots.put(math.dest(), math.result(), "(" + expression + ")");
                pending.put(math.dest(), trace);
                folded.add(pc);
                pc += math.width();
            }
        }
        throw new IllegalArgumentException();
    }

    // 每个版本消费一次后立即撤销, 同槽写回产生全新的版本.
    private void consume(Trace parent, int slot) {
        var child = pending.remove(slot);
        if (child != null) {
            parent.append(child);
            slots.invalidate(slot);
        } else {
            slots.descriptor(slot);
        }
    }

    // 未消费的结果和未初始化的分配槽都不能被覆盖.
    private void writable(int slot) {
        require(slot != receiver && !pending.containsKey(slot));
    }

    // D8 为 range 调用将单槽值搬到高寄存器. 延迟表达式只能转移, 不得保留可再次读取的副本.
    private int move(int pc, int word, int end) {
        boolean extended = (word & 255) == 2;
        int width = extended ? 2 : 1;
        require(pc + width <= end);
        int dest = extended ? word >>> 8 : word >>> 8 & 15;
        int source = extended ? Short.toUnsignedInt(words[pc + 1]) : word >>> 12;
        writable(dest);
        var trace = pending.remove(source);
        if (trace != null) {
            require(extended && !ssa.liveness().isLive(pc + width, source));
        }
        slots.move(words, pc);
        if (trace != null) {
            slots.invalidate(source);
            pending.put(dest, trace);
        }
        folded.add(pc);
        return width;
    }

    // 只接受经过父类分派核验的无参引用调用. 结果必须紧邻并直接用于本次构造.
    private int superResult(int pc, int end) {
        require(pc + 7 <= end && (words[pc + 3] & 255) == 0x0c);
        int next = words[pc + 4] & 255;
        require(next == 0x70 || next == 0x76);
        DexConstructorPairs.checkPadding(words, pc);
        var call = ssa.call(pc);
        require(call.arguments().isEmpty() && DexTypedRegisters.kind(call.result()) == 2
                && ssa.sourceType(pc) == null && slots.read(call.receiver(), "L" + owner + ";").equals("this"));
        workspace.verifySuperCall(call.method(), owner);
        int dest = Short.toUnsignedInt(words[pc + 3]) >>> 8;
        record(pc, dest, call.result(), "super." + call.method().name() + "()", new Trace(), 0);
        return pc + 4;
    }

    // 链式读取先求接收者. 已内联的每个接收者独占源码行, 同槽写回先消费旧版本.
    private String target(int slot, String descriptor, Trace trace) {
        require(slots.generic(slot).isEmpty());
        String value = slots.read(slot, descriptor);
        if (!pending.containsKey(slot)) {
            return value + ".";
        }
        consume(trace, slot);
        return value + "\n        .";
    }

    // 源码中方法名位于接收者之后和实参之前, 实际调用却在所有实参求值之后.
    private void invoke(int pc, int op, int dest) {
        DexConstructorPairs.checkPadding(words, pc);
        var call = ssa.call(pc);
        var method = call.method();
        require(DexInvokeDecoder.validTarget(method, owner, false, false) && ssa.sourceType(pc) == null
                && (call.result().equals("I") || call.result().equals("F")));
        workspace.verifyCall(method, owner, op, code, pc);
        var trace = new Trace();
        String target = target(call.receiver(), call.receiverType(), trace);
        int row = trace.rows.size();
        var args = new ArrayList<String>();
        for (var arg : call.arguments()) {
            require(arg.type().equals("I") || arg.type().equals("F"));
            String argument = workspace.argument(slots, arg.slot(), arg.type(), owner);
            args.add(argument.replace("\n", "\n    "));
            consume(trace, arg.slot());
        }
        record(pc, dest, call.result(), target + method.name() + "(" + String.join(", ", args) + ")", trace, row);
    }

    // 字段引用按真实声明核验, 不能用对象读取指令读取整数或用擦除值替代泛型.
    private void field(int pc, int word) {
        int index = Short.toUnsignedInt(words[pc + 1]);
        var field = code.fields().get(index);
        String declaring = owner;
        if (field == null) {
            var ref = code.fieldRefs().get(index);
            field = workspace.field(ref, owner);
            declaring = ref.owner();
        }
        require(!field.isStatic() && DexTypes.validName(field.name()) && field.sourceType().isEmpty()
                && DexCaptureLayout.iget(field.descriptor()) == (word & 255));
        var trace = new Trace();
        String target = target(word >>> 12, "L" + declaring + ";", trace);
        record(pc, word >>> 8 & 15, field.descriptor(), target + field.name(), trace, trace.rows.size());
    }

    // 只允许一条静态引用和可选的消息字面量, 不与数值链或工厂调用混合.
    private int references(int pc, int end) {
        var access = ssa.staticAccess(pc);
        require(access != null && !access.store() && !access.local() && access.field().isFinal()
                && !access.field().isVolatile() && access.field().sourceType().isEmpty());
        reference(pc, access.slot(), access.field().descriptor(), access.qualifier() + "." + access.field().name());
        pc += 2;
        if (pc + 2 <= end && (words[pc] & 255) == 0x1a) {
            String literal = DexTypes.quote(code.strings().get(Short.toUnsignedInt(words[pc + 1])));
            reference(pc, Short.toUnsignedInt(words[pc]) >>> 8, "Ljava/lang/String;", literal);
            pc += 2;
        }
        require(pc + 3 <= end && ((words[pc] & 255) == 0x70 || (words[pc] & 255) == 0x76));
        return pc;
    }

    // 静态引用读取可能触发类初始化. 与字符串一起按真实先后顺序各消费一次.
    private void reference(int pc, int dest, String type, String expression) {
        require(type.startsWith("L"));
        record(pc, dest, type, expression, new Trace(), 0);
    }

    // 每个可观察动作在求值序列和源码行序列中各出现一次.
    private void record(int pc, int dest, String type, String expression, Trace trace, int row) {
        writable(dest);
        trace.order.add(pc);
        trace.rows.add(row, pc);
        pending.put(dest, trace);
        effects.add(pc);
        slots.put(dest, type, row == 0 ? "\n        " + expression : expression);
    }

    // 无保护区的纯数值字段沿用原有逗号间距, 复合表达式在换行前不额外补空格.
    boolean multiline() {
        return !code.handlers().isEmpty() || effects.stream().anyMatch(pc -> (words[pc] & 255) != 0x52);
    }

    // 先保留末端表达式供构造器输出. 全部参数生成后才撤销临时槽.
    void finish(int init, DexTypedCall call, Map<Integer, Integer> lines, Set<Integer> structural, int line) {
        var result = new Trace();
        for (var arg : call.arguments()) {
            if (pending.containsKey(arg.slot())) {
                require(!ssa.liveness().isLive(init + 3, arg.slot())
                        && slots.descriptor(arg.slot()).equals(arg.type()));
            }
            consume(result, arg.slot());
        }
        require(pending.isEmpty() && result.order.equals(effects));
        for (int pc : folded) {
            lines.put(pc, line);
            structural.add(pc);
        }
        for (int pc : result.rows) {
            lines.put(pc, ++line);
            int op = words[pc] & 255;
            if (DexEffects.of(op).invocation()) {
                lines.put(pc + 3, line);
            }
        }
    }
}
