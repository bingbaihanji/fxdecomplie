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
        if (pc < end && (words[pc] & 255) == 0x62) {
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
            } else if (op == 0x52) {
                field(pc, word);
                pc += 2;
            } else if (op >= 0x12 && op <= 0x15) {
                writable(op == 0x12 ? word >>> 8 & 15 : word >>> 8);
                folded.add(pc);
                pc += constant.applyAsInt(pc);
            } else if (op == 0x02) {
                writable(word >>> 8);
                require(!pending.containsKey(Short.toUnsignedInt(words[pc + 1])));
                folded.add(pc);
                pc += slots.move(words, pc);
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

    private void writable(int slot) {
        require(slot != receiver && !pending.containsKey(slot));
    }

    private void invoke(int pc, int op, int dest) {
        var call = ssa.call(pc);
        var method = call.method();
        require(DexInvokeDecoder.validTarget(method, owner, false, false) && ssa.sourceType(pc) == null
                && slots.generic(call.receiver()).isEmpty());
        workspace.verifyCall(method, owner, op, code, pc);
        String target = slots.read(call.receiver(), call.receiverType());
        var trace = new Trace();
        var args = new ArrayList<String>();
        for (var arg : call.arguments()) {
            require(arg.type().equals("I") || arg.type().equals("F"));
            String argument = workspace.argument(slots, arg.slot(), arg.type(), owner);
            args.add(argument.replace("\n", "\n    "));
            consume(trace, arg.slot());
        }
        bind(pc, dest, call.result(), target + "." + method.name() + "(" + String.join(", ", args) + ")", trace);
    }

    private void field(int pc, int word) {
        int index = Short.toUnsignedInt(words[pc + 1]);
        var field = code.fields().get(index);
        String declaring = owner;
        if (field == null) {
            var ref = code.fieldRefs().get(index);
            field = workspace.field(ref, owner);
            declaring = ref.owner();
        }
        require(!field.isStatic() && DexTypes.validName(field.name()));
        String target = slots.read(word >>> 12, "L" + declaring + ";");
        bind(pc, word >>> 8 & 15, field.descriptor(), target + "." + field.name(), new Trace());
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
        record(pc, dest, type, expression, new Trace());
    }

    private void bind(int pc, int dest, String type, String expression, Trace trace) {
        require(type.equals("I") || type.equals("F"));
        record(pc, dest, type, expression, trace);
    }

    private void record(int pc, int dest, String type, String expression, Trace trace) {
        writable(dest);
        trace.order.add(pc);
        trace.rows.addFirst(pc);
        pending.put(dest, trace);
        effects.add(pc);
        slots.put(dest, type, "\n        " + expression);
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
            if ((words[pc] & 255) == 0x6e || (words[pc] & 255) == 0x74) {
                lines.put(pc + 3, line);
            }
        }
    }
}
