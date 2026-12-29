package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ast.AstNode;
import com.bingbaihanji.bdec.ast.expr.ArrayAccessExpr;
import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.BinExpr;
import com.bingbaihanji.bdec.ast.expr.FieldAccessExpr;
import com.bingbaihanji.bdec.ast.expr.InvocationExpr;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.BreakStatement;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.SwitchStatement;
import com.bingbaihanji.bdec.model.BinaryOperator;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/** 独立审查有副作用或可能抛异常的求值, 检查事件顺序, 来源和次数. */
final class DexEffectVerifier {
    // 禁止实例化验证工具.
    private DexEffectVerifier() {
        throw new AssertionError();
    }

    /** 区分可观察的求值类型. */
    private enum Kind { CALL, READ, WRITE, INDEX, DIVIDE, REMAINDER }

    /** 保留指令来源, 避免同类事件相互抵消. */
    private record Event(int pc, Kind kind, String member) { }

    /** 共享同一正文的全部标签, default 不占用整数键. */
    private record Labels(Set<Integer> keys, boolean fallback) { }

    // 普通程序沿用词法顺序检查, switch 的独立臂不要求按地址排列.
    static boolean matches(DexRegisterIr.Program program, Statement body) {
        if (program instanceof DexSwitchIr selection) {
            return body instanceof BlockStatement block && matchesSwitch(selection, block);
        }
        Stream<DexRegisterIr.Step> steps = program instanceof DexRegisterIr.Sequence sequence
                ? sequence.steps().stream() : ((DexFlowIr) program).steps();
        var actual = new ArrayList<Event>();
        collect(body, -1, actual);
        return expected(steps).equals(actual);
    }

    // 前缀只执行一次, 判别式和共享返回均不应产生额外事件.
    private static boolean matchesSwitch(DexSwitchIr selection, BlockStatement body) {
        // 共享出口只在 switch 后发射一次, 不能误用布局中最后一臂的返回地址.
        if (selection.join() >= 0 && (body.statements().isEmpty()
                || !(body.statements().getLast() instanceof ReturnStatement tail)
                || tail.sourceOffset() != selection.join())) {
            return false;
        }
        var actual = new ArrayList<Event>();
        boolean found = false;
        for (var statement : body.statements()) {
            if (statement instanceof SwitchStatement branch) {
                if (found || !expected(selection.prefix().stream()).equals(actual)
                        || !matchesArms(selection, branch)) {
                    return false;
                }
                found = true;
                actual.clear();
                collect(branch.discriminant(), branch.sourceOffset(), actual);
            } else {
                collect(statement, -1, actual);
            }
        }
        return found && expected(selection.tail().stream()).equals(actual);
    }

    // 空标签贯穿到下一段正文, 按完整标签集合配对并且每个目标只消费一次.
    private static boolean matchesArms(DexSwitchIr selection, SwitchStatement branch) {
        var remaining = new HashMap<Labels, DexSwitchIr.Arm>();
        for (var arm : selection.arms()) {
            remaining.put(new Labels(Set.copyOf(arm.keys()), arm.fallback()), arm);
        }
        var keys = new HashSet<Integer>();
        boolean fallback = false;
        for (var group : branch.cases()) {
            if (group.isDefault()) {
                if (fallback || !group.labels().isEmpty()) {
                    return false;
                }
                fallback = true;
            } else if (group.labels().isEmpty()) {
                return false;
            }
            for (var label : group.labels()) {
                if (!(label instanceof LitExpr literal) || !(literal.value() instanceof Integer key)
                        || !keys.add(key)) {
                    return false;
                }
            }
            if (group.body().isEmpty()) {
                continue;
            }
            var arm = remaining.remove(new Labels(keys, fallback));
            if (arm == null || !matchesArm(arm, group.body(), group == branch.cases().getLast(), selection.join())) {
                return false;
            }
            keys.clear();
            fallback = false;
        }
        return remaining.isEmpty() && keys.isEmpty() && !fallback;
    }

    // 独立臂不允许贯穿到其他正文, 也不能把事件移到 return 或 break 之后.
    private static boolean matchesArm(DexSwitchIr.Arm arm, List<Statement> body, boolean last, int join) {
        var actual = new ArrayList<Event>();
        // 只有自然到达共享返回的臂可以没有显式出口, 且必须排在最后.
        boolean fallsThrough = arm.exit() == join;
        if (fallsThrough && !last) {
            return false;
        }
        boolean exited = false;
        for (var statement : body) {
            if (exited) {
                return false;
            }
            collect(statement, -1, actual);
            exited = statement instanceof ReturnStatement || statement instanceof BreakStatement;
            if (exited && (statement.sourceOffset() != arm.exit() || arm.jump() != (statement instanceof BreakStatement))) {
                return false;
            }
        }
        return exited != fallsThrough && expected(arm.steps().stream()).equals(actual);
    }

    // 从已解码的指令和运算符提取事件, 不反推原始 DEX 操作码.
    private static List<Event> expected(Stream<DexRegisterIr.Step> steps) {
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
        return expected;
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

    // 整数除余即使结果未使用也可能抛出异常.
    private static void arithmetic(List<Event> events, int pc, BinaryOperator operator) {
        if (operator == BinaryOperator.DIV || operator == BinaryOperator.REM) {
            events.add(new Event(pc, operator == BinaryOperator.DIV ? Kind.DIVIDE : Kind.REMAINDER, null));
        }
    }
}
