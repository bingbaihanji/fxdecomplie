package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ast.AstNode;
import com.bingbaihanji.bdec.ast.expr.ArrayAccessExpr;
import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.BinExpr;
import com.bingbaihanji.bdec.ast.expr.FieldAccessExpr;
import com.bingbaihanji.bdec.ast.expr.InvocationExpr;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.model.BinaryOperator;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** 独立审查有副作用或可能抛异常的求值. 路径由流图验证, 这里检查词法顺序、来源和次数. */
final class DexEffectVerifier {
    private DexEffectVerifier() {
        throw new AssertionError();
    }

    private enum Kind { CALL, READ, WRITE, INDEX, DIVIDE, REMAINDER }
    private record Event(int pc, Kind kind, String member) { }

    // switch 仍只有独立整数臂, 没有成员和调用, 标签的正文顺序也不假定等于地址顺序.
    static boolean matches(DexRegisterIr.Program program, Statement body) {
        if (program instanceof DexSwitchIr) {
            return true;
        }
        Stream<DexRegisterIr.Step> steps = program instanceof DexRegisterIr.Sequence sequence
                ? sequence.steps().stream() : ((DexFlowIr) program).steps();
        var expected = new ArrayList<Event>();
        steps.forEach(step -> {
            var ir = step.instruction();
            int pc = ir.sourceOffset();
            switch (ir.opcode()) {
                case INVOKE -> expected.add(new Event(pc, Kind.CALL, ir.nameHint()));
                case FIELD_LOAD -> expected.add(new Event(pc, Kind.READ, ir.nameHint()));
                case FIELD_STORE -> expected.add(new Event(pc, Kind.WRITE, ir.nameHint()));
                case ARRAY_LENGTH -> expected.add(new Event(pc, Kind.READ, "length"));
                case ARRAY_LOAD -> expected.add(new Event(pc, Kind.INDEX, null));
                default -> arithmetic(expected, pc, step.operator());
            }
        });
        var actual = new ArrayList<Event>();
        collect(body, -1, actual);
        return expected.equals(actual);
    }

    // 写入左侧的字段访问不是一次额外读取. 所有可观察表达式必须留在原指令对应语句中.
    private static void collect(AstNode node, int source, List<Event> events) {
        int pc = node instanceof Statement statement ? statement.sourceOffset() : source;
        if (node instanceof AssignExpr assign && assign.target() instanceof FieldAccessExpr field) {
            if (field.target() != null) {
                collect(field.target(), pc, events);
            }
            if (assign.compoundOp() != null) {
                events.add(new Event(pc, Kind.READ, field.fieldName()));
            }
            collect(assign.value(), pc, events);
            events.add(new Event(pc, Kind.WRITE, field.fieldName()));
            return;
        }
        for (var child : node.children()) {
            collect(child, pc, events);
        }
        switch (node) {
            case InvocationExpr call -> events.add(new Event(pc, Kind.CALL, call.methodName()));
            case FieldAccessExpr field -> events.add(new Event(pc, Kind.READ, field.fieldName()));
            case ArrayAccessExpr ignored -> events.add(new Event(pc, Kind.INDEX, null));
            case BinExpr binary -> arithmetic(events, pc, binary.operator());
            default -> { }
        }
    }

    private static void arithmetic(List<Event> events, int pc, BinaryOperator operator) {
        if (operator == BinaryOperator.DIV || operator == BinaryOperator.REM) {
            events.add(new Event(pc, operator == BinaryOperator.DIV ? Kind.DIVIDE : Kind.REMAINDER, null));
        }
    }
}
