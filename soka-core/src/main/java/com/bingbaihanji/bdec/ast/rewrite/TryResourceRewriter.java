package com.bingbaihanji.bdec.ast.rewrite;

import com.bingbaihanji.bdec.DecompileContext;
import com.bingbaihanji.bdec.ast.AstNode;
import com.bingbaihanji.bdec.ast.CompilationUnit;
import com.bingbaihanji.bdec.ast.TypeDeclaration;
import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.BinExpr;
import com.bingbaihanji.bdec.ast.expr.BinaryOperator;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.InvocationExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.LoopStatement;
import com.bingbaihanji.bdec.ast.stmt.MethodDeclaration;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.SwitchStatement;
import com.bingbaihanji.bdec.ast.stmt.TryStatement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayList;
import java.util.List;

/** 只还原已经验证了主异常, 关闭异常及重抛关系的资源处理器. */
public class TryResourceRewriter implements RewriteRule {

    @Override
    public String name() {return "try-resource";}

    @Override
    public RewriteRuleKind kind() {return RewriteRuleKind.TRY_RESOURCE;}

    @Override
    public CompilationUnit rewrite(CompilationUnit unit, DecompileContext context) {
        List<TypeDeclaration> types = new ArrayList<>();
        for (TypeDeclaration td : unit.types()) {
            types.add(rewriteType(td));
        }
        return new CompilationUnit(unit.packageName(), unit.imports(), types, unit.innerClassNames());
    }

    /**
     * 重写类型声明,遍历所有方法体进行 try-with-resources 模式检测.
     *
     * @param td 待重写的类型声明
     * @return 重写后的类型声明
     */
    private TypeDeclaration rewriteType(TypeDeclaration td) {
        List<AstNode> members = new ArrayList<>();
        for (AstNode m : td.children()) {
            if (m instanceof MethodDeclaration md) {
                members.add(withBody(md, md.body() != null ? rewriteBlock(md.body()) : null));
            } else {
                members.add(m);
            }
        }
        return withMembers(td, members);
    }

    /**
     * 递归重写代码块,对内嵌代码块和 try 语句进行资源检测.
     *
     * @param stmt 待重写的语句
     * @return 重写后的语句
     */
    private Statement rewriteBlock(Statement stmt) {
        if (stmt == null) {
            return null;
        }
        if (stmt instanceof BlockStatement bs) {
            List<Statement> stmts = new ArrayList<>();
            for (Statement s : bs.statements()) {
                stmts.add(rewriteBlock(s));
            }
            return detectTryResource(new BlockStatement(stmts));
        }
        if (stmt instanceof TryStatement ts) {
            TryStatement rewritten = ts.rebuild(
                    rewriteBlock(ts.tryBody()),
                    rewriteCatches(ts.catchClauses()),
                    ts.finallyBody() != null ? rewriteBlock(ts.finallyBody()) : null,
                    ts.resources());
            return foldResourceDeclaredInTryBody(rewritten);
        }
        // 嵌套控制流语句内部同样可能出现 try-with-resources 去糖化形态
        // (如 if/else 分支中的资源声明与 try-finally),须递归进入.
        if (stmt instanceof IfStatement i) {
            return i.derived(new IfStatement(i.condition(),
                    rewriteBlock(i.thenBranch()),
                    i.elseBranch() != null ? rewriteBlock(i.elseBranch()) : null));
        }
        if (stmt instanceof LoopStatement l) {
            Statement body = rewriteBlock(l.body());
            if (body == l.body()) {
                return l;
            }
            return l.derived(new LoopStatement(l.loopKind(), l.initExpr(), l.condition(),
                    l.incrExpr(), body, l.forEachVar(), l.forEachVarType()));
        }
        if (stmt instanceof SwitchStatement sw) {
            List<SwitchStatement.CaseGroup> cases = new ArrayList<>();
            boolean changed = false;
            for (SwitchStatement.CaseGroup cg : sw.cases()) {
                List<Statement> body = new ArrayList<>();
                for (Statement c : cg.body()) {
                    Statement rc = rewriteBlock(c);
                    if (rc != c) {
                        changed = true;
                    }
                    body.add(rc);
                }
                cases.add(new SwitchStatement.CaseGroup(cg.labels(), body, cg.isDefault()));
            }
            return changed ? sw.derived(new SwitchStatement(sw.discriminant(), cases, sw.isExpression())) : sw;
        }
        if (stmt instanceof com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement sy) {
            Statement body = rewriteBlock(sy.body());
            return body != sy.body()
                    ? sy.derived(new com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement(
                    sy.monitorObject(), body)) : sy;
        }
        return stmt;
    }

