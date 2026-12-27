package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.UnExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.BreakStatement;
import com.bingbaihanji.bdec.ast.stmt.ContinueStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.LoopStatement;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.model.UnaryOperator;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 从结构化 AST 反推原始指令后继, 不依赖区域划分的判断. 未识别的结构不发布. */
final class DexFlowVerifier {
    private static final int INVALID = -2;
    private final Map<Integer, List<Integer>> expected = new HashMap<>();

    private DexFlowVerifier(DexIntGraph graph) {
        for (var block : graph.blocks()) {
            var offsets = block.offsets();
            for (int i = 1; i < offsets.size(); i++) {
                expected.put(offsets.get(i - 1), List.of(offsets.get(i)));
            }
            expected.put(offsets.getLast(), block.successors().stream().map(i -> graph.blocks().get(i).start()).toList());
        }
    }

    static boolean matches(DexIntGraph graph, BlockStatement body) {
        var check = new DexFlowVerifier(graph);
        return check.entry(body, -1, -1, -1) == 0 && check.expected.isEmpty();
    }

    // 逆序接线. next 是正常完成后的下一条真实指令, exit 和 header 来自最内层结构.
    private int entry(Statement statement, int next, int exit, int header) {
        int pc = statement.sourceOffset();
        if (statement instanceof BlockStatement block) {
            if (pc >= 0 && block.statements().isEmpty()) {
                return List.of(next).equals(expected.remove(pc)) ? pc : INVALID;
            }
            for (var child : block.statements().reversed()) {
                next = entry(child, next, exit, header);
                if (next == INVALID) {
                    return INVALID;
                }
            }
            return next;
        }
        if (statement instanceof VariableDeclaration decl && decl.initializer() == null && pc < 0) {
            return next;
        }
        if (statement instanceof LoopStatement loop && loop.condition() instanceof LitExpr literal) {
            if (loop.loopKind() == LoopStatement.LoopKind.DO_WHILE && Boolean.FALSE.equals(literal.value())) {
                return entry(loop.body(), next, next, -1);
            }
            if (loop.loopKind() == LoopStatement.LoopKind.WHILE && Boolean.TRUE.equals(literal.value())) {
                int start = firstOffset(loop.body());
                return start >= 0 && entry(loop.body(), start, next, start) == start ? start : INVALID;
            }
            return INVALID;
        }
        List<Integer> edges;
        if (statement instanceof IfStatement branch && branch.elseBranch() == null) {
            int taken = entry(branch.thenBranch(), next, exit, header);
            boolean inverted = branch.condition() instanceof UnExpr unary && unary.operator() == UnaryOperator.NOT;
            edges = inverted ? List.of(next, taken) : List.of(taken, next);
        } else if (statement instanceof ReturnStatement) {
            edges = List.of();
        } else if (statement instanceof BreakStatement || statement instanceof ContinueStatement) {
            int target = statement instanceof BreakStatement ? exit : header;
            if (pc < 0) {
                return target < 0 ? INVALID : target;
            }
            edges = List.of(target);
        } else if (statement instanceof ExpressionStatement) {
            edges = List.of(next);
        } else {
            return INVALID;
        }
        // 每个来源必须恰好消费一次, 真边和假边不能互换.
        return edges.equals(expected.remove(pc)) ? pc : INVALID;
    }

    private static int firstOffset(Statement statement) {
        if (statement instanceof BlockStatement block && !block.statements().isEmpty()) {
            return firstOffset(block.statements().getFirst());
        }
        return statement instanceof LoopStatement loop ? firstOffset(loop.body()) : statement.sourceOffset();
    }
}
