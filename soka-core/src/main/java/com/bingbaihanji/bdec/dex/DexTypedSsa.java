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
    private final Map<Integer, String> joinedReturns = new HashMap<>();
    private final List<Use> uses = new ArrayList<>();

    // 输入使用负编号, 与到达定义表一致. 未使用的常量不猜测引用或浮点类型.
    DexTypedSsa(DexCode code, String owner, MethodTypeDesc proto, DexWorkspace workspace) {
        this(code, owner, proto, workspace, null);
    }

    // 泛型输入按定义编号绑定, 不能因两者擦除相同而把不同的类型变量视为相等.
    DexTypedSsa(DexCode code, String owner, MethodTypeDesc proto, DexWorkspace workspace,
                DexGenericSignature signature) {
        graph = DexExceptionGraph.read(code);
        var parameters = new HashMap<Integer, String>();
        var wideInputs = new HashSet<Integer>();
        int slot = code.registers() - code.inputs();
        if (!Modifier.isStatic(code.accessFlags())) {
            types.put(-1 - slot++, "L" + owner + ";");
        }
        for (var param : proto.parameterList()) {
            String type = param.descriptorString();
            if (signature != null) {
                parameters.put(-1 - slot, signature.parameters().get(parameters.size()));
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
        for (var node : graph.nodes()) {
            if (signature != null) {
                // 只传播引用副本, 分支和空值. 尚未证明实参替换的调用和写入不能借擦除类型通过.
                int op = words[node.pc()] & 255;
                require(op >= 7 && op <= 9 || op == 0x11 || op == 0x12 || op >= 0x28 && op <= 0x2a
                        || op == 0x38 || op == 0x39);
            }
            visit(code, owner, words, node, proto.returnType().descriptorString(), workspace);
        }
        var ssa = DexExceptionSsa.analyzeWide(graph, code.registers(), code.inputs(), writes, wideWrites, wideInputs);
        solve(ssa, workspace, owner, words, signature, parameters);
    }

    // 只在返回上下文使用更具体的公共类型, 调用实参仍需按声明类型固定重载.
    String returnType(int pc, String fallback) {
        return joinedReturns.getOrDefault(pc, fallback);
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

    // 各使用点分别穿透 move 链, 不让另一条路径的已访问标记截断 PHI. 所有遍历共享总预算.
    private void solve(DexExceptionSsa ssa, DexWorkspace workspace, String owner, short[] words,
                       DexGenericSignature signature, Map<Integer, String> parameters) {
        int budget = 65_536;
        for (Use root : uses) {
            var pending = new ArrayDeque<Use>();
            var seen = new HashSet<Use>();
            var references = new HashSet<String>();
            pending.add(root);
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
                        require(signature == null || signature.result().equals(parameters.get(source)));
                        if (actual.startsWith("L") || actual.startsWith("[")) {
                            references.add(actual);
                        }
                    }
                }
            }
            if (references.size() > 1) {
                String joined = workspace.joinReferences(references, root.type(), owner);
                if ((words[root.pc()] & 255) == 0x11) {
                    joinedReturns.put(root.pc(), joined);
                }
            }
        }
    }
}