    // 结构化折叠可能把初始化语句并入保护区, 同样需要验证异常处理器证据.
    private TryStatement foldResourceDeclaredInTryBody(TryStatement ts) {
        if (ts.suppressedResource() == null || !(ts.tryBody() instanceof BlockStatement bs)
                || bs.statements().isEmpty()) {
            return ts;
        }
        var items = bs.statements();
        var resource = asResourceDeclaration(items.getFirst(), items, 0);
        if (!matchesHandler(ts, resource)) {
            return ts;
        }
        return withResource(ts, resource, new BlockStatement(items.subList(1, items.size())));
    }

    /** 递归处理 catch 子句体中的资源形态. */
    private List<TryStatement.CatchClause> rewriteCatches(List<TryStatement.CatchClause> clauses) {
        List<TryStatement.CatchClause> out = new ArrayList<>();
        for (TryStatement.CatchClause cc : clauses) {
            Statement body = rewriteBlock(cc.body());
            out.add(body == cc.body() ? cc
                    : cc.withBody(body));
        }
        return out;
    }

    // 只折叠紧邻的资源声明与受保护体. 空 catch(Throwable) 和普通 finally 不具有抑制语义.
    private Statement detectTryResource(BlockStatement block) {
        List<Statement> items = new ArrayList<>(block.statements());
        for (int i = 0; i + 1 < items.size(); i++) {
            if (!(items.get(i + 1) instanceof TryStatement ts) || ts.suppressedResource() == null) {
                continue;
            }
            var resource = asResourceDeclaration(items.get(i), items, i);
            if (matchesHandler(ts, resource)) {
                items.set(i, withResource(ts, resource, ts.tryBody()));
                items.remove(i + 1);
            }
        }
        return new BlockStatement(items);
    }

    // 仅消费合成处理器的 close, 不删除保护区正文尾部的用户代码.
    private TryStatement withResource(TryStatement ts, TryStatement.Resource resource, Statement body) {
        List<TryStatement.Resource> resources = new ArrayList<>(ts.resources());
        resources.addFirst(resource);
        return foldInnerResources(ts.rebuild(body, ts.catchClauses(), null, resources));
    }

    /**
     * 识别资源声明语句:Type r = new Resource(...) 或 r = new Resource(...).
     *
     * @param s     待识别的语句
     * @param stmts 语句所在列表(用于赋值形式回查声明类型)
     * @param idx   语句在列表中的下标
     * @return 识别出的资源声明,非资源声明返回 {@code null}
     */
    private TryStatement.Resource asResourceDeclaration(Statement s,
                                                        List<Statement> stmts, int idx) {
        JavaType type = null;
        String varName = null;
        Expression initExpr = null;
        if (s instanceof VariableDeclaration vd && vd.initializer() != null) {
            type = vd.type();
            varName = vd.name();
            initExpr = vd.initializer();
        } else if (s instanceof ExpressionStatement es
                && es.expression() instanceof AssignExpr assign
                && assign.target() instanceof VarExpr vx) {
            varName = vx.name();
            initExpr = assign.value();
            // 赋值形式需要回查声明处的类型
            type = findDeclaredType(stmts, varName, idx);
        }
        if (varName == null || type == null || isPrimitiveType(type)) {
            return null;
        }
        // null 初始化的资源变量后续可能在 try 体内赋值(资源在 try 内创建),
        // 不能并入 try(...)——try 资源变量隐式 final 不可重赋值.
        if (isNull(initExpr)) {
            return null;
        }
        return new TryStatement.Resource(type, varName, initExpr);
    }

