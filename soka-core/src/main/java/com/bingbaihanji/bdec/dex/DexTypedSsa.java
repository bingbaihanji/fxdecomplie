package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexTypeConstraints.Use;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 按定义而非槽号求解类型. 正常边和异常边共享同一张指令图, PHI 的每个来源都必须满足使用点. */
final class DexTypedSsa {
    private final DexExceptionGraph graph;
    private final DexWorkspace workspace;
    private final String owner;
    private int joinBudget = 65_536;
    private final Map<Integer, DexTypedCall> calls = new HashMap<>();
    private final Map<Integer, Integer> writes = new HashMap<>();
    private final Set<Integer> wideWrites = new HashSet<>();
    private final Map<Integer, Integer> moves = new HashMap<>();
    private final Map<Integer, String> types = new HashMap<>();
    private final Set<Integer> constants = new HashSet<>();
    // 只保留求解结果, 不持有求解器的工作集合.
    private final DexTypeConstraints.Result constraints;
    private final Map<Integer, DexArrayOp> arrays = new java.util.LinkedHashMap<>();
    private final Map<Integer, DexFilledArray> filled = new HashMap<>();
    private final Map<Integer, DexReferenceOp> references = new HashMap<>();
    private final Map<Integer, DexStaticAccess> statics = new HashMap<>();
    private final DexExceptionSsa reaching;
    private final Map<Integer, String> sourceTypes;
    // 循环 PHI 和死定义判定共用一个含异常边的活跃解, 不为每个直线片段重新求解.
    private final Map<Integer, BitSet> inputs;
    // 记录非顺序入口, 证明局部求值区间不被其他路径切入.
    private final BitSet entries = new BitSet();
    private final BitSet unused = new BitSet();
    private final List<Use> uses = new ArrayList<>();

    // 输入使用负编号, 与到达定义表一致. 未使用的常量不猜测引用或浮点类型.
    DexTypedSsa(DexCode code, String owner, MethodTypeDesc proto, DexWorkspace workspace) {
        this(code, owner, proto, workspace, null, null);
    }

    // 泛型输入按定义编号绑定, 不能因两者擦除相同而把不同的类型变量视为相等.
    DexTypedSsa(DexCode code, String owner, MethodTypeDesc proto, DexWorkspace workspace,
                DexGenericSignature signature, DexGenericBindings bindings) {
        this(new DexMethodAnalysis(code), owner, proto, workspace, signature, bindings, new DexDiagnostic.Progress());
    }

