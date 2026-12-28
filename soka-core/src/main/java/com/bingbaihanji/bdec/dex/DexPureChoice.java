package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.model.BinaryOperator;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 不含可抛动作的条件返回. 两臂分别解释, 只接受输入复制和由结果类型约束的常量. */
final class DexPureChoice {
    private DexPureChoice() {
        throw new AssertionError();
    }

    static DexFrontend.Preview negate(DexCode code, DexTypedRegisters slots, String result, String header) {
        short[] words = code.units();
        // xor-int/lit8 仅在已证明源为 boolean 且立即数为 1 时等价于逻辑非.
        require(words.length == 3 && result.equals("Z") && words[1] >>> 8 == 1);
        require((words[2] & 255) == 0x0f && (words[2] & 0xff00) == (words[0] & 0xff00));
        require(Short.toUnsignedInt(words[0]) >>> 8 < code.registers());
        String expression = "!" + slots.read(words[1] & 255, result);
        return new DexFrontend.Preview(header + "    return " + expression + ";\n}\n", Map.of(0, 2, 2, 2),
                java.util.Set.of(2), List.of());
    }

    // 只有首条条件和无副作用的两个分支才可折叠为单个返回表达式.
    static boolean supports(short[] words, DexExceptionGraph graph) {
        return DexCondition.supports(words[0] & 255) && graph.nodes().stream().allMatch(node -> {
            int op = words[node.pc()] & 255;
            if (node.pc() == 0 || op >= 0x0f && op <= 0x11 || op >= 0x28 && op <= 0x2a) {
                return true;
            }
            return DexEffects.of(op).discardable() && (op >= 1 && op <= 9 || op == 0x12);
        });
    }

    static DexFrontend.Preview emit(DexCode code, DexTypedRegisters slots, String result, String header,
                                    DexTypedSsa ssa, DexWorkspace workspace) {
        short[] words = code.units();
        var lines = new HashMap<Integer, Integer>();
        var nodes = new HashMap<Integer, DexExceptionGraph.Node>();
        for (var node : ssa.graph().nodes()) {
            nodes.put(node.pc(), node);
        }
        var test = DexCondition.read(words, 0, code.registers()).orElseThrow(IllegalArgumentException::new);
        lines.put(0, 2);
        String yes = arm(2, slots.copy(), result, words, nodes, lines, ssa, workspace);
        String no = arm(test.target(), slots.copy(), result, words, nodes, lines, ssa, workspace);
        require(nodes.keySet().equals(lines.keySet()));
        boolean invert = yes.equals("false") && no.equals("true");
        String predicate = predicate(slots, test, !invert);
        String expression = invert || yes.equals("true") && no.equals("false") ? predicate
                : predicate + " ? " + yes + " : " + no;
        var structural = new HashSet<>(lines.keySet());
        structural.remove(0);
        return new DexFrontend.Preview(header + "    return " + expression + ";\n}\n", lines, structural, List.of());
    }

    // 只允许严格前向单后继. 可共享尾部, 不得有未消费的代码或其他副作用.
    private static String arm(int pc, DexTypedRegisters slots, String result, short[] words,
                              Map<Integer, DexExceptionGraph.Node> nodes, Map<Integer, Integer> lines,
                              DexTypedSsa ssa, DexWorkspace workspace) {
        while (true) {
            var node = nodes.get(pc);
            int op = words[pc] & 255;
            int a = Short.toUnsignedInt(words[pc]) >>> 8;
            lines.put(pc, 2);
            if (op >= 0x0f && op <= 0x11) {
                int expected = switch (result.charAt(0)) {
                    case 'J', 'D' -> 0x10;
                    case 'L', '[' -> 0x11;
                    default -> 0x0f;
                };
                require(expected == op);
                return workspace.argument(slots, a, ssa.returnType(pc, result));
            }
            if (op >= 1 && op <= 9) {
                slots.move(words, pc);
            } else if (op == 0x12) {
                int value = words[pc] >> 12;
                String type = ssa.constantType(pc);
                String literal = switch (type.charAt(0)) {
                    case 'I' -> Integer.toString(value);
                    case 'Z' -> { require(value == 0 || value == 1); yield Boolean.toString(value != 0); }
                    case 'L', '[' -> { require(value == 0); yield "null"; }
                    default -> throw new IllegalArgumentException();
                };
                slots.put(a & 15, type, literal);
            } else {
                require(op >= 0x28 && op <= 0x2a);
            }
            require(node.next().size() == 1 && node.next().getFirst() > pc);
            pc = node.next().getFirst();
        }
    }

    // 浮点有 NaN, 不套用整数比较取反规则. 引用只与 null 或同型引用判等.
    static String predicate(DexTypedRegisters slots, DexCondition test, boolean inverse) {
        String type = slots.descriptor(test.left());
        String left = slots.read(test.left(), type);
        var op = test.operator();
        boolean reference = type.startsWith("L") || type.startsWith("[");
        if (reference || type.equals("Z")) {
            require(op == BinaryOperator.EQ || op == BinaryOperator.NE);
            if (!reference && test.right() < 0) {
                return (op == BinaryOperator.EQ) != inverse ? "!" + left : left;
            }
        } else {
            require("IBSC".contains(type));
        }
        String right;
        if (test.right() < 0) {
            right = reference ? "null" : "0";
        } else {
            String rightType = slots.descriptor(test.right());
            right = slots.read(test.right(), rightType);
            // 不同泛型实参的同擦除类型可能不可直接比较. 向上转型保留引用身份及求值顺序.
            if (reference && !slots.generic(test.left()).equals(slots.generic(test.right()))) {
                left = "((java.lang.Object) " + left + ")";
            }
            if (!type.equals(rightType)) {
                // 仅在整数与布尔值判等时还原 0 或 1, 不把任意非零整数视为 true.
                require(op == BinaryOperator.EQ || op == BinaryOperator.NE);
                if (type.equals("Z") && rightType.equals("I")) {
                    left = "(" + left + " ? 1 : 0)";
                } else {
                    require(type.equals("I") && rightType.equals("Z"));
                    right = "(" + right + " ? 1 : 0)";
                }
            }
        }
        String symbol = switch (op) {
            case EQ -> inverse ? "!=" : "==";
            case NE -> inverse ? "==" : "!=";
            case LT -> inverse ? ">=" : "<";
            case GE -> inverse ? "<" : ">=";
            case LE -> inverse ? ">" : "<=";
            case GT -> inverse ? "<=" : ">";
            default -> throw new IllegalArgumentException();
        };
        return left + " " + symbol + " " + right;
    }
}