    /** 基本类型变量不可能是 try-with-resources 资源. */
    private boolean isPrimitiveType(JavaType t) {
        return switch (t.kind()) {
            case BOOLEAN, BYTE, SHORT, CHAR, INT, LONG, FLOAT, DOUBLE, VOID -> true;
            default -> false;
        };
    }

    // 只压平已证明的纯嵌套资源. 不移动正文中的显式 close, 也不跨越 catch/finally 边界.
    private TryStatement foldInnerResources(TryStatement ts) {
        if (ts.resources().isEmpty() || ts.finallyBody() != null || !ts.catchClauses().isEmpty()) {
            return ts;
        }
        var statements = collectStatements(ts.tryBody());
        if (statements.size() != 1 || !(statements.getFirst() instanceof TryStatement inner)
                || inner.resources().isEmpty() || inner.finallyBody() != null || !inner.catchClauses().isEmpty()) {
            return ts;
        }
        List<TryStatement.Resource> resources = new ArrayList<>(ts.resources());
        for (var item : inner.resources()) {
            if (resources.stream().anyMatch(r -> r.varName().equals(item.varName()))) {
                return ts;
            }
            resources.add(item);
        }
        return ts.rebuild(inner.tryBody(), List.of(), null, resources);
    }

    /**
     * 回查变量在本代码块中更早位置声明的类型(用于赋值形式的资源).
     *
     * @param stmts   本代码块的语句列表
     * @param varName 变量名
     * @param before  在该下标之前查找
     * @return 声明类型,未找到返回 null
     */
    private JavaType findDeclaredType(List<Statement> stmts, String varName, int before) {
        for (int j = before - 1; j >= 0; j--) {
            if (stmts.get(j) instanceof VariableDeclaration vd && varName.equals(vd.name())) {
                return vd.type();
            }
        }
        return null;
    }

    // 在字面量归一化前后, null 分别可能是变量占位符或字面量.
    private static boolean isNull(Expression expression) {
        return expression instanceof VarExpr v && "null".equals(v.name())
                || expression instanceof com.bingbaihanji.bdec.ast.expr.LitExpr lit && lit.value() == null;
    }

    // 合成处理器的 AST 只能包含目标资源的 close 或其 null 守卫, 不能吞掉其他 finally 逻辑.
    private boolean matchesHandler(TryStatement ts, TryStatement.Resource resource) {
        if (resource == null || !resource.varName().equals(ts.suppressedResource()) || ts.finallyBody() == null) {
            return false;
        }
        var items = collectStatements(ts.finallyBody());
        if (items.size() != 1) {
            return false;
        }
        var statement = items.getFirst();
        if (statement instanceof IfStatement guard) {
            if (!(guard.condition() instanceof BinExpr test)
                    || !(test.left() instanceof VarExpr v) || !v.name().equals(resource.varName())
                    || !isNull(test.right())) {
                return false;
            }
            boolean positive = test.operator() == BinaryOperator.NE;
            var empty = positive ? guard.elseBranch() : guard.thenBranch();
            if ((!positive && test.operator() != BinaryOperator.EQ)
                    || empty != null && !collectStatements(empty).isEmpty()) {
                return false;
            }
            statement = positive ? guard.thenBranch() : guard.elseBranch();
        }
        if (statement instanceof BlockStatement block && block.statements().size() == 1) {
            statement = block.statements().getFirst();
        }
        return statement instanceof ExpressionStatement es && es.expression() instanceof InvocationExpr call
                && "close".equals(call.methodName()) && call.arguments().isEmpty()
                && call.target() instanceof VarExpr v && resource.varName().equals(v.name());
    }

    /**
     * 将嵌套代码块展平为语句列表.
     *
     * @param s 待展平的语句
     * @return 展平后的语句列表
     */
    private List<Statement> collectStatements(Statement s) {
        if (s instanceof BlockStatement bs) {
            List<Statement> result = new ArrayList<>();
            for (Statement child : bs.statements()) {
                result.addAll(collectStatements(child));
            }
            return result;
        }
        return new ArrayList<>(List.of(s));
    }
}
