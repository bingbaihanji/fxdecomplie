package com.bingbaihanji.bdec.dex;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 在擦除约束通过后按 SSA 定义传播源码类型. 不从使用点反推未经证明的类型实参. */
final class DexGenericFlow {
    private final DexExceptionSsa reaching;
    private final Map<Integer, Integer> moves;
    private final Map<Integer, String> values;
    private int budget = 65_536;

    private DexGenericFlow(DexExceptionSsa reaching, Map<Integer, Integer> moves, Map<Integer, String> parameters) {
        this.reaching = reaching;
        this.moves = moves;
        values = new HashMap<>(parameters);
    }

    // 泛型构造器只转存入口值. 由寄存器复制保留源码实参, 字段写入再次核对同擦除的不同变量.
    static void verifyConstructor(DexCode code, DexExceptionGraph graph, Map<Integer, Integer> writes) {
        short[] words = code.units();
        int self = code.registers() - code.inputs();
        require(words.length >= 4 && (words[0] == 0x1070 || words[0] == 0x0176) && words[2] == self);
        var parent = code.methods().get(Short.toUnsignedInt(words[1]));
        require(new DexCode.Method("java/lang/Object", "<init>", "()V", -1).equals(parent));
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if (pc == 0 || pc == words.length - 1 && words[pc] == 0x0e) {
                continue;
            }
            int op = words[pc] & 255;
            if (op >= 7 && op <= 9) {
                require(writes.getOrDefault(pc, self) != self);
                continue;
            }
            require(op == 0x5b && Short.toUnsignedInt(words[pc]) >>> 12 == self);
            var field = code.fields().get(Short.toUnsignedInt(words[pc + 1]));
            require(field != null && !field.sourceType().isEmpty());
        }
    }

    // 先处理调用的定义, 再核对每个返回点. 未求解的回边或不一致的 PHI 一律拒绝.
    static Map<Integer, String> resolve(DexGenericSignature signature, DexExceptionGraph graph,
                                        DexExceptionSsa reaching, short[] words, Map<Integer, String> parameters,
                                        Map<Integer, DexTypedCall> calls, Map<Integer, Integer> moves,
                                        Map<Integer, String> erased, DexGenericBindings bindings,
                                        Map<Integer, DexCode.Field> fields) {
        var flow = new DexGenericFlow(reaching, moves, parameters);
        var declarations = new HashMap<Integer, String>();
        var casts = new HashMap<Integer, String>();
        for (var node : graph.nodes()) {
            int pc = node.pc();
            int op = words[pc] & 255;
            if (op == 0x62 || op == 0x54) {
                var field = fields.get(Short.toUnsignedInt(words[pc + 1]));
                require(field != null && !field.sourceType().isEmpty() && field.isStatic() == (op == 0x62));
                flow.values.put(pc, field.sourceType());
                declarations.put(pc, field.sourceType());
            } else if (op == 0x12) {
                if ("I".equals(erased.get(pc))) {
                    flow.values.put(pc, "int");
                } else if ((words[pc] & 0xf000) == 0) {
                    flow.values.put(pc, "null");
                }
            } else if (calls.containsKey(pc)) {
                var call = calls.get(pc);
                String inferred = flow.infer(pc, op, call, bindings);
                // 按实际返回原型核对结果槽, 不用泛型实参推测指令宽度.
                int moveResult = 0x0a + DexTypedRegisters.kind(call.result());
                require(inferred.length() <= 8192 && pc + 3 < words.length && (words[pc + 3] & 255) == moveResult);
                if (matches(inferred, call.result(), signature)) {
                    declarations.put(pc, inferred);
                    flow.values.put(pc + 3, inferred);
                } else {
                    // 不能让 javac 在 move-result 处提前插入转换. 在原 check-cast 处才收窄类型.
                    require(call.result().equals("Ljava/lang/Object;") || call.result().equals("Ljava/lang/Number;"));
                    String raw = DexTypedMethod.type(call.result());
                    declarations.put(pc, raw);
                    flow.values.put(pc + 3, raw);
                    casts.put(pc + 3, inferred);
                }
            } else if (op == 0x1f) {
                // move-object 不改变转换来源. 多个前驱仅在推断结果完全一致时合并.
                String inferred = flow.read(pc, Short.toUnsignedInt(words[pc]) >>> 8, false, casts);
                require(inferred != null && matches(inferred, erased.get(pc), signature));
                declarations.put(pc, inferred);
                flow.values.put(pc, inferred);
            }
        }
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if ((words[pc] & 255) == 0x11) {
                String value = flow.read(pc, Short.toUnsignedInt(words[pc]) >>> 8, true);
                require(value.equals("null") || signature.result().equals(value));
            }
        }
        return Map.copyOf(declarations);
    }

    // 校验平台调用的分派类别, 即使没有加载 SDK 也不能以 invokevirtual 调用接口.
    private String infer(int pc, int op, DexTypedCall call, DexGenericBindings bindings) {
        int dispatch = op >= 0x74 ? op - 6 : op;
        int expected = switch (call.method().owner()) {
            case "java/util/Collections" -> 0x71;
            case "java/util/Optional" -> 0x6e;
            default -> 0x72;
        };

        String receiver = call.receiver() < 0 ? null : read(pc, call.receiver(), false);
        var arguments = new ArrayList<String>();
        for (var arg : call.arguments()) {
            arguments.add(read(pc, arg.slot(), false));
        }
        if (!call.method().owner().startsWith("java/")) {
            return bindings.infer(call.method(), op, receiver, arguments);
        }
        require(dispatch == expected);
        return DexGenericCalls.infer(call.method(), receiver, arguments);
    }

    // 实参和接收者必须有唯一的源码类型. null 只可作为返回路径的中性元素.
    private String read(int pc, int slot, boolean returning) {
        return read(pc, slot, returning, values);
    }

    // 转换证明和普通源码类型共享同一套复制链与 PHI 遍历预算.
    private String read(int pc, int slot, boolean returning, Map<Integer, String> evidence) {
        var pending = new ArrayDeque<>(reaching.sources(pc, slot));
        var seen = new HashSet<Integer>();
        String type = null;
        boolean nullable = false;
        while (!pending.isEmpty()) {
            require(--budget >= 0);
            int source = pending.removeFirst();
            if (!seen.add(source)) {
                continue;
            }
            if (moves.containsKey(source)) {
                pending.addAll(reaching.sources(source, moves.get(source)));
                continue;
            }
            String actual = evidence.get(source);
            require(actual != null);
            if (actual.equals("null")) {
                require(returning);
                nullable = true;
            } else {
                require(type == null || type.equals(actual));
                type = actual;
            }
        }
        require(type != null || nullable);
        return type == null ? "null" : type;
    }

    // 比较已解析类型的外层擦除, 数组维数不能被内层泛型参数中的数组混淆.
    private static boolean matches(String source, String descriptor, DexGenericSignature signature) {
        int end = source.length();
        while (end >= 2 && source.startsWith("[]", end - 2)) {
            end -= 2;
        }
        int dimensions = (source.length() - end) / 2;
        String base = source.substring(0, end);
        String bound = signature.bounds().get(base);
        if (bound != null) {
            return descriptor.equals("[".repeat(dimensions) + bound);
        }
        int bracket = base.indexOf('<');
        String raw = bracket < 0 ? base : base.substring(0, bracket);
        return DexTypedMethod.type(descriptor).equals(raw + "[]".repeat(dimensions));
    }
}
