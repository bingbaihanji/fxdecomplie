package com.bingbaihanji.bdec.verify;

import com.bingbaihanji.bdec.ast.AstNode;
import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.FieldAccessExpr;
import com.bingbaihanji.bdec.ast.expr.InvocationExpr;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.NewExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.Statement.Origin;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.bytecode.model.ClassFileModel;
import com.bingbaihanji.bdec.bytecode.model.MethodModel;
import com.bingbaihanji.bdec.bytecode.opcode.Opcode;

import java.util.List;

/** 验证同一语句块内连续数组写入能否移回唯一消费点. 不从临时变量名称猜测来源. */
public final class ArrayInlineVerifier {
    // 禁止实例化.
    private ArrayInlineVerifier() {
        throw new AssertionError();
    }

    /** 只接受真实分配, 顺序写入, 单一直接使用且未跨越保护区边界的候选. */
    public static boolean permits(ClassFileModel owner, List<Statement> block, int start, int use) {
        if (owner == null || block == null || start < 0 || use <= start + 1 || use >= block.size()
                || !(block.get(start) instanceof VariableDeclaration decl)
                || !(decl.initializer() instanceof NewExpr array) || !decl.type().equals(array.instantiatedType())
                || decl.origins().size() != 1 || !decl.origins().equals(array.origins())) {
            return false;
        }
        Origin allocation = decl.origins().getFirst();
        if (!owner.internalName().equals(allocation.owner()) || allocation.offset() < 0) {
            return false;
        }
        var method = owner.methods().stream().filter(m -> (m.name() + m.descriptor()).equals(allocation.method()))
                .findFirst().orElse(null);
        if (method == null || method.instructions() == null || !ordered(method, block, start, use, allocation)) {
            return false;
        }
        return directUse(block.get(use), decl.name(), allocation)
                && block.subList(use, block.size()).stream().mapToInt(s -> references(s, decl.name())).sum() == 1;
    }

    // AST 相邻不足以证明安全. 原始指令必须按序, 且不能存在进入初始化中段的路径.
    private static boolean ordered(MethodModel method, List<Statement> block, int start, int use, Origin allocation) {
        int index = start;
        int first = allocation.offset();
        int last = first;
        for (var insn : method.instructions()) {
            if (index > use) {
                break;
            }
            var sources = block.get(index).origins();
            if (sources.size() != 1 || !sameMethod(allocation, sources.getFirst())) {
                return false;
            }
            if (insn.offset() != sources.getFirst().offset()) {
                continue;
            }
            int op = insn.opcode();
            if (index == start && op != Opcode.NEWARRAY.code() && op != Opcode.ANEWARRAY.code()) {
                return false;
            }
            if (index > start && index < use && (op < Opcode.IASTORE.code() || op > Opcode.SASTORE.code())) {
                return false;
            }
            last = insn.offset();
            index++;
        }
        if (index <= use) {
            return false;
        }
        for (var handler : method.exceptionHandlers()) {
            if (inside(handler.startPc(), first, last) || inside(handler.endPc(), first, last)
                    || inside(handler.handlerPc(), first, last)) {
                return false;
            }
        }
        for (var insn : method.instructions()) {
            if (insn.offset() >= first && insn.offset() < last
                    && (insn.jumpTargets().length > 0 || insn.isTerminal())) {
                return false;
            }
            for (int target : insn.jumpTargets()) {
                if (inside(target, first, last)) {
                    return false;
                }
            }
        }
        return true;
    }

    // 首指令也是整个序列的合法入口, 其余入口均会绕过部分操作.
    private static boolean inside(int pc, int first, int last) {
        return first < pc && pc <= last;
    }

    // 不混用内联类、重载或不同方法中的相同偏移.
    private static boolean sameMethod(Origin a, Origin b) {
        return a.owner().equals(b.owner()) && a.method().equals(b.method());
    }

    // 接收者和前置实参会先于内联数组求值, 必须确认它们原本就在分配之前.
    private static boolean directUse(Statement statement, String name, Origin allocation) {
        Expression value = switch (statement) {
            case ExpressionStatement es -> es.expression();
            case VariableDeclaration decl -> decl.initializer();
            case ReturnStatement ret -> ret.value();
            default -> null;
        };
        if (value instanceof AssignExpr assign && assign.compoundOp() == null
                && (assign.target() instanceof VarExpr || assign.target() instanceof FieldAccessExpr field
                && precedes(field.target(), allocation))) {
            value = assign.value();
        }
        if (value instanceof VarExpr var) {
            return name.equals(var.name());
        }
        List<Expression> args;
        if (value instanceof InvocationExpr call && precedes(call.target(), allocation)) {
            args = call.arguments();
        } else if (value instanceof NewExpr creation && precedes(creation.enclosingInstance(), allocation)
                && creation.origins().stream().anyMatch(o -> sameMethod(o, allocation)
                && o.offset() >= 0 && o.offset() < allocation.offset())) {
            args = creation.constructorArgs();
        } else {
            return false;
        }
        for (var arg : args) {
            if (arg instanceof VarExpr var && name.equals(var.name())) {
                return true;
            }
            if (!precedes(arg, allocation)) {
                return false;
            }
        }
        return false;
    }

    // 无来源的复合表达式可能抛异常或写状态, 不允许跨越它移动分配.
    private static boolean precedes(Expression expr, Origin allocation) {
        if (expr == null || expr instanceof LitExpr || expr instanceof VarExpr) {
            return true;
        }
        return !expr.origins().isEmpty() && expr.origins().stream().allMatch(o -> sameMethod(o, allocation)
                && o.offset() >= 0 && o.offset() < allocation.offset());
    }

    /** 统计赋值, 下标, 分支和异常处理器内的全部同名引用. */
    public static int references(AstNode node, String name) {
        if (node instanceof VarExpr var) {
            return name.equals(var.name()) ? 1 : 0;
        }
        int count = 0;
        for (var child : node.children()) {
            count += references(child, name);
        }
        return count;
    }
}