    DexTypedSsa(DexMethodAnalysis analysis, String owner, MethodTypeDesc proto, DexWorkspace workspace,
                DexGenericSignature signature, DexGenericBindings bindings, DexDiagnostic.Progress progress) {
        var code = analysis.code;
        this.workspace = workspace;
        this.owner = owner;
        progress.stage = DexDiagnostic.Reason.INSTRUCTION_GRAPH;
        graph = analysis.graph();
        for (var node : graph.nodes()) {
            for (int next : node.next()) {
                if (next != node.pc() + node.width()) {
                    entries.set(next);
                }
            }
        }
        code.handlers().forEach(handler -> entries.set(handler.target()));
        progress.stage = DexDiagnostic.Reason.REGISTER_TYPES;
        var parameters = new HashMap<Integer, String>();
        var wideInputs = new HashSet<Integer>();
        int slot = code.registers() - code.inputs();
        if (!Modifier.isStatic(code.accessFlags())) {
            if (signature != null) {
                // this 也有独立的输入定义, 不占用显式形参的序号.
                var variables = bindings.variables(owner);
                String arguments = variables.isEmpty() ? "" : "<" + String.join(", ", variables) + ">";
                parameters.put(-1 - slot, workspace.type("L" + owner + ";", owner) + arguments);
            }
            types.put(-1 - slot++, "L" + owner + ";");
        }
        int parameterIndex = 0;
        for (var param : proto.parameterList()) {
            String type = param.descriptorString();
            if (signature != null) {
                parameters.put(-1 - slot, signature.parameters().get(parameterIndex++));
            }
            types.put(-1 - slot, type);
            int width = DexTypedRegisters.width(type);
            if (width == 2) {
                wideInputs.add(slot);
            }
            slot += width;
        }
        require(slot == code.registers());
        short[] words = code.units();
        boolean genericConstructor = signature != null && (code.accessFlags() & DexMemberFlags.ACC_CONSTRUCTOR) != 0;
        int iterator = signature == null ? -1 : DexAnonymous.iteratorResult(code, graph, signature, owner);
        for (var node : graph.nodes()) {
            if (signature != null && iterator < 0 && !genericConstructor) {
                // 对象调用和转换在到达定义构造后另行核对源码类型.
                int op = words[node.pc()] & 255;
                require(op >= 7 && op <= 9 || op >= 0x0e && op <= 0x12 || op >= 0x28 && op <= 0x2a
                        || op == 0x62 || op == 0x54 || op == 0x38 || op == 0x39 || op == 0x0a || op == 0x0c
                        || op == 0x1f || DexInvokeDecoder.width(op) != 0);
            }
            int opcode = words[node.pc()] & 255;
            if (DexInvokeDecoder.typedWidth(opcode) != 0) {
                progress.stage = DexDiagnostic.Reason.INVOKE_REFERENCE;
            } else if (opcode >= 0x52 && opcode <= 0x6d) {
                progress.stage = DexDiagnostic.Reason.FIELD_REFERENCE;
            }
            visit(code, owner, words, node, proto.returnType().descriptorString(), workspace);
            progress.stage = DexDiagnostic.Reason.REGISTER_TYPES;
        }
        if (genericConstructor) {
            progress.stage = DexDiagnostic.Reason.GENERIC_FLOW;
            DexGenericFlow.verifyConstructor(code, graph, writes);
            progress.stage = DexDiagnostic.Reason.REGISTER_TYPES;
        }
        reaching = DexExceptionSsa.analyzeWide(graph, code.registers(), code.inputs(), writes, wideWrites, wideInputs);
        constraints = new DexTypeConstraints(reaching, moves, wideWrites, constants, types)
                .resolve(graph, words, arrays, uses, workspace, owner);
        inputs = solveLiveness(words, code.registers());
        for (var node : graph.nodes()) {
            int pc = node.pc();
            Integer dest = writes.get(pc);
            if (dest == null || node.next().size() != 1 || !DexEffects.of(words[pc] & 255).discardable()) {
                continue;
            }
            // 只消除没有任何后继读取的定义, 包括后续抛出点的异常前值.
            var live = inputs.get(node.next().getFirst());
            if (!live.get(dest) && (!wideWrites.contains(pc) || !live.get(dest + 1))) {
                unused.set(pc);
            }
        }
        progress.stage = DexDiagnostic.Reason.GENERIC_FLOW;
        sourceTypes = iterator >= 0 ? Map.of(iterator, signature.result())
                : signature == null || genericConstructor ? Map.of() : DexGenericFlow.resolve(signature, graph, reaching, words,
                parameters, calls, moves, types, bindings, code.fields());
    }

    // 不改变寄存器的擦除类型, 仅给源码局部变量提供已证明的声明.
    String sourceType(int pc) {
        return sourceTypes.get(pc);
    }

    // 只在返回上下文使用更具体的公共类型, 调用实参仍需按声明类型固定重载.
    String returnType(int pc, String fallback) {
        return constraints.joinedReturns().getOrDefault(pc, fallback);
    }

    DexExceptionGraph graph() {
        return graph;
    }

    // 区域的首条指令允许有多个前驱, 边界之后至最后一条指令只能顺序进入.
    void verifySingleEntry(int start, int last) {
        int next = entries.nextSetBit(start + 1);
        require(start <= last && (next < 0 || next > last));
    }

    DexTypedCall call(int pc) {
        var call = calls.get(pc);
        require(call != null);
        return call;
    }

    DexFilledArray filledArray(int pc) {
        return filled.get(pc);
    }

    DexReferenceOp reference(int pc) {
        return references.get(pc);
    }

    // 编码前缀中的零既可能是默认常量, 也可能是空白 final 的占位.
    boolean writesStatic(DexCode.Field field) {
        return statics.values().stream().anyMatch(access -> access.store() && access.local()
                && access.field().equals(field));
    }

    // 同步块中即使稍后恢复旧值, 中途覆盖锁槽也可能破坏异常释放路径.
    boolean writesSlot(int pc, int slot) {
        Integer dest = writes.get(pc);
        return dest != null && (dest == slot || wideWrites.contains(pc) && dest + 1 == slot);
    }

    DexStaticAccess staticAccess(int pc) {
        return statics.get(pc);
    }

    String constantType(int pc) {
        require(constants.contains(pc));
        return types.getOrDefault(pc, wideWrites.contains(pc) ? "J" : "I");
    }

