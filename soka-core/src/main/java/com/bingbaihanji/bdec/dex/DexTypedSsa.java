package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexTypeConstraints.Use;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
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
    // 仅已核准的枚举分派可以绕过合成映射字段的普通源码访问.
    private final DexSwitchDispatch dispatch;
    private final DexWorkspace workspace;
    private final String owner;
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
    private final DexLiveness liveness;
    private final DexJoinSources joins;
    // 记录非顺序入口, 证明局部求值区间不被其他路径切入.
    private final BitSet entries = new BitSet();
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
        boolean multiway = false;
        for (var node : graph.nodes()) {
            multiway |= node.next().size() > 2;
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
        dispatch = DexSwitchDispatch.read(code, graph, words, owner, workspace);
        require(dispatch == null || signature == null && (code.accessFlags() & DexMemberFlags.ACC_CONSTRUCTOR) == 0);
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
        // 多路入口复用整数流的多后继索引. 该入口没有宽槽掩码, 不得丢弃宽度证据.
        if (multiway) {
            require(dispatch != null && wideWrites.isEmpty() && wideInputs.isEmpty());
            reaching = DexExceptionSsa.analyzeFlow(graph, code.registers(), code.inputs(), writes);
        } else {
            reaching = DexExceptionSsa.analyzeWide(graph, code.registers(), code.inputs(),
                    writes, wideWrites, wideInputs);
        }
        joins = new DexJoinSources(reaching, moves, constants, words);
        constraints = new DexTypeConstraints(reaching, moves, wideWrites, constants, types)
                .resolve(graph, words, arrays, joins, uses,
                        joins.orderedSources(graph, words, code.registers()), workspace, owner);
        liveness = new DexLiveness(graph, words, code.registers(), moves, writes, wideWrites, uses);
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

    // 发射器沿用建图时验证的分派, 不按后继数量猜测指令种类.
    DexSwitchDispatch dispatch() {
        return dispatch;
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

    // 单步与区间写集均包含宽值的高半槽.
    void recordWrite(int pc, BitSet changed) {
        Integer slot = writes.get(pc);
        if (slot != null) {
            changed.set(slot, slot + (wideWrites.contains(pc) ? 2 : 1));
        }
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
        DexConstructorPairs.checkPadding(words, pc);
        // 每个使用点独立回溯. 只穿透单一前向的对象复制, 不把同槽旧值或循环合流当作空引用.
        while (true) {
            var sources = reaching.sources(pc, slot);
            require(sources.size() == 1);
            int source = sources.iterator().next();
            require(source >= 0 && source < pc);
            if (constants.contains(source)) {
                require((words[source] & 0xf0ff) == 0x12);
                return;
            }
            int op = words[source] & 255;
            require(op >= 7 && op <= 9 && moves.containsKey(source));
            slot = moves.get(source);
            pc = source;
        }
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
        } else if (op == 0x1c) {
            String target = code.types().get(Short.toUnsignedInt(words[pc + 1]));
            require(target != null && DexTypes.validOwner(target));
            define(pc, a, "Ljava/lang/Class;");
        } else if (op == 0x2b || op == 0x2c) {
            uses.add(new Use(pc, a, "I"));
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
        } else if (pc == 0 && dispatch != null && dispatch.mapping() != null) {
            // 真实数组参与 aget 和活跃性求解, 但不为隐藏字段构造可发射的访问.
            define(pc, a, "[I");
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
        } else if (DexCompare.supports(op)) {
            var compare = DexCompare.read(words, pc, code.registers());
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

    DexLiveness liveness() {
        return liveness;
    }

    DexJoinSources joins() {
        return joins;
    }

    // 区间内有可能被写入的寄存器字, 含宽写入的尾槽.
    BitSet overwritten(int start, int end) {
        var changed = new BitSet();
        for (int pc : writes.keySet()) {
            if (pc >= start && pc < end) {
                recordWrite(pc, changed);
            }
        }
        return changed;
    }

    // 合流需要布尔来源或使用点证据. 共享整数在每条边上再按布尔值域复核.
    boolean booleanMerge(int pc, int slot) {
        boolean found = false;
        for (int source : joins.origins(pc, slot)) {
            if ("Z".equals(types.get(source))) {
                found = true;
            } else if (!sharedInteger(source)) {
                return false;
            }
        }
        return found || DexTypeConstraints.hasBooleanUse(graph, writes, uses, pc, slot);
    }

    // 共享空值的 Object 只是占位符. 仅在同一合流点存在真实数组定义时允许按数组声明.
    String loopReference(int pc, int slot) {
        var descriptors = new HashSet<String>();
        boolean shared = false;
        boolean arrayDefinition = false;
        for (int definition : joins.referenceOrigins(pc, slot)) {
            if (sharedNull(definition)) {
                shared = true;
                continue;
            }
            String type = types.get(definition);
            require(type != null && (type.startsWith("L") || type.startsWith("[")));
            arrayDefinition |= !constants.contains(definition) && type.startsWith("[");
            descriptors.add(type);
        }
        require(!descriptors.isEmpty());
        String joined = descriptors.size() == 1 ? descriptors.iterator().next()
                : workspace.joinReferences(descriptors, "Ljava/lang/Object;", owner);
        require(joined.startsWith("[") ? arrayDefinition : !shared);
        return joined;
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
