package com.bingbaihanji.bdec.verify;

import com.bingbaihanji.bdec.ast.expr.BinExpr;
import com.bingbaihanji.bdec.ast.expr.CondExpr;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.UnExpr;
import com.bingbaihanji.bdec.model.UnaryOperator;
import com.bingbaihanji.bdec.type.JavaType;

/** 保守判断省略条件求值是否会丢失可观察行为, 包括隐式拆箱和异常. */
public final class ExpressionEffects {

    // 禁止实例化.
    private ExpressionEffects() {
        throw new AssertionError();
    }

    /** 仅接受可从节点本身证明安全的基本类型布尔条件, 无法证明时保留原求值. */
    public static boolean isDiscardableCondition(Expression condition) {
        if (condition == null
                || condition.inferredType() != null && !JavaType.BOOLEAN.equals(condition.inferredType())) {
            return false;
        }
        // VarExpr 也能表示静态字段, 仅凭推断类型无法证明是局部变量读取.
        return switch (condition) {
            case LitExpr literal -> JavaType.BOOLEAN.equals(literal.type()) && literal.value() instanceof Boolean;
            case UnExpr unary -> unary.operator() == UnaryOperator.NOT && isDiscardableCondition(unary.operand());
            case BinExpr binary -> isDiscardableComparisonOrLogic(binary);
            case CondExpr ternary -> isDiscardableCondition(ternary.condition())
                    && isDiscardableCondition(ternary.trueExpr()) && isDiscardableCondition(ternary.falseExpr());
            default -> false;
        };
    }

    // 按运算符校验两侧操作数, 不因结果为 boolean 就忽略子表达式的求值.
    private static boolean isDiscardableComparisonOrLogic(BinExpr binary) {
        Expression left = binary.left();
        Expression right = binary.right();
        return switch (binary.operator()) {
            case AND, OR, BIT_AND, BIT_OR, BIT_XOR -> isDiscardableCondition(left) && isDiscardableCondition(right);
            case EQ, NE -> (isDiscardableCondition(left) && isDiscardableCondition(right))
                    || (isNumericLiteral(left) && isNumericLiteral(right));
            case LT, LE, GT, GE -> isNumericLiteral(left) && isNumericLiteral(right);
            case null, default -> false;
        };
    }

    // 只接受值与基本类型一致的数值字面量, 不递归放行除余, 强转或其他运算.
    private static boolean isNumericLiteral(Expression expression) {
        if (!(expression instanceof LitExpr literal) || literal.type() == null
                || literal.inferredType() != null && !literal.type().equals(literal.inferredType())) {
            return false;
        }
        return switch (literal.type().kind()) {
            case BYTE -> literal.value() instanceof Byte;
            case SHORT -> literal.value() instanceof Short;
            case CHAR -> literal.value() instanceof Character;
            case INT -> literal.value() instanceof Integer;
            case LONG -> literal.value() instanceof Long;
            case FLOAT -> literal.value() instanceof Float;
            case DOUBLE -> literal.value() instanceof Double;
            case null, default -> false;
        };
    }
}
