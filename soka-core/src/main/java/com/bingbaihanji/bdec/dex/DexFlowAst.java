package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.UnExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.BreakStatement;
import com.bingbaihanji.bdec.ast.stmt.ContinueStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.LoopStatement;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.model.UnaryOperator;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 按地址切分连续区域. 只允许顺序进入、跳过完整区域或跳转至当前循环的明确边界. */
final class DexFlowAst {
    private final List<DexFlowIr.Block> blocks;
    private final int[] loopEnds;

    private DexFlowAst(List<DexFlowIr.Block> blocks) {
        this.blocks = blocks;
        loopEnds = new int[blocks.size()];
        for (int i = 0; i < blocks.size(); i++) {
            for (int to : blocks.get(i).successors()) {
                if (to <= i) {
                    loopEnds[to] = i + 1;
                }
            }
        }
    }

    static Optional<BlockStatement> build(DexFlowIr flow) {
        var ast = new DexFlowAst(flow.blocks());
        var body = new ArrayList<Statement>();
        flow.locals().forEach((name, type) -> body.add(new VariableDeclaration(type, name, null)));
        if (!ast.region(0, flow.blocks().size(), new Scope(-1, -1), body, 0)) {
            return Optional.empty();
        }
        return Optional.of(new BlockStatement(body)).filter(astBody -> DexFlowVerifier.matches(flow.graph(), astBody));
    }

    // 未加标签的 break 和 continue 只能指向最内层. 单次执行的 do 块也会遮蔽外层循环.
    private static final class Scope {
        final int header;
        final int exit;
        boolean hasBreak;

        Scope(int header, int exit) {
            this.header = header;
            this.exit = exit;
        }

        Statement transfer(int to) {
            if (to == exit) {
                hasBreak = true;
                return new BreakStatement();
            }
            return to == header ? new ContinueStatement() : null;
        }
    }

    // 每个区域按原顺序消费 [start,end) 的所有块. 不能把任意 goto 当成落出或忽略.
    private boolean region(int start, int end, Scope scope, List<Statement> out, int depth) {
        if (depth > 32) {
            return false;
        }
        for (int i = start; i < end;) {
            if (loopEnds[i] != 0 && i != scope.header) {
                int exit = loopEnds[i];
                if (exit > end || !wrap(i, exit, true, out, depth)) {
                    return false;
                }
                i = exit;
                continue;
            }
            var block = blocks.get(i);
            var edges = block.successors();
            if (edges.size() == 2) {
                int join = forwardJoin(i, edges.getFirst(), end, scope);
                if (join > 0) {
                    if (i == scope.header || !wrap(i, join, false, out, depth)) {
                        return false;
                    }
                    i = join;
                    continue;
                }
            }
            appendData(block, out);
            if (block.jumpPc() >= 0) {
                Statement jump = scope.transfer(edges.getFirst());
                if (jump == null) {
                    return false;
                }
                jump.setSourceOffset(block.jumpPc());
                out.add(jump);
            } else if (edges.size() == 2) {
                int target = edges.getFirst();
                var test = block.steps().getLast();
                Expression condition = DexMethodAst.value(test);
                var arm = new ArrayList<Statement>();
                Statement direct = scope.transfer(target);
                if (direct != null) {
                    arm.add(direct);
                } else {
                    if (target <= i + 1 || target > end || !region(i + 1, target, scope, arm, depth + 1)) {
                        return false;
                    }
                    condition = new UnExpr(UnaryOperator.NOT, condition);
                }
                var branch = new IfStatement(condition, new BlockStatement(arm), null);
                branch.setSourceOffset(test.instruction().sourceOffset());
                out.add(branch);
                if (direct == null) {
                    i = target;
                    continue;
                }
            }
            i++;
        }
        return true;
    }

    // 菱形分支中顺序臂的 goto 跨过另一臂. 用单次 do 块保留这次跳转的 break 及其来源.
    private int forwardJoin(int index, int target, int end, Scope scope) {
        if (target >= end || target == scope.exit) {
            return -1;
        }
        for (int i = index + 1; i < target; i++) {
            var arm = blocks.get(i);
            if (arm.jumpPc() >= 0) {
                int to = arm.successors().getFirst();
                if (to > target && to <= end && to != scope.exit) {
                    return to;
                }
            }
        }
        return -1;
    }

    private boolean wrap(int start, int end, boolean loop, List<Statement> out, int depth) {
        var inner = new Scope(loop ? start : -1, end);
        var body = new ArrayList<Statement>();
        if (!region(start, end, inner, body, depth + 1)) {
            return false;
        }
        // 条件回边未命中时沿顺序边离开循环, 不能让 while 再次执行头部.
        if (loop && blocks.get(end - 1).successors().size() == 2) {
            body.add(new BreakStatement());
            inner.hasBreak = true;
        }
        if (!inner.hasBreak) {
            return false;
        }
        var kind = loop ? LoopStatement.LoopKind.WHILE : LoopStatement.LoopKind.DO_WHILE;
        out.add(new LoopStatement(kind, new LitExpr(loop, JavaType.BOOLEAN), new BlockStatement(body)));
        return true;
    }

    private static void appendData(DexFlowIr.Block block, List<Statement> out) {
        int nextNop = 0;
        var nops = block.noOps();
        for (var step : block.steps()) {
            var ir = step.instruction();
            while (nextNop < nops.size() && nops.get(nextNop) < ir.sourceOffset()) {
                appendNop(out, nops.get(nextNop++));
            }
            if (ir.opcode() == IrOpcode.CONDITION) {
                continue;
            }
            Expression value = DexMethodAst.value(step);
            if (ir.resultValue() instanceof Variable result) {
                value = new AssignExpr(new VarExpr(result.name()), value);
            }
            Statement statement = ir.opcode() == IrOpcode.RETURN ? new ReturnStatement(value)
                    : new ExpressionStatement(value);
            statement.setSourceOffset(ir.sourceOffset());
            out.add(statement);
        }
        while (nextNop < nops.size()) {
            appendNop(out, nops.get(nextNop++));
        }
    }

    // 真实 nop 用空语句块保留独立位置, 不把来源挂到相邻的计算或字段写入上.
    private static void appendNop(List<Statement> out, int pc) {
        var empty = new BlockStatement(List.of());
        empty.setSourceOffset(pc);
        out.add(empty);
    }
}
