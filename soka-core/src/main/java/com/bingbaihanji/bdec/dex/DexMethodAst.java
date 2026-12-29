package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ast.expr.ArrayAccessExpr;
import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.BinExpr;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.FieldAccessExpr;
import com.bingbaihanji.bdec.ast.expr.InvocationExpr;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.UnExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.BreakStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.SwitchStatement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.ir.ConstantValue;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 从已验证的寄存器程序建立 AST. 分支内的运算不跨条件提升, 合成 PHI 复制没有指令位置. */
final class DexMethodAst {
    private DexMethodAst() {
        throw new AssertionError();
    }

    static Optional<BlockStatement> body(DexRegisterIr.Program program) {
        return switch (program) {
            case DexRegisterIr.Sequence sequence -> Optional.of(sequenceBody(sequence));
            case DexSwitchIr selection -> Optional.of(switchBody(selection));
            case DexFlowIr flow -> DexFlowAst.build(flow);
        };
    }

    private static BlockStatement sequenceBody(DexRegisterIr.Sequence program) {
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

    // 多个键共享目标时只在最后一个标签下发射一次正文. default 也可以与显式键共享目标.
    private static BlockStatement switchBody(DexSwitchIr selection) {
        var body = statements(selection.prefix());
        var cases = new ArrayList<SwitchStatement.CaseGroup>();
        if (selection.join() >= 0) {
            body.add(new VariableDeclaration(JavaType.INT, "joined", null));
        }
        for (var arm : selection.arms()) {
            var actions = statements(arm.steps());
            if (arm.jump() || arm.exit() == selection.join()) {
                actions.add(new ExpressionStatement(new AssignExpr(new VarExpr("joined"), expression(arm.value()))));
                if (arm.jump()) {
                    var stop = new BreakStatement();
                    stop.setSourceOffset(arm.exit());
                    actions.add(stop);
                }
            } else {
                var ret = new ReturnStatement(expression(arm.value()));
                ret.setSourceOffset(arm.exit());
                actions.add(ret);
            }
            for (int i = 0; i < arm.keys().size(); i++) {
                var label = new LitExpr(arm.keys().get(i), JavaType.INT);
                boolean last = !arm.fallback() && i == arm.keys().size() - 1;
                cases.add(new SwitchStatement.CaseGroup(List.of(label), last ? actions : List.of(), false));
            }
            if (arm.fallback()) {
                cases.add(new SwitchStatement.CaseGroup(List.of(), actions, true));
            }
        }
        var statement = new SwitchStatement(expression(selection.selector()), cases);
        statement.setSourceOffset(selection.pc());
        body.add(statement);
        if (!selection.tail().isEmpty()) {
            body.addAll(statements(selection.tail()));
        } else if (selection.join() >= 0) {
            var ret = new ReturnStatement(new VarExpr("joined"));
            ret.setSourceOffset(selection.join());
            body.add(ret);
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
                    : ir.resultValue() == null ? new ExpressionStatement(value)
                    : new VariableDeclaration(ir.resultType(), ((Variable) ir.resultValue()).name(), value);
            statement.setSourceOffset(ir.sourceOffset());
            statements.add(statement);
        }
        return statements;
    }

    // 每个操作数引用前端绑定的唯一版本, 不依赖 JVM opcode.
    static Expression value(DexRegisterIr.Step step) {
        var call = step.call();
        if (call != null) {
            Expression target = call.receiver() == null ? new VarExpr(call.method().owner().replace('/', '.'))
                    : expression(call.receiver());
            var arguments = call.arguments().stream().map(DexMethodAst::expression).toList();
            return new InvocationExpr(target, call.method().name(), arguments, call.resultType());
        }
        var args = step.instruction().operands();
        if (step.instruction().opcode() == IrOpcode.FIELD_LOAD && args.isEmpty()) {
            return new FieldAccessExpr(null, step.instruction().nameHint());
        }
        Expression value = expression(args.getFirst());
        switch (step.instruction().opcode()) {
            case FIELD_STORE -> {
                var target = new FieldAccessExpr(value, step.instruction().nameHint());
                return new AssignExpr(target, expression(args.getLast()));
            }
            case FIELD_LOAD -> { return new FieldAccessExpr(value, step.instruction().nameHint()); }
            case ARRAY_LENGTH -> { return new FieldAccessExpr(value, "length"); }
            case ARRAY_LOAD -> { return new ArrayAccessExpr(value, expression(args.getLast())); }
            default -> { }
        }
        if (step.operator() != null) {
            return new BinExpr(step.operator(), value, expression(args.getLast()));
        }
        return step.unary() == null ? value : new UnExpr(step.unary(), value);
    }

    // 仅使用前端已验证的变量和 32 位常量, 不允许生成占位操作数.
    private static Expression expression(Value value) {
        return switch (value) {
            case Variable variable -> new VarExpr(variable.name());
            case ConstantValue constant -> new LitExpr(constant.value(), constant.type());
            default -> throw new IllegalStateException("非整数 DEX 操作数");
        };
    }
}