    // 同一定义同时具有不同引用类型或引用与整数约束.
    boolean sharedNull(int pc) {
        return pc >= 0 && constraints.sharedNulls().contains(pc);
    }

    // 每个定义独立保存类型证据, 不让后续的槽复用改变解释.
    boolean sharedInteger(int pc) {
        return pc >= 0 && constraints.sharedIntegers().contains(pc);
    }

    // 被隐藏的构造器标记必须来自唯一的零常量, 不能跳过普通引用求值.
    void verifyNullMarker(int pc, int slot, short[] words) {
        var sources = reaching.sources(pc, slot);
        require(sources.size() == 1);
        int source = sources.iterator().next();
        require(constants.contains(source) && (words[source] & 0xf0ff) == 0x12);
    }

    // 写入和读取分开记录. 即使 2addr 覆盖输入, 也从执行前的定义读取.
    private void visit(DexCode code, String owner, short[] words, DexExceptionGraph.Node node, String result,
                       DexWorkspace workspace) {
        int pc = node.pc();
        int op = words[pc] & 255;
        int a = Short.toUnsignedInt(words[pc]) >>> 8;
        if (op >= 1 && op <= 9) {
            int size = node.width();
            int dest = size == 3 ? Short.toUnsignedInt(words[pc + 1]) : size == 1 ? a & 15 : a;
            moves.put(pc, size == 1 ? a >>> 4 : Short.toUnsignedInt(words[pc + size - 1]));
            write(pc, dest, op >= 4 && op <= 6);
        } else if (op >= 10 && op <= 12) {
            var array = filled.get(pc - 3);
            define(pc, a, array == null ? call(pc - 3).result() : array.descriptor());
        } else if (op == 13) {
            // catch-all 或不同类型共享入口时, 不能把首个处理器的窄类型当成唯一来源.
            String caught = code.handlers().stream().filter(h -> h.target() == pc)
                    .map(h -> h.type() == null ? "java/lang/Throwable" : h.type())
                    .reduce((left, right) -> left.equals(right) ? left : "java/lang/Throwable")
                    .orElseThrow(IllegalArgumentException::new);
            define(pc, a, "L" + caught + ";");
        } else if (op >= 0xf && op <= 0x11) {
            uses.add(new Use(pc, a, result));
        } else if (op >= 0x12 && op <= 0x19) {
            constants.add(pc);
            write(pc, op == 0x12 ? a & 15 : a, op >= 0x16);
        } else if (op == 0x1a) {
            define(pc, a, "Ljava/lang/String;");
        } else if (op == 0x1f || op == 0x20) {
            var reference = DexReferenceOp.read(code, words, pc, workspace, owner);
            references.put(pc, reference);
            uses.add(new Use(pc, reference.input(), "Ljava/lang/Object;"));
            define(pc, reference.output(), reference.result());
        } else if (DexIntDecoder.literalOp(op)) {
            var literal = DexIntDecoder.literal(words, pc);
            define(pc, literal.dest(), "I");
            uses.add(new Use(pc, literal.source(), "I"));
        } else if (DexArrayOp.width(op) != 0) {
            var array = DexArrayOp.read(words, pc, code.registers());
            arrays.put(pc, array);
            if (array.index() >= 0) {
                uses.add(new Use(pc, array.index(), "I"));
            }
            if (op == 0x23) {
                String type = code.types().get(Short.toUnsignedInt(words[pc + 1]));
                require(DexTypes.validType(type) && type.startsWith("["));
                define(pc, array.value(), type);
            } else if (op == 0x21) {
                define(pc, array.value(), "I");
            } else if (!array.store()) {
                write(pc, array.value(), op == 0x45);
            }
        } else if (DexFilledArray.supports(op)) {
            var init = DexFilledArray.read(code, words, pc);
            filled.put(pc, init);
            for (int source : init.sources()) {
                uses.add(new Use(pc, source, init.descriptor().substring(1)));
            }
        } else if (op == 0x26) {
            uses.add(new Use(pc, a, types.get(pc - 2)));
        } else if (op >= 0x60 && op <= 0x6d) {
            var access = DexStaticAccess.read(code, words, pc, owner, workspace);
            statics.put(pc, access);
            if (access.store()) {
                uses.add(new Use(pc, a, access.field().descriptor()));
            } else {
                define(pc, a, access.field().descriptor());
            }
        } else if (op == 0x22) {
            String name = code.types().get(Short.toUnsignedInt(words[pc + 1]));
            require(name != null);
            define(pc, a, workspace.allocationType(name, owner));
        } else if (op >= 0x52 && op <= 0x5f) {
            int index = Short.toUnsignedInt(words[pc + 1]);
            var field = code.fields().get(index);
            var ref = code.fieldRefs().get(index);
            require(field != null || ref != null);
            String type = field != null ? field.descriptor() : ref.descriptor();
            uses.add(new Use(pc, a >>> 4, "L" + (field != null ? owner : ref.owner()) + ";"));
            if (op < 0x59) {
                define(pc, a & 15, type);
            } else {
                uses.add(new Use(pc, a & 15, type));
            }
        } else if (DexInvokeDecoder.typedWidth(op) != 0) {
            var call = DexTypedCall.read(code, words, pc);
            calls.put(pc, call);
            // 未初始化接收者单独由 superCall/allocate 对照分配点核准.
            if (call.receiver() >= 0 && !call.method().name().equals("<init>")) {
                uses.add(new Use(pc, call.receiver(), DexInvokeDecoder.isSuper(op) ? "L" + owner + ";" : call.receiverType()));
            }
            for (var arg : call.arguments()) {
                uses.add(new Use(pc, arg.slot(), arg.type()));
            }
        } else if (DexFloatCompare.supports(op)) {
            var compare = DexFloatCompare.read(words, pc, code.registers());
            define(pc, compare.dest(), "I");
            uses.add(new Use(pc, compare.left(), compare.input()));
            uses.add(new Use(pc, compare.right(), compare.input()));
        } else if (DexNumeric.width(op) != 0) {
            var math = DexNumeric.read(words, pc, code.registers());
            define(pc, math.dest(), math.result());
            uses.add(new Use(pc, math.left(), math.input()));
            if (math.right() >= 0) {
                uses.add(new Use(pc, math.right(), math.rightInput()));
            }
        }
    }

