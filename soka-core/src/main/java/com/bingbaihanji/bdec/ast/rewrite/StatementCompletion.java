package com.bingbaihanji.bdec.ast.rewrite;

import com.bingbaihanji.bdec.ast.AstKind;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.BreakStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.LoopStatement;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.SwitchStatement;
import com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement;
import com.bingbaihanji.bdec.ast.stmt.ThrowStatement;
import com.bingbaihanji.bdec.ast.stmt.TryStatement;

import java.util.List;

/** 判断语句能否正常完成, 区分 switch 中的贯穿和退出路径. */
final class StatementCompletion {

    // 禁止实例化.
    private StatementCompletion() {
        throw new AssertionError();
    }

    /**
     * 语句是否可能正常执行到末尾(保守判断,用于决定是否补默认 return).
     *
     * @param s 待判断的语句
     * @return 若控制流可能从语句末尾流出返回 {@code true}
     */
    static boolean mayCompleteNormally(Statement s) {
        if (s == null) {
            return true;
        }
        if (s instanceof ReturnStatement || s instanceof ThrowStatement
                || s instanceof BreakStatement || s.kind() == AstKind.CONTINUE) {
            return false;
        }
        if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                if (!mayCompleteNormally(c)) {
                    return false;
                }
            }
            return true;
        }
        if (s instanceof IfStatement i) {
            if (mayCompleteNormally(i.thenBranch())) {
                return true;
            }
            return i.elseBranch() == null || mayCompleteNormally(i.elseBranch());
        }
        if (s instanceof TryStatement t) {
            if (t.finallyBody() != null && !mayCompleteNormally(t.finallyBody())) {
                return false;
            }
            boolean tryMay = mayCompleteNormally(t.tryBody());
            if (tryMay) {
                return true;
            }
            for (var cc : t.catchClauses()) {
                if (mayCompleteNormally(cc.body())) {
                    return true;
                }
            }
            return false;
        }
        if (s instanceof SynchronizedStatement sy) {
            return mayCompleteNormally(sy.body());
        }
        if (s instanceof LoopStatement l) {
            if ((l.loopKind() == LoopStatement.LoopKind.WHILE
                    || l.loopKind() == LoopStatement.LoopKind.DO_WHILE)
                    && l.condition() instanceof LitExpr lit
                    && Boolean.TRUE.equals(lit.value()) && !containsBreak(l.body())) {
                return false; // while(true) 无 break 不会正常完成
            }
            return true;
        }
        if (s instanceof SwitchStatement sw) {
            return switchMayCompleteNormally(sw);
        }
        return true;
    }

    /** 语句(含嵌套块/if)中是否含 break. */
    static boolean containsBreak(Statement s) {
        if (s instanceof BreakStatement) {
            return true;
        }
        if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                if (containsBreak(c)) {
                    return true;
                }
            }
        } else if (s instanceof IfStatement i) {
            return containsBreak(i.thenBranch())
                    || (i.elseBranch() != null && containsBreak(i.elseBranch()));
        }
        return false;
    }

    /** 语句在 switch case 内的控制流:是否贯穿到后续语句 / 是否以 break 完成 switch. */
    private record SwitchFlow(boolean fallsThrough, boolean completesSwitch) {}

    /** switch 语句是否可能正常完成(逐组模拟贯穿/break/return). */
    private static boolean switchMayCompleteNormally(SwitchStatement sw) {
        List<SwitchStatement.CaseGroup> cases = sw.cases();
        boolean hasDefault = false;
        int n = cases.size();
        boolean[] entryCompletes = new boolean[n];
        boolean next = true; // 最后一组贯穿到末尾时, switch 正常完成
        for (int i = n - 1; i >= 0; i--) {
            var cg = cases.get(i);
            if (cg.isDefault()) {
                hasDefault = true;
            }
            SwitchFlow f = switchFlowOfBlock(cg.body());
            entryCompletes[i] = f.completesSwitch() || (f.fallsThrough() && next);
            next = entryCompletes[i];
        }
        if (!hasDefault) {
            return true;
        }
        for (boolean b : entryCompletes) {
            if (b) {
                return true;
            }
        }
        return false;
    }

    // 只合并可达语句的 break 路径, 不能贯穿时停止扫描.
    private static SwitchFlow switchFlowOfBlock(List<Statement> stmts) {
        boolean falls = true;
        boolean completes = false;
        for (Statement c : stmts) {
            if (!falls) {
                break;
            }
            SwitchFlow f = switchFlowOf(c);
            completes |= f.completesSwitch();
            falls = f.fallsThrough();
        }
        return new SwitchFlow(falls, completes);
    }

    // 区分继续执行后续语句和通过 break 退出当前 switch 的路径.
    private static SwitchFlow switchFlowOf(Statement s) {
        if (s == null) {
            return new SwitchFlow(true, false);
        }
        if (s instanceof ReturnStatement || s instanceof ThrowStatement) {
            return new SwitchFlow(false, false);
        }
        if (s instanceof BreakStatement) {
            return new SwitchFlow(false, true);
        }
        if (s.kind() == AstKind.CONTINUE) {
            return new SwitchFlow(false, false);
        }
        if (s instanceof BlockStatement bs) {
            return switchFlowOfBlock(bs.statements());
        }
        if (s instanceof IfStatement i) {
            SwitchFlow t = switchFlowOf(i.thenBranch());
            SwitchFlow e = i.elseBranch() != null
                    ? switchFlowOf(i.elseBranch()) : new SwitchFlow(true, false);
            return new SwitchFlow(t.fallsThrough() || e.fallsThrough(),
                    t.completesSwitch() || e.completesSwitch());
        }
        if (s instanceof TryStatement t) {
            SwitchFlow tf = switchFlowOf(t.tryBody());
            boolean falls = tf.fallsThrough();
            boolean completes = tf.completesSwitch();
            for (var cc : t.catchClauses()) {
                SwitchFlow cf = switchFlowOf(cc.body());
                falls |= cf.fallsThrough();
                completes |= cf.completesSwitch();
            }
            if (t.finallyBody() != null) {
                SwitchFlow ff = switchFlowOf(t.finallyBody());
                if (!ff.fallsThrough()) {
                    return new SwitchFlow(false, ff.completesSwitch());
                }
            }
            return new SwitchFlow(falls, completes);
        }
        return new SwitchFlow(true, false);
    }
}
