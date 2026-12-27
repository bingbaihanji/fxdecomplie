package com.bingbaihanji.bdec.ast.rewrite;

import com.bingbaihanji.bdec.ast.expr.InvocationExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.TryStatement;

/** 识别 javac 展开 try-with-resources 后残留的异常清理块. */
final class ResourceCleanupMatcher {

    // 禁止实例化.
    private ResourceCleanupMatcher() {
        throw new AssertionError();
    }

    /**
     * 判断语句是否为 javac try-with-resources 异常路径泄漏的清理块
     * (仅含 close/addSuppressed,且至少包含一次 addSuppressed).
     *
     * @param s 待判断的语句
     * @return 若为泄漏清理块返回 {@code true}
     */
    static boolean isLeakedTryResourceCleanup(Statement s) {
        return s != null && containsAddSuppressed(s) && isCleanupOnlyStmt(s);
    }

    /** 语句(含嵌套结构)是否仅由 close/addSuppressed 调用组成. */
    private static boolean isCleanupOnlyStmt(Statement s) {
        if (s == null) {
            return true;
        }
        if (s instanceof BlockStatement bs) {
            if (bs.statements().isEmpty()) {
                return false;
            }
            for (Statement c : bs.statements()) {
                if (!isCleanupOnlyStmt(c)) {
                    return false;
                }
            }
            return true;
        }
        if (s instanceof ExpressionStatement es && es.expression() instanceof InvocationExpr inv) {
            return "close".equals(inv.methodName()) || "addSuppressed".equals(inv.methodName());
        }
        if (s instanceof IfStatement i) {
            return isCleanupOnlyStmt(i.thenBranch())
                    && (i.elseBranch() == null || isCleanupOnlyStmt(i.elseBranch()));
        }
        if (s instanceof TryStatement t) {
            if (t.resources() != null && !t.resources().isEmpty()) {
                return false;
            }
            boolean bodyOk = t.tryBody() == null || isCleanupOnlyStmt(t.tryBody());
            boolean catchOk = true;
            for (var c : t.catchClauses()) {
                Statement cb = c.body();
                boolean empty = cb == null
                        || (cb instanceof BlockStatement b2 && b2.statements().isEmpty());
                if (!empty && !isCleanupOnlyStmt(cb)) {
                    catchOk = false;
                    break;
                }
            }
            boolean finOk = t.finallyBody() == null || isCleanupOnlyStmt(t.finallyBody());
            return bodyOk && catchOk && finOk;
        }
        return false;
    }

    /** 语句(含嵌套块/if/try)中是否包含 addSuppressed 调用. */
    private static boolean containsAddSuppressed(Statement s) {
        if (s == null) {
            return false;
        }
        if (s instanceof ExpressionStatement es && es.expression() instanceof InvocationExpr inv) {
            return "addSuppressed".equals(inv.methodName());
        }
        if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                if (containsAddSuppressed(c)) {
                    return true;
                }
            }
            return false;
        }
        if (s instanceof IfStatement i) {
            return containsAddSuppressed(i.thenBranch())
                    || containsAddSuppressed(i.elseBranch());
        }
        if (s instanceof TryStatement t) {
            if (containsAddSuppressed(t.tryBody())) {
                return true;
            }
            for (var c : t.catchClauses()) {
                if (containsAddSuppressed(c.body())) {
                    return true;
                }
            }
            return containsAddSuppressed(t.finallyBody());
        }
        return false;
    }
}
