package com.bingbaihanji.bdec.ast.stmt;

import com.bingbaihanji.bdec.ast.AstKind;
import com.bingbaihanji.bdec.ast.AstNode;
import com.bingbaihanji.bdec.ast.AstVisitor;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.List;

/**
 * try-catch-finally 语句节点,表示 Java 中的异常处理结构.
 *
 * <p>包含 try 体,catch 子句列表和可选的 finally 体.
 * 每个 catch 子句由 {@link CatchClause} record 表示.
 */
public final class TryStatement extends Statement {

    /** try 块体语句 */
    private final Statement tryBody;

    /** catch 子句列表 */
    private final List<CatchClause> catchClauses;

    /** finally 块体语句,可为 null 表示无 finally 块 */
    private final Statement finallyBody;

    /** try-with-resources 资源声明列表(可为空) */
    private final List<Resource> resources;

    // 仅记录经异常表验证的资源名, 不能由普通 finally 中的 close 调用推断.
    private final String suppressedResource;

    /**
     * 构造一个 try 语句(无资源).
     *
     * @param tryBody       try 块体
     * @param catchClauses  catch 子句列表
     * @param finallyBody   finally 块体,可为 null
     */
    public TryStatement(Statement tryBody, List<CatchClause> catchClauses, Statement finallyBody) {
        this(tryBody, catchClauses, finallyBody, List.of());
    }

    /**
     * 构造一个 try 语句(含 try-with-resources 资源).
     *
     * @param tryBody       try 块体
     * @param catchClauses  catch 子句列表
     * @param finallyBody   finally 块体,可为 null
     * @param resources     资源声明列表
     */
    public TryStatement(Statement tryBody, List<CatchClause> catchClauses, Statement finallyBody,
                        List<Resource> resources) {
        this(tryBody, catchClauses, finallyBody, resources, null);
    }

    /** 保留合成处理器的异常抑制证据, 供结构重写验证. */
    public TryStatement(Statement tryBody, List<CatchClause> catchClauses, Statement finallyBody,
                        List<Resource> resources, String suppressedResource) {
        this.suppressedResource = suppressedResource;
        this.tryBody = tryBody;
        this.catchClauses = catchClauses != null ? List.copyOf(catchClauses) : List.of();
        this.finallyBody = finallyBody;
        this.resources = resources != null ? List.copyOf(resources) : List.of();
    }

    /** 重建 try 时保留仍在输出的 finally 处理器入口. */
    public TryStatement rebuild(Statement body, List<CatchClause> catches, Statement cleanup, List<Resource> items) {
        var result = new TryStatement(body, catches, cleanup, items, cleanup == null ? null : suppressedResource);
        // 仅保留仍然存在的 finally 入口, 不将它移到资源声明行.
        return cleanup == null ? result : derived(result);
    }

    /** 返回受抑制异常处理器保护的资源名. */
    public String suppressedResource() {return suppressedResource;}

    /** 返回 try 正文. */
    public Statement tryBody() {return tryBody;}

    /** @return catch 子句列表(不可变) */
    public List<CatchClause> catchClauses() {return catchClauses;}

    /** @return finally 块体语句,可为 null */
    public Statement finallyBody() {return finallyBody;}

    /** @return try-with-resources 资源声明列表(不可变) */
    public List<Resource> resources() {return resources;}

    @Override
    public AstKind kind() {return AstKind.TRY;}

    @Override
    public List<AstNode> children() {
        List<AstNode> kids = new java.util.ArrayList<>();
        kids.add(tryBody);
        for (CatchClause cc : catchClauses) {
            kids.add(cc.body());
        }
        if (finallyBody != null) {
            kids.add(finallyBody);
        }
        return kids;
    }

    @Override
    public <R, C> R accept(AstVisitor<R, C> v, C c) {return v.visitStatement(this, c);}

    /**
     * 单个 catch 子句:异常类型名称,变量名称和子句体.
     */
    public record CatchClause(String exceptionType, String varName, Statement body, List<Origin> origins) {
        /** 保留旧构造入口, 合成 catch 不声明真实处理器地址. */
        public CatchClause(String exceptionType, String varName, Statement body) {
            this(exceptionType, varName, body, List.of());
        }

        /** 处理器入口独立于正文, 空 catch 也可定位. */
        public CatchClause {
            origins = List.copyOf(origins);
        }

        /** 重写正文时保留异常表对应的入口. */
        public CatchClause withBody(Statement replacement) {
            return new CatchClause(exceptionType, varName, replacement, origins);
        }
    }

    /**
     * try-with-resources 的单个资源声明:{@code Type varName = init}.
     */
    public record Resource(JavaType type, String varName, Expression init) {}
}
