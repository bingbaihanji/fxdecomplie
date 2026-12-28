package com.bingbaihanji.bdec.dex;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 按定义而非槽号求解类型. 正常边和异常边共享同一张指令图, PHI 的每个来源都必须满足使用点. */
final class DexTypedSsa {
    private record Use(int pc, int slot, String type) {}

    private final DexExceptionGraph graph;
    private final Map<Integer, DexTypedCall> calls = new HashMap<>();
    private final Map<Integer, Integer> writes = new HashMap<>();
    private final Set<Integer> wideWrites = new HashSet<>();
    private final Map<Integer, Integer> moves = new HashMap<>();
    private final Map<Integer, String> types = new HashMap<>();
    private final Set<Integer> constants = new HashSet<>();
    private final List<Use> uses = new ArrayList<>();

    // 输入使用负编号, 与到达定义表一致. 未使用的常量不猜测引用或浮点类型.
    DexTypedSsa(DexCode code, String owner, MethodTypeDesc proto, DexWorkspace workspace) {
        graph = DexExceptionGraph.read(code);
        var wideInputs = new HashSet<Integer>();
        int slot = code.registers() - code.inputs();
        if (!Modifier.isStatic(code.accessFlags())) {
            types.put(-1 - slot++, "L" + owner + ";");
        }
        for (var param : proto.parameterList()) {
            String type = param.descriptorString();
            types.put(-1 - slot, type);
            int width = DexTypedRegisters.width(type);
            if (width == 2) {
                wideInputs.add(slot);
            }
            slot += width;
        }
        require(slot == code.registers());
        short[] words = code.units();
        for (var node : graph.nodes()) {
            visit(code, owner, words, node, proto.returnType().descriptorString(), workspace);
        }
        var ssa = DexExceptionSsa.analyzeWide(graph, code.registers(), code.inputs(), writes, wideWrites, wideInputs);
        solve(ssa, workspace);
    }

    DexExceptionGraph graph() {
        return graph;
    }

    DexTypedCall call(int pc) {
        var call = calls.get(pc);
        require(call != null);
        return call;
    }

    String constantType(int pc) {
        require(constants.contains(pc));
        return types.getOrDefault(pc, wideWrites.contains(pc) ? "J" : "I");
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
            define(pc, a, call(pc - 3).result());
        } else if (op == 13) {
            var handler = code.handlers().stream().filter(h -> h.target() == pc).findFirst()
                    .orElseThrow(IllegalArgumentException::new);
            require(handler.type() != null);
            define(pc, a, "L" + handler.type() + ";");
        } else if (op >= 0xf && op <= 0x11) {
            uses.add(new Use(pc, a, result));
        } else if (op >= 0x12 && op <= 0x19) {
            constants.add(pc);
            write(pc, op == 0x12 ? a & 15 : a, op >= 0x16);
        } else if (op == 0x1a) {
            define(pc, a, "Ljava/lang/String;");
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
        } else if (DexInvokeDecoder.width(op) != 0) {
            var call = DexTypedCall.read(code, words, pc);
            calls.put(pc, call);
            // 未初始化接收者单独由 superCall/allocate 对照分配点核准.
            if (call.receiver() >= 0 && !call.method().name().equals("<init>")) {
                uses.add(new Use(pc, call.receiver(), "L" + call.method().owner() + ";"));
            }
            for (var arg : call.arguments()) {
                uses.add(new Use(pc, arg.slot(), arg.type()));
            }
        } else if (DexNumeric.width(op) != 0) {
            var math = DexNumeric.read(words, pc, code.registers());
            define(pc, math.dest(), math.result());
            uses.add(new Use(pc, math.left(), math.input()));
            if (math.right() >= 0) {
                uses.add(new Use(pc, math.right(), math.input()));
            }
        }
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

    // 使用点沿 move 链反向传播, 同一约束只展开一次. 不允许靠遍历顺序为零选择类型.
    private void solve(DexExceptionSsa ssa, DexWorkspace workspace) {
        var pending = new ArrayDeque<>(uses);
        var seen = new HashSet<Use>();
        int budget = 65_536;
        while (!pending.isEmpty()) {
            var use = pending.removeFirst();
            if (!seen.add(use)) {
                continue;
            }
            var sources = ssa.sources(use.pc(), use.slot());
            budget -= sources.size();
            require(!sources.isEmpty() && budget >= 0);
            for (int source : sources) {
                if (moves.containsKey(source)) {
                    pending.add(new Use(source, moves.get(source), use.type()));
                } else if (constants.contains(source)) {
                    require(wideWrites.contains(source) == (DexTypedRegisters.width(use.type()) == 2));
                    String prior = types.putIfAbsent(source, use.type());
                    require(prior == null || prior.equals(use.type()));
                } else {
                    String actual = types.get(source);
                    require(actual != null && workspace.accepts(actual, use.type()));
                }
            }
        }
    }
}