    // 已验证的纯定义才有资格删除. 指令位置与寄存器写入仍要保留.
    boolean unusedPureDefinition(int pc) {
        return unused.get(pc);
    }

    // 返回请求内只读视图, 调用方不能改变各指令的活跃集合.
    Map<Integer, BitSet> loopInputs() {
        return inputs;
    }

    // 每条指令入口按值的首槽记录活跃集. move, throw 和条件的读取不在类型约束表中.
    private Map<Integer, BitSet> solveLiveness(short[] words, int registers) {
        var live = new HashMap<Integer, BitSet>();
        for (var node : graph.nodes()) {
            int pc = node.pc();
            int op = words[pc] & 255;
            var reads = new BitSet(registers);
            live.put(pc, reads);
            if (moves.containsKey(pc)) {
                reads.set(moves.get(pc));
            }
            if (op == 0x27) {
                reads.set(Short.toUnsignedInt(words[pc]) >>> 8);
            } else if (DexCondition.supports(op)) {
                var test = DexCondition.readSigned(words, pc, registers).orElseThrow(IllegalArgumentException::new);
                reads.set(test.left());
                if (test.right() >= 0) {
                    reads.set(test.right());
                }
            }
        }
        for (var use : uses) {
            live.get(use.pc()).set(use.slot());
        }
        // 从指令自身的读取集单调扩张, 处理器回边也参与不动点计算.
        int budget = 65536;
        boolean changed;
        do {
            changed = false;
            for (var node : graph.nodes().reversed()) {
                budget -= 1 + node.handlers().size();
                require(budget >= 0);
                int pc = node.pc();
                var next = new BitSet(registers);
                for (int target : node.next()) {
                    next.or(live.get(target));
                }
                // 只有正常完成才覆盖目的槽. 异常边看到写入前的值, 包括宽写入覆盖的第二槽.
                Integer dest = writes.get(pc);
                if (dest != null) {
                    next.clear(dest, dest + (wideWrites.contains(pc) ? 2 : 1));
                }
                for (var handler : node.handlers()) {
                    next.or(live.get(handler.target()));
                }
                var current = live.get(pc);
                next.andNot(current);
                if (!next.isEmpty()) {
                    current.or(next);
                    changed = true;
                }
            }
        } while (changed);
        return Map.copyOf(live);
    }

    // 区间内有可能被写入的寄存器字, 含宽写入的尾槽.
    BitSet overwritten(int start, int end) {
        var changed = new BitSet();
        writes.forEach((pc, slot) -> {
            if (pc >= start && pc < end) {
                changed.set(slot, slot + (wideWrites.contains(pc) ? 2 : 1));
            }
        });
        return changed;
    }

