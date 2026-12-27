package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.BinExpr;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.UnExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.ir.ConstantValue;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayList;
import java.util.List;

/** 从已验证的寄存器程序建立 AST. 分支内的运算不跨条件提升, 合成 PHI 复制没有指令位置. */
final class DexMethodAst {
    private DexMethodAst() {
        throw new AssertionError();
    }

    static BlockStatement body(DexRegisterIr.Program program) {
        var steps = program.steps();
        int condition = program.condition();
        if (condition < 0) {
            return new BlockStatement(statements(steps));
        }
        var body = statements(steps.subList(0, condition));
        var test = steps.get(condition);
        var fallthrough = statements(steps.subList(condition + 1, program.target()));
        var tail = statements(steps.subList(program.target(), steps.size()));
        // 顺序臂提前返回时, 跳转目标就是另一条终止臂. 否则目标是两条路径共用的尾部.
        var taken = program.earlyReturn() ? tail : new ArrayList<Statement>();
        for (var phi : program.phis()) {
            String name = phi.result().name();
            body.add(new VariableDeclaration(JavaType.INT, name, null));
            taken.add(new ExpressionStatement(new AssignExpr(new VarExpr(name), expression(phi.taken()))));
            fallthrough.add(new ExpressionStatement(new AssignExpr(new VarExpr(name), expression(phi.fallthrough()))));
        }
        var branch = new IfStatement(value(test), new BlockStatement(taken), new BlockStatement(fallthrough));
        branch.setSourceOffset(test.instruction().sourceOffset());
        body.add(branch);
        if (!program.earlyReturn()) {
            body.addAll(tail);
        }
        return new BlockStatement(body);
    }

    // 不丢弃死赋值, 以免吞掉整数除零等异常.
    private static List<Statement> statements(List<DexRegisterIr.Step> steps) {
        var statements = new ArrayList<Statement>(steps.size());
        for (var step : steps) {
            var ir = step.instruction();
            Expression value = value(step);
            Statement statement = ir.opcode() == IrOpcode.RETURN ? new ReturnStatement(value)
                    : new VariableDeclaration(JavaType.INT, ((Variable) ir.resultValue()).name(), value);
            statement.setSourceOffset(ir.sourceOffset());
            statements.add(statement);
        }
        return statements;
    }

    // 每个操作数引用前端绑定的唯一版本, 不依赖 JVM opcode.
    private static Expression value(DexRegisterIr.Step step) {
        var args = step.instruction().operands();
        Expression value = expression(args.getFirst());
        if (step.operator() != null) {
            return new BinExpr(step.operator(), value, expression(args.getLast()));
        }
        return step.unary() == null ? value : new UnExpr(step.unary(), value);
    }

    // 本前端只建立已定义的整数变量和 32 位常量, 不允许生成占位操作数.
    private static Expression expression(Value value) {
        return switch (value) {
            case Variable variable -> new VarExpr(variable.name());
            case ConstantValue constant -> new LitExpr(constant.value(), constant.type());
            default -> throw new IllegalStateException("非整数 DEX 操作数");
        };
    }
}