    // 仅为真正跨轮的算术更新切换到区域发射器, 不把任意同槽常量重定义当作归纳变量.
    boolean hasCarriedValue(int header, int slot) {
        var sources = reaching.sources(header, slot);
        return sources.stream().anyMatch(pc -> pc >= header && !constants.contains(pc));
    }

    // 前向有名块内可能有独立返回路径, 这些路径上的覆盖不能污染块出口.
    boolean definedSince(int pc, int slot, int start) {
        return reaching.sources(pc, slot).stream().anyMatch(source -> source >= start);
    }

    // 合流需要布尔来源或使用点证据. 共享整数在每条边上再按布尔值域复核.
    boolean booleanMerge(int pc, int slot) {
        boolean found = false;
        for (int source : joinSources(pc, slot)) {
            if ("Z".equals(types.get(source))) {
                found = true;
            } else if (!sharedInteger(source)) {
                return false;
            }
        }
        return found || DexTypeConstraints.hasBooleanUse(graph, writes, uses, pc, slot);
    }

    // 入口上缺失定义或存在宽度冲突时, 不能生成 Java 局部变量.
    void verifyLive(int pc, int slot) {
        require(!reaching.sources(pc, slot).isEmpty());
    }

    // 跨复制链统一提取合流来源, 不以第一条边推断布尔或引用类型.
    private Set<Integer> joinSources(int pc, int slot) {
        var pending = new ArrayDeque<>(reaching.sources(pc, slot));
        var seen = new HashSet<Integer>();
        var origins = new HashSet<Integer>();
        while (!pending.isEmpty()) {
            require(--joinBudget >= 0);
            int definition = pending.removeFirst();
            if (!seen.add(definition)) {
                continue;
            }
            if (moves.containsKey(definition)) {
                var sources = reaching.sources(definition, moves.get(definition));
                require(sources.size() <= joinBudget - pending.size());
                pending.addAll(sources);
            } else {
                origins.add(definition);
            }
        }
        require(!origins.isEmpty());
        return origins;
    }

    // 普通循环局部变量无法携带共享空值证据, 不把占位 Object 当成真实的 PHI 类型.
    String loopReference(int pc, int slot) {
        var descriptors = new HashSet<String>();
        for (int definition : joinSources(pc, slot)) {
            String type = types.get(definition);
            require(!sharedNull(definition));
            require(type != null && (type.startsWith("L") || type.startsWith("[")));
            descriptors.add(type);
        }
        return descriptors.size() == 1 ? descriptors.iterator().next()
                : workspace.joinReferences(descriptors, "Ljava/lang/Object;", owner);
    }

    // 受检异常只使用保护范围内真实虚调用的声明, 不从处理器反推异常类型.
    boolean declaresCatch(int pc, String exception) {
        var call = calls.get(pc);
        return call != null && call.receiver() >= 0 && workspace.declaresCatch(call.method(), owner, exception);
    }

    // 回边转存和异常调用均按实际来源验证, 不用向下强转修补不相容的类型.
    boolean acceptsType(String actual, String target) {
        return workspace.accepts(actual, target);
    }

    // 归纳变量只能来自入口定义和唯一更新. 其他被循环覆盖的槽必须在每次使用前重新赋值.
    void enterLoop(DexNaturalLoops.Loop loop, int update, int index, DexTypedRegisters slots) {
        var definitions = reaching.sources(loop.header(), index);
        require(definitions.size() == 2 && definitions.contains(update));
        for (int pc : loop.body()) {
            Integer dest = writes.get(pc);
            if (dest == null || pc == update) {
                continue;
            }
            require(dest != index && !(wideWrites.contains(pc) && dest + 1 == index));
            slots.invalidate(dest);
            if (wideWrites.contains(pc)) {
                slots.invalidate(dest + 1);
            }
        }
    }

    // 数组指令只解码一次, 输出阶段使用已经过约束求解的操作数.
    DexArrayOp array(int pc) {
        return arrays.get(pc);
    }

    private void define(int pc, int slot, String type) {
        types.put(pc, type);
        write(pc, slot, DexTypedRegisters.width(type) == 2);
    }

    private void write(int pc, int slot, boolean wide) {
        writes.put(pc, slot);
        if (wide) {
            wideWrites.add(pc);
        }
    }
}
