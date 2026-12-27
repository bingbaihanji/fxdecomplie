package com.bingbaihanji.bdec.ast.rewrite;

import com.bingbaihanji.bdec.DecompileContext;
import com.bingbaihanji.bdec.ast.AstNode;
import com.bingbaihanji.bdec.ast.CompilationUnit;
import com.bingbaihanji.bdec.ast.TypeDeclaration;
import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.BinExpr;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.FieldAccessExpr;
import com.bingbaihanji.bdec.ast.expr.InvocationExpr;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.NewExpr;
import com.bingbaihanji.bdec.ast.expr.UnExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.BreakStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.LoopStatement;
import com.bingbaihanji.bdec.ast.stmt.MethodDeclaration;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.ThrowStatement;
import com.bingbaihanji.bdec.ast.stmt.TryStatement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.type.TypeKind;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 源码清理重写器,作为最小安全网修复反编译产生的编译错误.
 * <p>
 * 仅修复会导致编译错误的模式,包括:
 * </p>
 * <ol>
 *   <li>包装在 return 语句中的 void 方法调用 —— 拆分为独立调用加默认值返回</li>
 *   <li>同一作用域内的重复变量声明 —— 转换为赋值语句</li>
 *   <li>未声明的局部变量 —— 使用安全的默认值自动声明,避免字段遮蔽</li>
 * </ol>
 */
public class SourceCleanup implements RewriteRule {

    /** 当前编译单元已导入的类简单名(含小写包外类名,如 opencv_core/opencv_imgproc),
     *  自动补声明兜底时不得把它们误当未声明局部变量. */
    private Set<String> importedTypeNames = Set.of();

    /** SourceCleanup 兜底分级. */
    private enum FallbackLevel {
        /** 仅保证可编译的安全网(可能改语义,如默认值补声明). */
        COMPILE_SAFETY_NET("compile-safety-net"),
        /** 依据模式还原源码意图的语义修复(如作用域提升/模式三元还原). */
        SEMANTIC_REPAIR("semantic-repair");

        private final String tag;

        FallbackLevel(String tag) {this.tag = tag;}
    }

    /** 当前正在清理的方法上下文与兜底统计(每次 rewrite 由单个线程使用). */
    private DecompileContext activeCtx;
    private String activeMethod;
    private final Map<String, Integer> fallbackCounts = new java.util.LinkedHashMap<>();
    private final Map<String, FallbackLevel> fallbackLevels = new HashMap<>();

    /**
     * 上报一条兜底/修复 warning 并计入当前方法的统计.
     *
     * @param level 兜底级别
     * @param rule  规则名(短横线标识)
     * @param detail 细节(可为 null)
     */
    private void reportFallback(FallbackLevel level, String rule, String detail) {
        String method = activeMethod != null ? " (method " + activeMethod + ")" : "";
        if (activeCtx != null) {
            activeCtx.reportWarning("source-cleanup[" + level.tag + "] " + rule + method
                    + (detail != null && !detail.isEmpty() ? ": " + detail : ""));
        }
        fallbackLevels.put(rule, level);
        fallbackCounts.merge(rule, 1, Integer::sum);
    }

    /** 输出当前方法的兜底统计摘要(无兜底时不输出). */
    private void flushFallbackSummary() {
        if (fallbackCounts.isEmpty()) {
            return;
        }
        int safety = 0;
        int semantic = 0;
        StringBuilder detail = new StringBuilder();
        for (var e : fallbackCounts.entrySet()) {
            FallbackLevel lv = fallbackLevels.get(e.getKey());
            if (lv == FallbackLevel.SEMANTIC_REPAIR) {
                semantic += e.getValue();
            } else {
                safety += e.getValue();
            }
            if (detail.length() > 0) {
                detail.append(", ");
            }
            detail.append(e.getKey()).append('=').append(e.getValue());
        }
        String method = activeMethod != null ? " (method " + activeMethod + ")" : "";
        if (activeCtx != null) {
            activeCtx.reportWarning("source-cleanup summary" + method
                    + ": compile-safety-net=" + safety + ", semantic-repair=" + semantic
                    + " [" + detail + "]");
        }
        fallbackCounts.clear();
        fallbackLevels.clear();
    }

    private boolean isTypeLikeName(String name) {
        return SourceCleanupSupport.looksLikeClassName(name)
                || SourceCleanupSupport.isTypeName(name)
                || importedTypeNames.contains(name);
    }

    /**
     * clone 方法修复:字节码 invokespecial Object.clone 被还原成 this.clone()
     * (递归死循环),应改 super.clone();且原方法始终 return clone,嵌套 if
     * 结构化后 return 被困在最内层,缺失返回语句.
     */
    private static Statement fixClone(Statement body) {
        // 1. this.clone() → super.clone()
        body = new CloneCallRewriter().transformStmt(body);
        // 2. 方法体可能是 BlockStatement 包裹单条 try
        Statement inner = body;
        if (inner instanceof BlockStatement wrap && wrap.statements().size() == 1) {
            inner = wrap.statements().getFirst();
        }
        // 3. try 体内嵌套 if 的 return 提升到 try 体末尾(缺失返回)
        if (inner instanceof TryStatement t && t.tryBody() instanceof BlockStatement tb) {
            List<Statement> stmts = new ArrayList<>(tb.statements());
            ReturnStatement ret = extractNestedReturn(stmts);
            if (ret != null && ret.value() != null) {
                stmts.add(ret);
            }
            // 4. catch 重抛检查异常(如 CNSE)而方法未声明 throws →
            //    throw new AssertionError(e)(clone 经典模式,免 throws 声明)
            List<TryStatement.CatchClause> catches = new java.util.ArrayList<>();
            for (var c : t.catchClauses()) {
                Statement cb = c.body();
                if (cb instanceof BlockStatement cb2 && cb2.statements().size() == 1
                        && cb2.statements().getFirst() instanceof ThrowStatement ts
                        && ts.expression() instanceof VarExpr v
                        && v.name().equals(c.varName())) {
                    Expression err = new com.bingbaihanji.bdec.ast.expr.NewExpr(
                            JavaType.classType("java/lang/AssertionError"),
                            List.of(), List.of(new VarExpr(c.varName())));
                    cb = new BlockStatement(List.of(new ThrowStatement(err)));
                }
                catches.add(c.withBody(cb));
            }
            TryStatement newTry = t.rebuild(new BlockStatement(stmts),
                    catches, t.finallyBody(), t.resources());
            return inner == body ? newTry
                    : new BlockStatement(java.util.List.of(newTry));
        }
        return body;
    }

    /** 从语句列表(含嵌套 if/块)中提取末尾的 return 并从原处移除. */
    private static ReturnStatement extractNestedReturn(List<Statement> stmts) {
        for (int i = stmts.size() - 1; i >= 0; i--) {
            Statement s = stmts.get(i);
            if (s instanceof ReturnStatement rs) {
                stmts.remove(i);
                return rs;
            }
            if (s instanceof IfStatement ifSt) {
                List<Statement> inner = ifSt.thenBranch() instanceof BlockStatement b2
                        ? new ArrayList<>(b2.statements())
                        : new ArrayList<>(List.of(ifSt.thenBranch()));
                ReturnStatement found = extractNestedReturn(inner);
                if (found != null) {
                    Statement newThen = inner.size() == 1 ? inner.get(0) : new BlockStatement(inner);
                    stmts.set(i, ifSt.derived(new IfStatement(ifSt.condition(), newThen, ifSt.elseBranch())));
                    return found;
                }
                if (ifSt.elseBranch() != null) {
                    List<Statement> els = ifSt.elseBranch() instanceof BlockStatement b3
                            ? new ArrayList<>(b3.statements())
                            : new ArrayList<>(List.of(ifSt.elseBranch()));
                    ReturnStatement efound = extractNestedReturn(els);
                    if (efound != null) {
                        Statement newElse = els.size() == 1 ? els.get(0) : new BlockStatement(els);
                        stmts.set(i, ifSt.derived(new IfStatement(ifSt.condition(), ifSt.thenBranch(), newElse)));
                        return efound;
                    }
                }
            }
        }
        return null;
    }

    /** 分支是否为空(空 BlockStatement 或空块). */
    private static boolean isEmptyBranch(Statement s) {
        return s == null || (s instanceof BlockStatement bs && bs.statements().isEmpty());
    }

    /** 移除空 if-else(then/else 均空且条件无副作用)与空 if(无 else). */
    private static List<Statement> removeEmptyIfs(List<Statement> stmts) {
        List<Statement> out = new ArrayList<>();
        for (Statement s : stmts) {
            if (s instanceof IfStatement i
                    && isEmptyBranch(i.thenBranch())
                    && (i.elseBranch() == null || isEmptyBranch(i.elseBranch()))
                    && isSideEffectFreeExpr(i.condition())) {
                continue; // 空 if-else,丢弃
            }
            out.add(s);
        }
        return out;
    }

    /** 表达式是否无副作用(读操作/字面量/变量/比较等). */
    private static boolean isSideEffectFreeExpr(Expression e) {
        if (e instanceof LitExpr || e instanceof VarExpr) {
            return true;
        }
        if (e instanceof BinExpr b) {
            return isSideEffectFreeExpr(b.left()) && isSideEffectFreeExpr(b.right());
        }
        if (e instanceof UnExpr u) {
            return isSideEffectFreeExpr(u.operand());
        }
        if (e instanceof com.bingbaihanji.bdec.ast.expr.CastExpr ce) {
            return isSideEffectFreeExpr(ce.operand());
        }
        if (e instanceof com.bingbaihanji.bdec.ast.expr.CondExpr cn) {
            return isSideEffectFreeExpr(cn.condition())
                    && isSideEffectFreeExpr(cn.trueExpr())
                    && isSideEffectFreeExpr(cn.falseExpr());
        }
        if (e instanceof FieldAccessExpr) {
            return true; // 字段读
        }
        if (e instanceof com.bingbaihanji.bdec.ast.expr.InstanceOfExpr io) {
            return isSideEffectFreeExpr(io.operand());
        }
        if (e instanceof com.bingbaihanji.bdec.ast.expr.ArrayAccessExpr aa) {
            return isSideEffectFreeExpr(aa.array()) && isSideEffectFreeExpr(aa.index());
        }
        return false; // InvocationExpr/new 等可能有副作用
    }

    /** 语句(含嵌套块/if)中是否含 break. */
    private static boolean containsBreak(Statement s) {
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

    /** 把语句中的 break 替换为 {@code return value}(递归嵌套块/if/循环). */
    private static Statement replaceBreaksWithReturn(Statement s, Expression value) {
        if (s instanceof BreakStatement) {
            return new ReturnStatement(value);
        }
        if (s instanceof BlockStatement bs) {
            List<Statement> ns = new ArrayList<>();
            for (Statement c : bs.statements()) {
                ns.add(replaceBreaksWithReturn(c, value));
            }
            return new BlockStatement(ns);
        }
        if (s instanceof IfStatement i) {
            Statement then = replaceBreaksWithReturn(i.thenBranch(), value);
            Statement els = i.elseBranch() != null
                    ? replaceBreaksWithReturn(i.elseBranch(), value) : null;
            return i.derived(new IfStatement(i.condition(), then, els));
        }
        if (s instanceof LoopStatement l) {
            Statement newBody = replaceBreaksWithReturn(l.body(), value);
            // 此处循环恒为 WHILE(repairBreakLoopReturn 限定),保留 condition
            return l.derived(new LoopStatement(l.loopKind(), l.condition(), newBody));
        }
        return s;
    }

    @Override
    public String name() {return "source-cleanup";}

    @Override
    public CompilationUnit rewrite(CompilationUnit unit, DecompileContext ctx) {
        Set<String> imported = new HashSet<>();
        for (String imp : unit.imports()) {
            if (imp == null) {
                continue;
            }
            int dot = imp.lastIndexOf('.');
            imported.add(dot >= 0 ? imp.substring(dot + 1) : imp);
        }
        importedTypeNames = imported;
        // 收集 record 组件名(作为字段名防止自动声明时遮蔽)
        Set<String> extraFields = new HashSet<>();
        if (ctx.classFile() != null) {
            for (var rc : ctx.classFile().recordComponents()) {
                if (rc.name() != null) {
                    extraFields.add(rc.name());
                }
            }
        }
        List<TypeDeclaration> types = new ArrayList<>();
        for (TypeDeclaration td : unit.types()) {
            types.add(cleanupType(td, extraFields, ctx));
        }
        return new CompilationUnit(unit.packageName(), unit.imports(), types, unit.innerClassNames());
    }

    /**
     * 清理单个类型声明中的所有方法体,修复常见的编译错误模式.
     *
     * @param td          待清理的类型声明
     * @param extraFields 需视为已声明的额外字段名(如 record 组件名)
     * @param ctx         反编译上下文,用于上报兜底警告,可为 null
     * @return 清理后的类型声明
     */
    private TypeDeclaration cleanupType(TypeDeclaration td, Set<String> extraFields,
                                        DecompileContext ctx) {
        Set<String> fieldNames = SourceCleanupSupport.collectFieldNames(td);
        fieldNames.addAll(extraFields); // 添加 record 组件名
        fieldNames.addAll(collectInheritedFieldNames(ctx)); // 父类继承字段(字段读取发射为裸名)
        List<AstNode> members = new ArrayList<>();
        for (AstNode m : td.children()) {
            if (m instanceof MethodDeclaration md && md.body() != null) {
                // AstBuilder 将静态初始化器 <clinit> 的方法名解析为 null
                // (输出为 static {} 块);警告上下文仍需区分方法,回退为 "<clinit>",
                // 避免 reportFallback 丢失方法名.
                String displayName = md.name() != null && !md.name().isEmpty()
                        ? md.name() : "<clinit>";
                activeCtx = ctx;
                activeMethod = displayName;
                fallbackCounts.clear();
                fallbackLevels.clear();
                boolean nonVoid = md.returnType() != null
                        && md.returnType().kind() != TypeKind.VOID;
                Set<String> paramNames = new HashSet<>(java.util.Arrays.asList(md.parameterNames()));
                // 预清理 try-with-resources 去糖化残留:泄漏的 close/addSuppressed 清理块,
                // 以及 try 体内声明但 try 之后仍被引用的局部变量提升.
                Statement pre = cleanupResourceArtifacts(md.body());
                pre = uniquifyCatchVariables(pre, new HashSet<>());
                Statement body = fix(pre, nonVoid, md.returnType(), fieldNames, paramNames,
                        ctx, displayName);
                // 兜底:非 void 方法末尾仍可能正常完成(结构化/重写丢失尾部 return,
                // 如共享 return 汇合块未被归入任何分支)——补默认值 return 保证可编译.
                if (nonVoid && body != null && mayCompleteNormally(body)) {
                    Expression dflt = defaultVal(md.returnType());
                    ReturnStatement ret = new ReturnStatement(dflt);
                    List<Statement> bs = body instanceof BlockStatement b
                            ? new ArrayList<>(b.statements()) : new ArrayList<>(List.of(body));
                    bs.add(ret);
                    body = new BlockStatement(bs);
                    reportFallback(FallbackLevel.COMPILE_SAFETY_NET,
                            "missing-return", "appended default return");
                }
                // 构造器:super()/this() 必须为首句(JLS 8.8.7.1).
                // javac 对捕获局部变量的局部类会在 super() 之前发射 val$X
                // 赋值(字节码合法,源码非法),忠实还原会编译失败.
                if (md.name() != null && md.name().equals(td.simpleName())) {
                    body = fixConstructorSuperOrder(body);
                }
                // clone 方法:this.clone() → super.clone()(字节码 invokespecial
                // 还原成 this 调用,递归死循环)+ 嵌套 if 内 return 提升(缺失返回).
                if (md.name() != null && "clone".equals(md.name())) {
                    body = fixClone(body);
                }
                flushFallbackSummary();
                activeCtx = null;
                activeMethod = null;
                members.add(withBody(md, body));
            } else {
                members.add(m);
            }
        }
        return withMembers(td, members);
    }

    /**
     * 收集父类链上的字段名.
     *
     * <p>字段读取在实例方法中发射为裸字段名(VarExpr),若当前类继承的字段
     * 不在本类声明集合中,自动补声明兜底会把它们误当未声明局部变量.</p>
     */
    private static Set<String> collectInheritedFieldNames(DecompileContext ctx) {
        Set<String> names = new HashSet<>();
        if (ctx == null || ctx.classFile() == null) {
            return names;
        }
        Set<String> visited = new HashSet<>();
        String superName = ctx.classFile().superInternalName();
        while (superName != null && !superName.isEmpty() && visited.add(superName)) {
            byte[] bytes = ctx.loadClassBytes(superName);
            if (bytes == null) {
                break;
            }
            try {
                var sc = new com.bingbaihanji.bdec.bytecode.parser.ClassFileReader()
                        .read(superName, bytes);
                for (var f : sc.fields()) {
                    if (f.name() != null) {
                        names.add(f.name());
                    }
                }
                superName = sc.superInternalName();
            } catch (Exception e) {
                break;
            }
        }
        return names;
    }

    /**
     * 预清理 try-with-resources 去糖化残留.
     *
     * <p>javac 将 try-with-resources 降级为嵌套 try/catch-all/finally 后,
     * 结构化阶段可能遗留两类编译错误源头:</p>
     * <ol>
     *   <li>仅由 close/addSuppressed 组成的异常路径清理块(引用已并入 try(...) 或
     *       作用域外的资源变量),需删除;</li>
     *   <li>try 体内声明但 try 之后仍被引用的局部变量(如合成返回值临时变量),
     *       其声明须提升到 try 之前,避免后续引用触发 {@code int varN = 0} 误补.</li>
     * </ol>
     *
     * @param s 待清理的语句
     * @return 清理后的语句
     */
    private Statement cleanupResourceArtifacts(Statement s) {
        if (s == null) {
            return null;
        }
        if (s instanceof BlockStatement bs) {
            List<Statement> stmts = new ArrayList<>();
            for (Statement c : bs.statements()) {
                // 先按原始语句判断是否为泄漏清理块——递归清理会剥掉其
                // finally 中的 addSuppressed,使后续判断误以为不是清理块.
                if (isLeakedTryResourceCleanup(c)) {
                    reportFallback(FallbackLevel.SEMANTIC_REPAIR,
                            "leaked-try-resource-cleanup", null);
                    continue;
                }
                Statement rc = cleanupResourceArtifacts(c);
                if (rc != null) {
                    stmts.add(rc);
                }
            }
            return new BlockStatement(hoistTryDeclarations(stmts));
        }
        if (s instanceof TryStatement t) {
            Statement tryBody = cleanupResourceArtifacts(t.tryBody());
            List<TryStatement.CatchClause> cc = new ArrayList<>();
            for (var c : t.catchClauses()) {
                cc.add(c.withBody(cleanupResourceArtifacts(c.body())));
            }
            Statement fin = t.finallyBody() != null
                    ? cleanupResourceArtifacts(t.finallyBody()) : null;
            if (fin != null && isLeakedTryResourceCleanup(fin)) {
                reportFallback(FallbackLevel.SEMANTIC_REPAIR,
                        "leaked-try-resource-cleanup", null);
                fin = null;
            }
            return t.rebuild(tryBody, cc, fin, t.resources());
        }
        if (s instanceof IfStatement i) {
            return i.derived(new IfStatement(i.condition(),
                    cleanupResourceArtifacts(i.thenBranch()),
                    i.elseBranch() != null ? cleanupResourceArtifacts(i.elseBranch()) : null));
        }
        if (s instanceof LoopStatement l) {
            Statement body = cleanupResourceArtifacts(l.body());
            return body == l.body() ? l : l.derived(new LoopStatement(l.loopKind(), l.initExpr(),
                    l.condition(), l.incrExpr(), body, l.forEachVar(), l.forEachVarType()));
        }
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.SwitchStatement sw) {
            List<com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup> cases = new ArrayList<>();
            boolean changed = false;
            for (var cg : sw.cases()) {
                List<Statement> body = new ArrayList<>();
                for (Statement c : cg.body()) {
                    if (isLeakedTryResourceCleanup(c)) {
                        changed = true;
                        continue;
                    }
                    Statement rc = cleanupResourceArtifacts(c);
                    if (rc != c) {
                        changed = true;
                    }
                    if (rc != null) {
                        body.add(rc);
                    }
                }
                cases.add(new com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup(
                        cg.labels(), body, cg.isDefault()));
            }
            return changed
                    ? sw.derived(new com.bingbaihanji.bdec.ast.stmt.SwitchStatement(
                    sw.discriminant(), cases, sw.isExpression())) : sw;
        }
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement sy) {
            Statement body = cleanupResourceArtifacts(sy.body());
            return body != sy.body()
                    ? sy.derived(new com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement(
                    sy.monitorObject(), body)) : sy;
        }
        return s;
    }

    /**
     * 判断语句是否为 javac try-with-resources 异常路径泄漏的清理块
     * (仅含 close/addSuppressed,且至少包含一次 addSuppressed).
     *
     * @param s 待判断的语句
     * @return 若为泄漏清理块返回 {@code true}
     */
    private boolean isLeakedTryResourceCleanup(Statement s) {
        return s != null && containsAddSuppressed(s) && isCleanupOnlyStmt(s);
    }

    /** 语句(含嵌套结构)是否仅由 close/addSuppressed 调用组成. */
    private boolean isCleanupOnlyStmt(Statement s) {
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
    private boolean containsAddSuppressed(Statement s) {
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

    /**
     * 将 try 体内声明但 try 之后仍被引用的局部变量提升到 try 之前.
     *
     * @param stmts 同一作用域内的语句列表
     * @return 处理后的语句列表
     */
    private List<Statement> hoistTryDeclarations(List<Statement> stmts) {
        List<Statement> out = new ArrayList<>();
        for (int i = 0; i < stmts.size(); i++) {
            Statement s = stmts.get(i);
            if (s instanceof TryStatement t && t.tryBody() != null) {
                Set<String> laterUsed = new HashSet<>();
                for (int j = i + 1; j < stmts.size(); j++) {
                    collectReferencedVars(stmts.get(j), laterUsed);
                }
                if (t.finallyBody() != null) {
                    collectReferencedVars(t.finallyBody(), laterUsed);
                }
                if (!laterUsed.isEmpty()) {
                    // finally 自己声明了同名局部变量(如不同作用域的循环变量 id)
                    // 时,最后对同名变量的引用不属于 try 体声明,不得按名提升,
                    // 否则会把循环内声明提升到方法级造成遮蔽/重名冲突.
                    Set<String> finallyDeclNames = new HashSet<>();
                    if (t.finallyBody() != null) {
                        List<VariableDeclaration> fdecls = new ArrayList<>();
                        collectDeclsDeep(t.finallyBody(), fdecls);
                        for (VariableDeclaration fd : fdecls) {
                            finallyDeclNames.add(fd.name());
                        }
                    }
                    List<VariableDeclaration> found = new ArrayList<>();
                    collectDeclsDeep(t.tryBody(), found);
                    Set<String> hoistNames = new HashSet<>();
                    for (VariableDeclaration vd : found) {
                        if (laterUsed.contains(vd.name())
                                && !finallyDeclNames.contains(vd.name())
                                && hoistNames.add(vd.name())) {
                            out.add(new VariableDeclaration(vd.type(), vd.name(), null));
                        }
                    }
                    if (!hoistNames.isEmpty()) {
                        reportFallback(FallbackLevel.SEMANTIC_REPAIR,
                                "hoist-try-declarations", hoistNames.toString());
                        Statement newBody = demoteDeclarations(t.tryBody(), hoistNames);
                        if (newBody == null) {
                            newBody = new BlockStatement(List.of());
                        }
                        s = t.rebuild(newBody, t.catchClauses(),
                                t.finallyBody(), t.resources());
                    }
                }
            }
            out.add(s);
        }
        return out;
    }

    /** 递归收集语句(含嵌套 try/if/loop/switch)中的变量声明. */
    private void collectDeclsDeep(Statement s, List<VariableDeclaration> out) {
        if (s == null) {
            return;
        }
        if (s instanceof VariableDeclaration vd) {
            out.add(vd);
        } else if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                collectDeclsDeep(c, out);
            }
        } else if (s instanceof IfStatement i) {
            collectDeclsDeep(i.thenBranch(), out);
            collectDeclsDeep(i.elseBranch(), out);
        } else if (s instanceof LoopStatement l) {
            collectDeclsDeep(l.body(), out);
        } else if (s instanceof TryStatement t) {
            collectDeclsDeep(t.tryBody(), out);
            for (var cc : t.catchClauses()) {
                collectDeclsDeep(cc.body(), out);
            }
            collectDeclsDeep(t.finallyBody(), out);
        } else if (s instanceof com.bingbaihanji.bdec.ast.stmt.SwitchStatement sw) {
            for (var cg : sw.cases()) {
                for (Statement c : cg.body()) {
                    collectDeclsDeep(c, out);
                }
            }
        } else if (s instanceof com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement sy) {
            collectDeclsDeep(sy.body(), out);
        }
    }

    /** 将指定名称的变量声明降级为普通赋值(无初值则删除),递归含嵌套结构. */
    private Statement demoteDeclarations(Statement s, Set<String> names) {
        if (s == null) {
            return null;
        }
        if (s instanceof VariableDeclaration vd && names.contains(vd.name())) {
            if (vd.initializer() != null) {
                return vd.derived(new ExpressionStatement(
                        new AssignExpr(new VarExpr(vd.name()), vd.initializer())));
            }
            return null;
        }
        if (s instanceof BlockStatement bs) {
            List<Statement> out = new ArrayList<>();
            for (Statement c : bs.statements()) {
                Statement r = demoteDeclarations(c, names);
                if (r instanceof BlockStatement rbs) {
                    out.addAll(rbs.statements());
                } else if (r != null) {
                    out.add(r);
                }
            }
            return new BlockStatement(out);
        }
        if (s instanceof IfStatement i) {
            Statement then = demoteDeclarations(i.thenBranch(), names);
            Statement els = i.elseBranch() != null ? demoteDeclarations(i.elseBranch(), names) : null;
            return i.derived(new IfStatement(i.condition(),
                    then != null ? then : new BlockStatement(List.of()), els));
        }
        if (s instanceof LoopStatement l) {
            Statement body = demoteDeclarations(l.body(), names);
            return l.derived(new LoopStatement(l.loopKind(), l.initExpr(), l.condition(), l.incrExpr(),
                    body != null ? body : new BlockStatement(List.of()),
                    l.forEachVar(), l.forEachVarType()));
        }
        if (s instanceof TryStatement t) {
            Statement tb = demoteDeclarations(t.tryBody(), names);
            List<TryStatement.CatchClause> cc = new ArrayList<>();
            for (var c : t.catchClauses()) {
                cc.add(c.withBody(demoteDeclarations(c.body(), names)));
            }
            Statement fin = t.finallyBody() != null
                    ? demoteDeclarations(t.finallyBody(), names) : null;
            return t.rebuild(tb != null ? tb : new BlockStatement(List.of()), cc, fin,
                    t.resources());
        }
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.SwitchStatement sw) {
            List<com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup> cases = new ArrayList<>();
            for (var cg : sw.cases()) {
                List<Statement> body = new ArrayList<>();
                for (Statement c : cg.body()) {
                    Statement r = demoteDeclarations(c, names);
                    if (r instanceof BlockStatement rbs) {
                        body.addAll(rbs.statements());
                    } else if (r != null) {
                        body.add(r);
                    }
                }
                cases.add(new com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup(
                        cg.labels(), body, cg.isDefault()));
            }
            return sw.derived(new com.bingbaihanji.bdec.ast.stmt.SwitchStatement(
                    sw.discriminant(), cases, sw.isExpression()));
        }
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement sy) {
            return sy.derived(new com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement(
                    sy.monitorObject(), demoteDeclarations(sy.body(), names)));
        }
        return s;
    }

    /**
     * 语句是否可能正常执行到末尾(保守判断,用于决定是否补默认 return).
     *
     * @param s 待判断的语句
     * @return 若控制流可能从语句末尾流出返回 {@code true}
     */
    private static boolean mayCompleteNormally(Statement s) {
        if (s == null) {
            return true;
        }
        if (s instanceof ReturnStatement || s instanceof ThrowStatement
                || s instanceof BreakStatement || s.kind() == com.bingbaihanji.bdec.ast.AstKind.CONTINUE) {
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
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement sy) {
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
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.SwitchStatement sw) {
            return switchMayCompleteNormally(sw);
        }
        return true;
    }

    /** 语句在 switch case 内的控制流:是否贯穿到后续语句 / 是否以 break 完成 switch. */
    private record SwitchFlow(boolean fallsThrough, boolean completesSwitch) {}

    /** switch 语句是否可能正常完成(逐组模拟贯穿/break/return). */
    private static boolean switchMayCompleteNormally(
            com.bingbaihanji.bdec.ast.stmt.SwitchStatement sw) {
        List<com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup> cases = sw.cases();
        boolean hasDefault = false;
        int n = cases.size();
        boolean[] entryCompletes = new boolean[n];
        boolean next = true; // 最后一组贯穿出 switch → switch 正常完成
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
        if (s.kind() == com.bingbaihanji.bdec.ast.AstKind.CONTINUE) {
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

    /** 递归收集语句(含嵌套控制流)中引用的变量名. */
    private void collectReferencedVars(Statement s, Set<String> out) {
        if (s == null) {
            return;
        }
        if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                collectReferencedVars(c, out);
            }
        } else if (s instanceof IfStatement i) {
            collectVarNamesInExpr(i.condition(), out);
            collectReferencedVars(i.thenBranch(), out);
            collectReferencedVars(i.elseBranch(), out);
        } else if (s instanceof LoopStatement l) {
            collectVarNamesInExpr(l.condition(), out);
            collectVarNamesInExpr(l.initExpr(), out);
            collectVarNamesInExpr(l.incrExpr(), out);
            collectReferencedVars(l.body(), out);
        } else if (s instanceof com.bingbaihanji.bdec.ast.stmt.SwitchStatement sw) {
            collectVarNamesInExpr(sw.discriminant(), out);
            for (var cg : sw.cases()) {
                for (Statement c : cg.body()) {
                    collectReferencedVars(c, out);
                }
            }
        } else if (s instanceof TryStatement t) {
            for (TryStatement.Resource r : t.resources()) {
                collectVarNamesInExpr(r.init(), out);
            }
            collectReferencedVars(t.tryBody(), out);
            for (var c : t.catchClauses()) {
                collectReferencedVars(c.body(), out);
            }
            collectReferencedVars(t.finallyBody(), out);
        } else if (s instanceof com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement sy) {
            collectVarNamesInExpr(sy.monitorObject(), out);
            collectReferencedVars(sy.body(), out);
        } else {
            collectVarNames(s, out);
        }
    }

    /**
     * 递归修复语句中的编译错误模式.
     *
     * @param s         待修复的语句
     * @param nonVoid   方法是否有非 void 返回类型
     * @param retType   方法的返回类型
     * @param fieldNames 当前类的字段名集合,用于避免字段遮蔽
     * @param paramNames 方法参数名集合,用于避免重复声明
     * @param ctx        反编译上下文,用于上报兜底警告,可为 null
     * @param methodName 当前方法名,用于警告消息定位,可为 null
     * @return 修复后的语句
     */
    private Statement fix(Statement s, boolean nonVoid, JavaType retType,
                          Set<String> fieldNames, Set<String> paramNames,
                          DecompileContext ctx, String methodName) {
        if (s == null) {
            return null;
        }
        // 修复模式0:块外的独立语句(如直接作为 try 体的单语句)
        // 同样检查未声明的变量引用并自动声明.
        // BlockStatement 分支只处理块内的语句,单语句 try 体会绕过该检查.
        if (s instanceof ExpressionStatement || s instanceof ThrowStatement
                || (s instanceof ReturnStatement rs && rs.value() != null)) {
            Set<String> used = new HashSet<>();
            collectVarNames(s, used);
            List<Statement> pre = new ArrayList<>();
            for (String u : used) {
                if (!fieldNames.contains(u) && !paramNames.contains(u)
                        && !isBuiltin(u) && !isTypeLikeName(u)) {
                    pre.add(new VariableDeclaration(JavaType.INT, u,
                            new LitExpr(0, JavaType.INT)));
                    reportUndeclared(ctx, methodName, u);
                }
            }
            if (!pre.isEmpty()) {
                List<Statement> combined = new ArrayList<>(pre);
                combined.add(s);
                return new BlockStatement(combined);
            }
        }
        // 修复模式1:非 void 方法中的 return void 方法调用 → 拆分为调用 + 默认值 return
        switch (s) {
            case ReturnStatement rs when rs.value() != null && nonVoid -> {
                Expression v = rs.value();
                if (v instanceof InvocationExpr inv && isVoid(inv)) {
                    reportFallback(FallbackLevel.COMPILE_SAFETY_NET,
                            "void-return-split", inv.methodName());
                    return new BlockStatement(List.of(
                            new ExpressionStatement(v),
                            new ReturnStatement(defaultVal(retType))));
                }
                return s;
            }

            case BlockStatement bs -> {
                // 截断 return/throw 之后的死代码(记录模式去糖化后可能遗留)
                List<Statement> stmts = SourceCleanupSupport.truncateAfterTerminator(bs.statements());
                // 扁平化纯顺序的嵌套块(仅声明与表达式语句,无控制流):
                // BlockReducer 按组输出时会把预置头声明包装为独立块
                // (如 try 体内 { int transferCount = ...; int i = 0; }),
                // 后续语句(while 循环等)在块外引用这些声明——
                // 嵌套块是独立作用域,必须扁平化到父级才能被后续语句看见,
                // 否则自动声明逻辑会生成重复/错误的 "int i = 0;".
                stmts = SourceCleanupSupport.flattenPlainNestedBlocks(stmts);
                // 提升 if-else 两分支共同声明的变量到 if 之前(条件赋值的菱形合并):
                // 两分支各自声明同名变量时作用域局限在分支内,合并点后的引用
                // 会触发下方 "int y = 0" 误补(语义错误).提升为 "Type y;" 前置,
                // 分支内声明转为赋值,使 y 成为块级声明.
                stmts = hoistLoopEntryDecls(stmts);
                stmts = hoistConditionalDecls(stmts);
                // 分支体内声明但后续语句仍引用的变量(如 instanceof 模式变量的
                // 强转临时变量被三元/后续表达式引用):提升为 if 前的声明并
                // 初始化默认值,分支内声明降级为赋值,避免作用域外未定义符号.
                stmts = hoistBranchReferencedDecls(stmts);
                stmts = repairPatternTernaryDecls(stmts);
                // 修复 break-循环 return 错位:try 体末尾 [循环含break, return X] +
                // try 后死代码 return Y → 循环内 break 改 return X,循环正常退出 return Y,
                // 移除死代码(如 equals 的 while 内 break 应为 return false,正常退出 return true).
                stmts = repairBreakLoopReturn(stmts);
                // 移除空 if-else(两分支均为空且条件无副作用):
                // 值三元纯菱形抑制后残留(如 toString 的 if (value != this) {} else {}).
                stmts = removeEmptyIfs(stmts);

                List<Statement> cleaned = new ArrayList<>();
                Set<String> seen = new HashSet<>();
                // 第一趟:收集当前块(含嵌套块)中所有已声明的变量名
                Set<String> allDeclared = new HashSet<>();
                collectDeclared(new BlockStatement(stmts), allDeclared);
                // instanceof 模式变量由表达式声明(非 VariableDeclaration):
                // 须纳入已声明集合,否则三元/表达式中的模式变量引用会被误补
                // "int string = 0"(如 o instanceof String string ? string : null).
                collectPatternVarsInBlock(new BlockStatement(stmts), allDeclared);
                // 将字段名也加入已声明集合,避免自动声明时遮蔽字段
                allDeclared.addAll(fieldNames);
                // 将参数名也加入已声明集合,避免重复声明参数
                allDeclared.addAll(paramNames);
                for (Statement c : stmts) {
                    // 修复模式3:重复变量声明 → 转换为赋值语句
                    if (c instanceof VariableDeclaration vd) {
                        if (!seen.add(vd.name()) && vd.initializer() != null) {
                            reportFallback(FallbackLevel.COMPILE_SAFETY_NET,
                                    "duplicate-declaration", vd.name());
                            cleaned.add(vd.derived(new ExpressionStatement(
                                    new AssignExpr(new VarExpr(vd.name()), vd.initializer()))));
                            continue;
                        }
                    }
                    // 修复模式4:在语句执行前检查是否存在未声明的变量引用
                    Set<String> used = new HashSet<>();
                    collectVarNames(c, used);
                    for (String u : used) {
                        if (!allDeclared.contains(u) && !seen.contains(u)
                                && !isBuiltin(u) && !isTypeLikeName(u)) {
                            // 使用默认值自动声明(整型默认为 0,对象默认为 null)
                            cleaned.add(new VariableDeclaration(
                                    JavaType.INT, u,
                                    new LitExpr(0, JavaType.INT)));
                            seen.add(u);
                            allDeclared.add(u);
                            reportUndeclared(ctx, methodName, u);
                        }
                    }
                    // 将已声明变量合并到字段集合,防止 fix 内部重复声明
                    Set<String> effectiveFields = new HashSet<>(fieldNames);
                    effectiveFields.addAll(seen);
                    effectiveFields.addAll(allDeclared);
                    cleaned.add(fix(c, nonVoid, retType, effectiveFields, paramNames,
                            ctx, methodName));
                }
                return new BlockStatement(foldSyntheticTemps(cleaned));
            }
            case IfStatement i -> {
                // instanceof 模式变量(如 obj instanceof RecordDemo(String name, int age))
                // 已在模式中声明,自动声明逻辑必须知晓,否则会生成重复的 "int name = 0"
                Set<String> patternVars = new HashSet<>();
                if (i.condition() != null) {
                    collectPatternVars(i.condition(), patternVars);
                }
                Set<String> branchDeclared = new HashSet<>(fieldNames);
                branchDeclared.addAll(patternVars);
                return i.derived(new IfStatement(i.condition(),
                        fix(i.thenBranch(), nonVoid, retType, branchDeclared, paramNames,
                                ctx, methodName),
                        i.elseBranch() != null
                                ? fix(i.elseBranch(), nonVoid, retType, branchDeclared, paramNames,
                                ctx, methodName) : null));
            }
            case com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement sync -> {
                var body = fix(sync.body(), nonVoid, retType, fieldNames, paramNames, ctx, methodName);
                return sync.derived(new com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement(sync.monitorObject(), body));
            }
            case LoopStatement l -> {
                // 检查循环条件中的未声明变量(仅 WHILE/DO_WHILE;
                // FOR_EACH 的迭代变量是 for-each 语法的一部分)
                List<Statement> preStmts = new ArrayList<>();
                if (l.loopKind() == LoopStatement.LoopKind.WHILE
                        || l.loopKind() == LoopStatement.LoopKind.DO_WHILE) {
                    Set<String> condVars = new HashSet<>();
                    if (l.condition() != null) {
                        collectVarNamesInExpr(l.condition(), condVars);
                    }
                    for (String cv : condVars) {
                        if (!fieldNames.contains(cv) && !paramNames.contains(cv)
                                && !isBuiltin(cv) && !isTypeLikeName(cv)) {
                            preStmts.add(new VariableDeclaration(JavaType.INT, cv,
                                    new LitExpr(0, JavaType.INT)));
                        }
                    }
                }
                // for-each 的迭代变量由循环语法声明,自动声明逻辑必须知晓
                Set<String> loopDeclared = fieldNames;
                if (l.loopKind() == LoopStatement.LoopKind.FOR_EACH
                        && l.forEachVar() instanceof VarExpr fv) {
                    loopDeclared = new HashSet<>(fieldNames);
                    loopDeclared.add(fv.name());
                }
                Statement fixedBody = fix(l.body(), nonVoid, retType, loopDeclared, paramNames,
                        ctx, methodName);
                LoopStatement newLoop = withLoopBody(l, fixedBody);
                if (preStmts.isEmpty()) {
                    return newLoop;
                }
                List<Statement> combined = new ArrayList<>(preStmts);
                combined.add(newLoop);
                return new BlockStatement(combined);
            }
            case TryStatement t -> {
                // 资源变量在 try(...) 中声明,其作用域覆盖 try 体/catch/finally,
                // 必须纳入已声明集合,否则自动声明逻辑会误生成 "int r = 0"
                Set<String> resourceParams = new HashSet<>(paramNames);
                for (TryStatement.Resource r : t.resources()) {
                    resourceParams.add(r.varName());
                }
                List<TryStatement.CatchClause> cc = new ArrayList<>();
                for (var c : t.catchClauses()) {
                    // 将 catch 子句的异常变量名纳入已声明集合,
                    // 防止自动声明逻辑在 catch 体内重复声明该变量
                    Set<String> extParams = new HashSet<>(resourceParams);
                    extParams.add(c.varName());
                    cc.add(c.withBody(fix(c.body(), nonVoid, retType, fieldNames, extParams,
                                    ctx, methodName)));
                }
                return t.rebuild(
                        fix(t.tryBody(), nonVoid, retType, fieldNames, resourceParams,
                                ctx, methodName), cc,
                        t.finallyBody() != null
                                ? fix(t.finallyBody(), nonVoid, retType, fieldNames, resourceParams,
                                ctx, methodName) : null,
                        t.resources());
            }
            case com.bingbaihanji.bdec.ast.stmt.SwitchStatement sw -> {
                // 递归清理每个 case 分支体(独立作用域,分支内声明名互不可见).
                List<com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup> cases = new ArrayList<>();
                for (var cg : sw.cases()) {
                    // 模式 case 标签(case Type var / when guard)声明的变量在
                    // case 体内可见,须纳入已声明集合,避免误补 "int var = 0".
                    Set<String> caseParams = new HashSet<>(paramNames);
                    for (Expression label : cg.labels()) {
                        if (label instanceof com.bingbaihanji.bdec.ast.expr.PatternLabel pl
                                && pl.varName() != null) {
                            caseParams.add(pl.varName());
                        }
                    }
                    // 已有作用域块包装时保留该包装(不再外层再包一层),
                    // 使不同 case 的同名局部变量仍在各自块作用域内.
                    if (cg.body().size() == 1
                            && cg.body().get(0) instanceof BlockStatement wrapped) {
                        Statement fixed = fix(wrapped, nonVoid, retType,
                                fieldNames, caseParams, ctx, methodName);
                        cases.add(new com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup(
                                cg.labels(), List.of(fixed), cg.isDefault()));
                        continue;
                    }
                    Statement fixedBody = fix(new BlockStatement(cg.body()), nonVoid, retType,
                            fieldNames, caseParams, ctx, methodName);
                    List<Statement> body = fixedBody instanceof BlockStatement fb
                            ? fb.statements() : List.of(fixedBody);
                    cases.add(new com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup(
                            cg.labels(), body, cg.isDefault()));
                }
                return sw.derived(new com.bingbaihanji.bdec.ast.stmt.SwitchStatement(
                        sw.discriminant(), cases, sw.isExpression()));
            }
            default -> {
            }
        }
        return s;
    }

    /**
     * 唯一化嵌套/同级 catch 变量名.
     *
     * <p>结构化阶段可能把处理器的后续控制流整体翻译进 catch 块(形成嵌套 try),
     * 无 LVT 时多个 catch 变量都回退为 {@code e};Java 不允许 catch 参数遮蔽
     * 外层 catch 参数或同级重复声明.本方法递归遍历语句,当 catch 变量名与
     * 外层/同级 catch 冲突时生成新名,并同步重命名该 catch 体内对该变量的引用.</p>
     */
    private Statement uniquifyCatchVariables(Statement s, Set<String> activeCatchNames) {
        if (s == null) {
            return null;
        }
        if (s instanceof BlockStatement bs) {
            List<Statement> stmts = new ArrayList<>();
            boolean changed = false;
            for (Statement c : bs.statements()) {
                Statement nc = uniquifyCatchVariables(c, activeCatchNames);
                if (nc != c) {
                    changed = true;
                }
                if (nc != null) {
                    stmts.add(nc);
                }
            }
            return changed ? Statement.inheritSourceOffset(bs, new BlockStatement(stmts)) : bs;
        }
        if (s instanceof IfStatement i) {
            Statement then = uniquifyCatchVariables(i.thenBranch(), activeCatchNames);
            Statement els = i.elseBranch() != null
                    ? uniquifyCatchVariables(i.elseBranch(), activeCatchNames) : null;
            if (then == i.thenBranch() && els == i.elseBranch()) {
                return i;
            }
            return Statement.inheritSourceOffset(i, new IfStatement(i.condition(), then, els));
        }
        if (s instanceof LoopStatement l) {
            Statement body = uniquifyCatchVariables(l.body(), activeCatchNames);
            if (body == l.body()) {
                return l;
            }
            if (l.loopKind() == LoopStatement.LoopKind.FOR_EACH) {
                return Statement.inheritSourceOffset(l, new LoopStatement(l.loopKind(),
                        l.forEachVar(), l.condition(), body, l.forEachVarType()));
            }
            if (l.initExpr() != null || l.incrExpr() != null) {
                return Statement.inheritSourceOffset(l, new LoopStatement(l.loopKind(),
                        l.initExpr(), l.condition(), l.incrExpr(), body));
            }
            return Statement.inheritSourceOffset(l, new LoopStatement(l.loopKind(), l.condition(), body));
        }
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.SwitchStatement sw) {
            List<com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup> cases = new ArrayList<>();
            boolean changed = false;
            for (var cg : sw.cases()) {
                List<Statement> body = new ArrayList<>();
                for (Statement c : cg.body()) {
                    Statement nc = uniquifyCatchVariables(c, activeCatchNames);
                    if (nc != c) {
                        changed = true;
                    }
                    if (nc != null) {
                        body.add(nc);
                    }
                }
                cases.add(new com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup(
                        cg.labels(), body, cg.isDefault()));
            }
            return changed ? sw.derived(new com.bingbaihanji.bdec.ast.stmt.SwitchStatement(
                    sw.discriminant(), cases, sw.isExpression())) : sw;
        }
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement sy) {
            Statement body = uniquifyCatchVariables(sy.body(), activeCatchNames);
            return body == sy.body() ? sy
                    : Statement.inheritSourceOffset(sy,
                    new com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement(
                            sy.monitorObject(), body));
        }
        if (s instanceof TryStatement t) {
            Statement tryBody = uniquifyCatchVariables(t.tryBody(), activeCatchNames);
            Statement fin = t.finallyBody() != null
                    ? uniquifyCatchVariables(t.finallyBody(), activeCatchNames) : null;
            boolean changed = tryBody != t.tryBody() || fin != t.finallyBody();
            List<TryStatement.CatchClause> catches = new ArrayList<>();
            Set<String> siblingNames = new HashSet<>();
            for (TryStatement.CatchClause cc : t.catchClauses()) {
                String oldName = cc.varName();
                String chosen = oldName;
                Statement body = cc.body();
                if (oldName != null && (activeCatchNames.contains(oldName)
                        || siblingNames.contains(oldName))) {
                    Set<String> used = new HashSet<>(activeCatchNames);
                    used.addAll(siblingNames);
                    Set<String> bodyNames = new HashSet<>();
                    collectReferencedVars(body, bodyNames);
                    List<VariableDeclaration> decls = new ArrayList<>();
                    collectDeclsDeep(body, decls);
                    for (VariableDeclaration vd : decls) {
                        bodyNames.add(vd.name());
                    }
                    chosen = freshCatchVarName(oldName, used, bodyNames);
                    body = renameCatchVarReferences(body, oldName, chosen);
                    reportFallback(FallbackLevel.SEMANTIC_REPAIR,
                            "uniquify-catch-variable", oldName + " -> " + chosen);
                }
                if (chosen != null) {
                    siblingNames.add(chosen);
                }
                Set<String> innerActive = new HashSet<>(activeCatchNames);
                if (chosen != null) {
                    innerActive.add(chosen);
                }
                Statement processedBody = uniquifyCatchVariables(body, innerActive);
                if (processedBody != cc.body() || !java.util.Objects.equals(chosen, oldName)) {
                    changed = true;
                }
                catches.add(new TryStatement.CatchClause(
                        cc.exceptionType(), chosen, processedBody, cc.origins()));
            }
            if (!changed) {
                return t;
            }
            return Statement.inheritSourceOffset(t, t.rebuild(
                    tryBody, catches, fin, t.resources()));
        }
        return s;
    }

    /** 生成不与 active/body 中已用变量名冲突的 catch 变量新名. */
    private static String freshCatchVarName(String base, Set<String> active,
                                            Set<String> bodyNames) {
        for (int n = 2; ; n++) {
            String candidate = base + n;
            if (!active.contains(candidate) && !bodyNames.contains(candidate)) {
                return candidate;
            }
        }
    }

    /** 重命名语句中对外层 catch 变量的引用,跳过内部同名 catch 遮蔽作用域. */
    private static Statement renameCatchVarReferences(Statement body,
                                                      String oldName, String newName) {
        return new CatchVarRenamer(oldName, newName).transformMethodBody(body);
    }

    /** catch 变量引用重命名器(遇到同名嵌套 catch 时跳过其 catch 体). */
    private static final class CatchVarRenamer extends AstTransformer {
        private final String oldName;
        private final String newName;

        CatchVarRenamer(String oldName, String newName) {
            this.oldName = oldName;
            this.newName = newName;
        }

        @Override
        protected Expression transformVarExpr(VarExpr e) {
            if (oldName.equals(e.name())) {
                VarExpr nv = new VarExpr(newName);
                nv.setInferredType(e.inferredType());
                return nv;
            }
            return e;
        }

        @Override
        protected Statement transformTry(TryStatement s) {
            Statement tryBody = transformStmt(s.tryBody());
            boolean changed = tryBody != s.tryBody();
            List<TryStatement.CatchClause> newCatches = new ArrayList<>();
            for (TryStatement.CatchClause cc : s.catchClauses()) {
                // 内层 catch 声明了同名变量时,其 catch 体引用的是被遮蔽的内层变量.
                Statement body = oldName.equals(cc.varName()) ? cc.body() : transformStmt(cc.body());
                if (body != cc.body()) {
                    changed = true;
                }
                newCatches.add(body == cc.body() ? cc
                        : cc.withBody(body));
            }
            Statement fin = s.finallyBody() != null ? transformStmt(s.finallyBody()) : null;
            if (fin != s.finallyBody()) {
                changed = true;
            }
            List<TryStatement.Resource> newResources = new ArrayList<>();
            for (TryStatement.Resource r : s.resources()) {
                Expression init = transformExpr(r.init());
                if (init != r.init()) {
                    changed = true;
                }
                newResources.add(init == r.init() ? r
                        : new TryStatement.Resource(r.type(), r.varName(), init));
            }
            if (!changed) {
                return s;
            }
            return Statement.inheritSourceOffset(s, s.rebuild(
                    tryBody, newCatches, fin, newResources));
        }
    }

    /**
     * 上报未声明变量的自动补声明兜底.
     *
     * <p>仅产生诊断,不改变兜底输出(仍声明为 {@code int 0}).</p>
     *
     * @param ctx        反编译上下文,可为 null
     * @param methodName 当前方法名,可为 null
     * @param variable   被自动补声明的变量名
     */
    private void reportUndeclared(DecompileContext ctx, String methodName, String variable) {
        reportFallback(FallbackLevel.COMPILE_SAFETY_NET, "undeclared-variable",
                "auto-declared as int 0: " + variable);
    }

    /**
     * 折叠合成的临时变量(模式:Type varN = v; return varN; → return v;).
     *
     * <p>javac 对 try-with-resources 中的 return 会引入合成临时变量保存返回值
     * (在 finally 之前存储,finally 之后返回),反编译后呈现为
     * {@code Type varN = v; return varN;}.该变量是合成的(名称形如 var+数字),
     * 且仅在此 return 中使用,可安全内联.</p>
     *
     * @param stmts 待折叠的语句列表
     * @return 折叠后的语句列表
     */
    private List<Statement> foldSyntheticTemps(List<Statement> stmts) {
        List<Statement> result = new ArrayList<>();
        int i = 0;
        while (i < stmts.size()) {
            Statement s = stmts.get(i);
            if (s instanceof VariableDeclaration vd
                    && vd.initializer() instanceof VarExpr init
                    && isSyntheticTemp(vd.name())
                    && i + 1 < stmts.size()
                    && stmts.get(i + 1) instanceof ReturnStatement rs
                    && rs.value() instanceof VarExpr ret && ret.name().equals(vd.name())) {
                // 折叠:Type varN = v; return varN; → return v;
                reportFallback(FallbackLevel.SEMANTIC_REPAIR,
                        "fold-synthetic-temp", vd.name());
                result.add(Statement.folded(new ReturnStatement(init), vd, rs));
                i += 2;
                continue;
            }
            result.add(s);
            i++;
        }
        return result;
    }

    /**
     * 判断变量名是否为合成的临时变量(形如 var+数字,如 var4/var10).
     *
     * @param name 待判断的变量名
     * @return 若为合成临时变量名则返回 {@code true}
     */
    private boolean isSyntheticTemp(String name) {
        if (name == null || name.length() < 4 || !name.startsWith("var")) {
            return false;
        }
        for (int i = 3; i < name.length(); i++) {
            if (!Character.isDigit(name.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 判断方法调用表达式是否为 void 返回类型.
     *
     * @param inv 方法调用表达式
     * @return 若返回类型为 void 则返回 {@code true}
     */
    private boolean isVoid(InvocationExpr inv) {
        return inv.returnType() != null && inv.returnType().kind() == TypeKind.VOID;
    }

    /**
     * 收集当前作用域中直接声明的变量名.
     *
     * <p>仅收集 BlockStatement 的直接 VariableDeclaration 子节点.
     * 不递归进入嵌套控制流结构(try/if/loop 体)中的声明,
     * 因为这些声明在 Java 作用域规则下对外部不可见,
     * 递归的 fix() 调用会独立处理嵌套作用域.
     */
    private void collectDeclared(Statement s, Set<String> out) {
        if (s instanceof VariableDeclaration vd) {
            out.add(vd.name());
        } else if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                if (c instanceof VariableDeclaration vd) {
                    out.add(vd.name());
                }
                // 不递归进入嵌套的 if/loop/try 体
            }
        }
    }

    /**
     * 修复 break-循环 return 错位:try 体末尾 {@code [循环(含break), return X]} 且
     * try 后紧跟死代码 {@code return Y}(try/catch 恒返回使 Y 不可达)时,正确结构为
     * 循环内 break → {@code return X}(退出即返回),循环正常退出 → {@code return Y}.
     * 如 equals 的 {@code while(i<size){...break...} return false;} + {@code return true;}
     * → 循环内 break 改 {@code return false},循环后改 {@code return true},移除死代码.</p>
     */
    private List<Statement> repairBreakLoopReturn(List<Statement> stmts) {
        List<Statement> out = new ArrayList<>();
        for (int i = 0; i < stmts.size(); i++) {
            Statement s = stmts.get(i);
            if (s instanceof TryStatement t
                    && i + 1 < stmts.size()
                    && stmts.get(i + 1) instanceof ReturnStatement deadRet
                    && deadRet.value() != null
                    && t.tryBody() instanceof BlockStatement tb
                    && tb.statements().size() >= 2) {
                List<Statement> tbStmts = tb.statements();
                // 找 try 体中最靠后的 while 循环(可能被残留空块/重复 return 包裹)
                int loopIdx = -1;
                for (int j = tbStmts.size() - 1; j >= 0; j--) {
                    if (tbStmts.get(j) instanceof LoopStatement cand
                            && cand.loopKind() == LoopStatement.LoopKind.WHILE) {
                        loopIdx = j;
                        break;
                    }
                }
                // 循环后的首个 return(跳过空块)——循环退出值 X
                int retIdx = -1;
                if (loopIdx >= 0) {
                    for (int j = loopIdx + 1; j < tbStmts.size(); j++) {
                        if (tbStmts.get(j) instanceof ReturnStatement r
                                && r.value() != null) {
                            retIdx = j;
                            break;
                        }
                        if (!(tbStmts.get(j) instanceof BlockStatement b2
                                && b2.statements().isEmpty())) {
                            break; // 非空块中断——不是 [循环, return] 形态
                        }
                    }
                }
                if (loopIdx >= 0 && retIdx >= 0) {
                    LoopStatement loop = (LoopStatement) tbStmts.get(loopIdx);
                    ReturnStatement postLoopRet = (ReturnStatement) tbStmts.get(retIdx);
                    if (containsBreak(loop.body())) {
                        // 循环内 break → return X;循环后 return X → return Y(正常退出);移除死代码
                        Statement newLoop = replaceBreaksWithReturn(loop, postLoopRet.value());
                        List<Statement> newTryBody = new ArrayList<>();
                        for (int j = 0; j < tbStmts.size(); j++) {
                            if (j == loopIdx) {
                                newTryBody.add(newLoop);
                            } else if (j == retIdx) {
                                newTryBody.add(deadRet.derived(new ReturnStatement(deadRet.value())));
                            } else {
                                newTryBody.add(tbStmts.get(j));
                            }
                        }
                        TryStatement newTry = t.rebuild(new BlockStatement(newTryBody),
                                t.catchClauses(), t.finallyBody(), t.resources());
                        reportFallback(FallbackLevel.SEMANTIC_REPAIR,
                                "repair-break-loop-return", null);
                        out.add(newTry);
                        i++; // 跳过死代码 return
                        continue;
                    }
                }
            }
            out.add(s);
        }
        return out;
    }

    // do 循环入口必执行一次. 若入口赋值在退出后仍被引用, 仅提升声明, 不移动求值或补默认值.
    private List<Statement> hoistLoopEntryDecls(List<Statement> stmts) {
        var out = new ArrayList<Statement>();
        for (int i = 0; i < stmts.size(); i++) {
            Statement current = stmts.get(i);
            if (current instanceof LoopStatement loop && (loop.loopKind() == LoopStatement.LoopKind.DO_WHILE
                    || loop.loopKind() == LoopStatement.LoopKind.WHILE && loop.condition() instanceof LitExpr value
                    && Boolean.TRUE.equals(value.value()))
                    && loop.body() instanceof BlockStatement body && !body.statements().isEmpty()
                    && body.statements().getFirst() instanceof VariableDeclaration vd && vd.initializer() != null) {
                for (int j = i + 1; j < stmts.size(); j++) {
                    var later = stmts.get(j);
                    if (later instanceof VariableDeclaration next && next.name().equals(vd.name())) {
                        break;
                    }
                    Set<String> used = new HashSet<>();
                    collectDirectReferencedVars(later, used);
                    if (used.contains(vd.name())) {
                        out.add(new VariableDeclaration(vd.type(), vd.name(), null, vd.typeAnnotations()));
                        var items = new ArrayList<>(body.statements());
                        items.set(0, vd.derived(new ExpressionStatement(
                                new AssignExpr(new VarExpr(vd.name()), vd.initializer()))));
                        current = withLoopBody(loop, body.derived(new BlockStatement(items)));
                        break;
                    }
                }
            }
            out.add(current);
        }
        return out;
    }

    /**
     * 提升 if-else 两分支共同声明的变量到 if 之前(条件赋值的菱形合并).
     *
     * <p>模式:{@code if (c) { ...; T y = a; } else { ...; T y = b; }} 后接 y 的引用.
     * BlockReducer 按分支独立作用域翻译,导致 y 在两分支各声明一次(作用域局限于分支),
     * 合并点后的引用 y 未声明,触发自动声明 {@code int y = 0}(语义错误).
     * 此处将声明提升为 {@code T y;} 前置,分支内声明转为赋值 {@code y = a;}.</p>
     */
    private List<Statement> hoistConditionalDecls(List<Statement> stmts) {
        List<Statement> out = new ArrayList<>();
        for (int i = 0; i < stmts.size(); i++) {
            Statement c = stmts.get(i);
            if (c instanceof IfStatement ifs && ifs.elseBranch() != null) {
                // 仅当 if 之后的后续语句确实引用该变量且未被后续同名声明遮蔽时,
                // 两分支共同声明才需要提升到 if 之前;分支内自用的同名变量
                // 保留在各自分支块内,避免无意义扩大作用域/误报.
                Set<String> laterUsed = new HashSet<>();
                Set<String> laterDeclared = new HashSet<>();
                for (int j = i + 1; j < stmts.size(); j++) {
                    Statement later = stmts.get(j);
                    collectReferencedVars(later, laterUsed);
                    List<VariableDeclaration> laterDecls = new ArrayList<>();
                    collectDeclsDeep(later, laterDecls);
                    for (VariableDeclaration ld : laterDecls) {
                        // 直接同层声明的初始化器若引用自身(如
                        // "Rectangle2D r = clamp(r, ...)"),是同一逻辑变量的
                        // 重声明而非独立遮蔽,须提升后由重复声明修复转为赋值.
                        if (ld == later && ld.initializer() != null
                                && initializerReferences(ld.initializer(), ld.name())) {
                            continue;
                        }
                        laterDeclared.add(ld.name());
                    }
                    collectScopedDeclNames(later, laterDeclared);
                }
                if (laterUsed.isEmpty()) {
                    out.add(c);
                    continue;
                }
                Set<String> thenDecls = new HashSet<>();
                Set<String> elseDecls = new HashSet<>();
                collectBranchDecls(ifs.thenBranch(), thenDecls);
                collectBranchDecls(ifs.elseBranch(), elseDecls);
                Set<String> hoisted = new HashSet<>(thenDecls);
                hoisted.retainAll(elseDecls);
                hoisted.retainAll(laterUsed);
                hoisted.removeAll(laterDeclared);
                // 仅提升两分支类型一致的声明;槽位复用产生的同名不同型
                // 临时变量(如 Iterator varN vs OcrResult varN)不得合并,
                // 保留在各自分支块作用域内声明.
                Set<String> compatible = new HashSet<>();
                for (String name : hoisted) {
                    JavaType tt = branchDeclType(ifs.thenBranch(), name);
                    JavaType et = branchDeclType(ifs.elseBranch(), name);
                    if (tt != null && et != null && sameDeclType(tt, et)) {
                        compatible.add(name);
                    }
                }
                hoisted = compatible;
                if (hoisted.isEmpty()) {
                    out.add(c);
                    continue;
                }
                reportFallback(FallbackLevel.SEMANTIC_REPAIR,
                        "hoist-conditional-declarations", hoisted.toString());
                List<Statement> pre = new ArrayList<>();
                for (String name : hoisted) {
                    JavaType t = branchDeclType(ifs.thenBranch(), name);
                    if (t == null) {
                        t = branchDeclType(ifs.elseBranch(), name);
                    }
                    pre.add(new VariableDeclaration(t != null ? t : JavaType.INT, name, null));
                }
                pre.add(ifs.derived(new IfStatement(ifs.condition(),
                        hoistBranchDecls(ifs.thenBranch(), hoisted),
                        hoistBranchDecls(ifs.elseBranch(), hoisted))));
                out.addAll(pre);
            } else if (c instanceof com.bingbaihanji.bdec.ast.stmt.SwitchStatement sw) {
                // switch 返回变量:多 case 声明同一变量时提升到 switch 前
                //(如 String r; switch(x){case 1: r="one"; ... default: r="other"} return r;),
                // 否则各 case 重复声明 + 后续引用自动补 int r=0 无法重编译.
                out.addAll(hoistSwitchDecls(sw));
            } else {
                out.add(c);
            }
        }
        return out;
    }

    /** 表达式是否引用指定变量名. */
    private boolean initializerReferences(Expression e, String name) {
        Set<String> refs = new HashSet<>();
        collectVarNamesInExpr(e, refs);
        return refs.contains(name);
    }

    /**
     * 收集语句(含嵌套控制流)中由 for-each/catch/资源声明引入的名称.
     *
     * <p>用于判断后续语句是否以同名独立变量遮蔽待提升变量,与
     * {@link #collectDeclsDeep} 的 VariableDeclaration 收集互补.</p>
     */
    private void collectScopedDeclNames(Statement s, Set<String> out) {
        if (s == null) {
            return;
        }
        if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                collectScopedDeclNames(c, out);
            }
        } else if (s instanceof IfStatement i) {
            collectScopedDeclNames(i.thenBranch(), out);
            collectScopedDeclNames(i.elseBranch(), out);
        } else if (s instanceof LoopStatement l) {
            Expression fv = l.forEachVar();
            if (fv instanceof VarExpr v && v.name() != null) {
                out.add(v.name());
            } else if (fv instanceof AssignExpr a && a.target() instanceof VarExpr tv) {
                out.add(tv.name());
            }
            collectScopedDeclNames(l.body(), out);
        } else if (s instanceof TryStatement t) {
            for (TryStatement.Resource r : t.resources()) {
                if (r.varName() != null) {
                    out.add(r.varName());
                }
            }
            collectScopedDeclNames(t.tryBody(), out);
            for (var cc : t.catchClauses()) {
                if (cc.varName() != null) {
                    out.add(cc.varName());
                }
                collectScopedDeclNames(cc.body(), out);
            }
            collectScopedDeclNames(t.finallyBody(), out);
        } else if (s instanceof com.bingbaihanji.bdec.ast.stmt.SwitchStatement sw) {
            for (var cg : sw.cases()) {
                for (Statement c : cg.body()) {
                    collectScopedDeclNames(c, out);
                }
            }
        } else if (s instanceof com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement sy) {
            collectScopedDeclNames(sy.body(), out);
        }
    }

    /**
     * switch 声明提升:在 2+ case 体中声明的变量,提升为 switch 前的单一
     * 声明,case 体内的声明转为赋值.仅处理 case 体顶层声明(不递归嵌套控制流).
     */
    private List<Statement> hoistSwitchDecls(
            com.bingbaihanji.bdec.ast.stmt.SwitchStatement sw) {
        Map<String, Integer> declCount = new HashMap<>();
        Map<String, JavaType> declType = new HashMap<>();
        for (com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup cg : sw.cases()) {
            Set<String> bodyDecls = new HashSet<>();
            collectSwitchCaseDecls(cg.body(), bodyDecls);
            for (String name : bodyDecls) {
                declCount.merge(name, 1, Integer::sum);
                declType.putIfAbsent(name, switchCaseDeclType(cg.body(), name));
            }
        }
        Set<String> hoisted = new HashSet<>();
        for (var e : declCount.entrySet()) {
            if (e.getValue() >= 2) {
                JavaType first = declType.get(e.getKey());
                boolean allSame = true;
                for (var cg : sw.cases()) {
                    JavaType t = switchCaseDeclType(cg.body(), e.getKey());
                    if (t != null && first != null && !sameDeclType(first, t)) {
                        allSame = false;
                        break;
                    }
                }
                if (allSame) {
                    hoisted.add(e.getKey());
                }
            }
        }
        if (hoisted.isEmpty()) {
            return List.of(sw);
        }
        reportFallback(FallbackLevel.SEMANTIC_REPAIR,
                "hoist-switch-declarations", hoisted.toString());
        List<com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup> newCases
                = new ArrayList<>();
        for (com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup cg : sw.cases()) {
            newCases.add(new com.bingbaihanji.bdec.ast.stmt.SwitchStatement.CaseGroup(
                    cg.labels(), hoistSwitchCaseDecls(cg.body(), hoisted), cg.isDefault()));
        }
        List<Statement> pre = new ArrayList<>();
        for (String name : hoisted) {
            JavaType t = declType.get(name);
            pre.add(new VariableDeclaration(t != null ? t : JavaType.INT, name, null));
        }
        pre.add(sw.derived(new com.bingbaihanji.bdec.ast.stmt.SwitchStatement(
                sw.discriminant(), newCases, sw.isExpression())));
        return pre;
    }

    /** 收集 case 体顶层声明的变量名. */
    private void collectSwitchCaseDecls(List<Statement> body, Set<String> out) {
        for (Statement s : body) {
            if (s instanceof VariableDeclaration vd) {
                out.add(vd.name());
            }
        }
    }

    /** case 体中指定变量的声明类型. */
    private JavaType switchCaseDeclType(List<Statement> body, String name) {
        for (Statement s : body) {
            if (s instanceof VariableDeclaration vd && vd.name().equals(name)) {
                return vd.type();
            }
        }
        return null;
    }

    /** case 体中提升变量的声明转为赋值(复用 if 分支的转换). */
    private List<Statement> hoistSwitchCaseDecls(List<Statement> body, Set<String> hoisted) {
        List<Statement> out = new ArrayList<>();
        for (Statement s : body) {
            Statement t = hoistBranchDecls(s, hoisted);
            if (t != null) {
                out.add(t);
            }
        }
        return out;
    }

    /** 两个声明类型是否一致(按描述符/内部名/基本类型)。 */
    private static boolean sameDeclType(JavaType a, JavaType b) {
        if (a == null || b == null) {
            return false;
        }
        if (a.descriptor() != null && b.descriptor() != null) {
            return a.descriptor().equals(b.descriptor());
        }
        if (a.kind() != b.kind()) {
            return false;
        }
        return java.util.Objects.equals(a.internalName(), b.internalName());
    }

    /**
     * 修复三元 instanceof 模式变量的悬空声明:
     * {@code String s; return v instanceof String ? s : def;}
     * → {@code return v instanceof String s ? s : def;} (JLS 模式变量流作用域).
     */
    private List<Statement> repairPatternTernaryDecls(List<Statement> stmts) {
        List<Statement> out = new ArrayList<>(stmts);
        for (int i = 0; i + 1 < out.size(); i++) {
            if (!(out.get(i) instanceof VariableDeclaration vd)
                    || vd.initializer() != null) {
                continue;
            }
            if (!(out.get(i + 1) instanceof ReturnStatement rs)
                    || !(rs.value() instanceof com.bingbaihanji.bdec.ast.expr.CondExpr ce)) {
                continue;
            }
            String name = vd.name();
            boolean usedElsewhere = false;
            for (int j = 0; j < out.size(); j++) {
                if (j == i || j == i + 1) {
                    continue;
                }
                Set<String> refs = new HashSet<>();
                collectReferencedVars(out.get(j), refs);
                if (refs.contains(name)) {
                    usedElsewhere = true;
                    break;
                }
            }
            if (usedElsewhere) {
                continue;
            }
            Set<String> condRefs = new HashSet<>();
            collectVarNamesInExpr(ce.condition(), condRefs);
            Set<String> falseRefs = new HashSet<>();
            collectVarNamesInExpr(ce.falseExpr(), falseRefs);
            Set<String> trueRefs = new HashSet<>();
            collectVarNamesInExpr(ce.trueExpr(), trueRefs);
            if (condRefs.contains(name) || falseRefs.contains(name)
                    || !trueRefs.contains(name)) {
                continue;
            }
            // 条件须为 x instanceof T(旧 BinExpr 或 InstanceOfExpr)
            Expression tested = null;
            String typeName = null;
            Expression cond = ce.condition();
            if (cond instanceof BinExpr be
                    && be.operator() == com.bingbaihanji.bdec.ast.expr.BinaryOperator.INSTANCEOF
                    && be.right() instanceof VarExpr tv) {
                tested = be.left();
                typeName = tv.name();
            } else if (cond instanceof com.bingbaihanji.bdec.ast.expr.InstanceOfExpr ioe
                    && ioe.targetType() != null) {
                tested = ioe.operand();
                String internal = ioe.targetType().internalName();
                int cut = Math.max(internal == null ? -1 : internal.lastIndexOf('/'),
                        internal == null ? -1 : internal.lastIndexOf('$'));
                typeName = internal == null ? null
                        : (cut >= 0 ? internal.substring(cut + 1) : internal);
            }
            if (tested == null || typeName == null || typeName.contains(" ")) {
                continue;
            }
            reportFallback(FallbackLevel.SEMANTIC_REPAIR,
                    "repair-pattern-ternary", name + " instanceof " + typeName);
            Expression newCond = new BinExpr(
                    com.bingbaihanji.bdec.ast.expr.BinaryOperator.INSTANCEOF,
                    tested, new VarExpr(typeName + " " + name));
            var folded = new com.bingbaihanji.bdec.ast.expr.CondExpr(newCond, ce.trueExpr(), ce.falseExpr());
            out.set(i + 1, Statement.folded(new ReturnStatement(folded), vd, rs));
            out.remove(i);
            i--;
        }
        return out;
    }

    /**
     * 提升 if 分支内声明但 if 之后仍被引用的变量到 if 之前.
     *
     * <p>典型场景:三元表达式/模式匹配被结构化时,分支里产生
     * {@code T p = (T) x;} 声明,而汇合点的三元表达式引用 p,
     * p 原作用域仅在分支内导致"找不到符号".提升为
     * {@code T p = <默认值>;} 前置,分支内声明改赋值即可编译.</p>
     */
    private List<Statement> hoistBranchReferencedDecls(List<Statement> stmts) {
        List<Statement> out = new ArrayList<>();
        Set<String> parentDeclared = new HashSet<>();
        for (Statement c : stmts) {
            if (c instanceof VariableDeclaration vd) {
                parentDeclared.add(vd.name());
            }
        }
        for (int i = 0; i < stmts.size(); i++) {
            Statement c = stmts.get(i);
            if (!(c instanceof IfStatement ifs)) {
                out.add(c);
                continue;
            }
            Set<String> laterUsed = new HashSet<>();
            Set<String> laterDeclared = new HashSet<>();
            for (int j = i + 1; j < stmts.size(); j++) {
                collectDirectReferencedVars(stmts.get(j), laterUsed);
                List<VariableDeclaration> laterDecls = new ArrayList<>();
                collectDeclsDeep(stmts.get(j), laterDecls);
                for (VariableDeclaration ld : laterDecls) {
                    laterDeclared.add(ld.name());
                }
            }
            if (laterUsed.isEmpty()) {
                out.add(c);
                continue;
            }
            // 仅检查分支顶层直接声明(不深入分支内嵌的嵌套 if/循环/switch,
            // 否则不同分支内同名的模式变量会被误当同一变量提升到外层).
            List<VariableDeclaration> found = new ArrayList<>();
            collectDirectDecls(ifs.thenBranch(), found);
            collectDirectDecls(ifs.elseBranch(), found);
            List<VariableDeclaration> hoistDecls = new ArrayList<>();
            Set<String> hoistNames = new HashSet<>();
            for (VariableDeclaration vd : found) {
                String name = vd.name();
                if (laterUsed.contains(name) && !parentDeclared.contains(name)
                        && !laterDeclared.contains(name) && hoistNames.add(name)) {
                    hoistDecls.add(vd);
                }
            }
            if (hoistNames.isEmpty()) {
                out.add(c);
                continue;
            }
            reportFallback(FallbackLevel.SEMANTIC_REPAIR,
                    "hoist-branch-referenced-declarations", hoistNames.toString());
            for (VariableDeclaration vd : hoistDecls) {
                out.add(new VariableDeclaration(vd.type(), vd.name(),
                        defaultVal(vd.type())));
            }
            Statement thenB = demoteDeclarations(ifs.thenBranch(), hoistNames);
            Statement elseB = ifs.elseBranch() != null
                    ? demoteDeclarations(ifs.elseBranch(), hoistNames) : null;
            out.add(ifs.derived(new IfStatement(ifs.condition(),
                    thenB != null ? thenB : new BlockStatement(List.of()), elseB)));
        }
        return out;
    }

    /** 收集分支体顶层直接声明(若为 Block 仅取其直属声明,不进入嵌套控制流). */
    private void collectDirectDecls(Statement branch, List<VariableDeclaration> out) {
        if (branch == null) {
            return;
        }
        if (branch instanceof VariableDeclaration vd) {
            out.add(vd);
        } else if (branch instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                if (c instanceof VariableDeclaration vd) {
                    out.add(vd);
                }
            }
        }
    }

    /** 收集后续同层语句顶层的变量引用(不深入其内部嵌套控制流,避免同名误判). */
    private void collectDirectReferencedVars(Statement s, Set<String> out) {
        if (s == null || s instanceof IfStatement || s instanceof LoopStatement
                || s instanceof TryStatement
                || s instanceof com.bingbaihanji.bdec.ast.stmt.SwitchStatement
                || s instanceof com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement) {
            return;
        }
        if (s instanceof VariableDeclaration vd && vd.initializer() != null) {
            collectVarNamesInExpr(vd.initializer(), out);
        } else if (s instanceof ReturnStatement rs && rs.value() != null) {
            collectVarNamesInExpr(rs.value(), out);
        } else if (s instanceof ExpressionStatement es) {
            collectVarNamesInExpr(es.expression(), out);
        } else if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                collectDirectReferencedVars(c, out);
            }
        }
    }

    /** 收集分支体中顶层声明的变量名(不递归进入嵌套控制流). */
    private void collectBranchDecls(Statement s, Set<String> out) {
        if (s instanceof VariableDeclaration vd) {
            out.add(vd.name());
        } else if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                if (c instanceof VariableDeclaration vd) {
                    out.add(vd.name());
                }
            }
        }
    }

    /** 查找分支体中某变量的声明类型(用于提升后的 {@code Type y;} 前置声明). */
    private JavaType branchDeclType(Statement s, String name) {
        if (s instanceof VariableDeclaration vd && vd.name().equals(name)) {
            return vd.type();
        }
        if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                if (c instanceof VariableDeclaration vd && vd.name().equals(name)) {
                    return vd.type();
                }
            }
        }
        return null;
    }

    /** 构造器体:把 super()/this() 调用移到首句(JLS super 必须第一).
     *  javac 对捕获局部变量的局部类在字节码里把 val$X 赋值放在 super() 之前,
     *  源码必须反之. */
    private Statement fixConstructorSuperOrder(Statement body) {
        if (!(body instanceof BlockStatement bs)) {
            return body;
        }
        List<Statement> stmts = new ArrayList<>(bs.statements());
        int superIdx = -1;
        for (int i = 0; i < stmts.size(); i++) {
            if (isCtorDelegation(stmts.get(i))) {
                superIdx = i;
                break;
            }
        }
        if (superIdx > 0) {
            reportFallback(FallbackLevel.COMPILE_SAFETY_NET,
                    "constructor-super-order", null);
            Statement superCall = stmts.remove(superIdx);
            stmts.add(0, superCall);
        }
        return new BlockStatement(stmts);
    }

    /** 将分支体中已提升变量的声明转为赋值语句(无初始化器则删除该声明). */

    /** 语句是否为 super()/this() 构造器委托调用. */
    private boolean isCtorDelegation(Statement s) {
        if (!(s instanceof ExpressionStatement es)) {
            return false;
        }
        if (!(es.expression() instanceof InvocationExpr inv)) {
            return false;
        }
        String name = inv.methodName();
        return "super".equals(name) || "this".equals(name);
    }

    private Statement hoistBranchDecls(Statement s, Set<String> hoisted) {
        if (s instanceof VariableDeclaration vd && hoisted.contains(vd.name())) {
            if (vd.initializer() != null) {
                return vd.derived(new ExpressionStatement(
                        new AssignExpr(new VarExpr(vd.name()), vd.initializer())));
            }
            return null; // 无初始化器,声明已提升到 if 之前,此处删除
        }
        if (s instanceof BlockStatement bs) {
            List<Statement> out = new ArrayList<>();
            for (Statement c : bs.statements()) {
                Statement transformed = hoistBranchDecls(c, hoisted);
                if (transformed != null) {
                    out.add(transformed);
                }
            }
            return new BlockStatement(out);
        }
        return s;
    }

    /**
     * 从 instanceof 模式中收集模式变量名.
     * 模式形如 VarExpr("RecordDemo(String name, int age)")——
     * 解析括号内的 "Type name" 令牌,提取变量名.
     *
     * @param e   条件表达式
     * @param out 输出集合,收集到的模式变量名将添加至此
     */
    private void collectPatternVars(Expression e, Set<String> out) {
        if (e instanceof BinExpr b
                && b.operator() == com.bingbaihanji.bdec.ast.expr.BinaryOperator.INSTANCEOF
                && b.right() instanceof VarExpr tv) {
            String pattern = tv.name();
            int open = pattern.indexOf('(');
            if (open >= 0) {
                // 记录解构模式:RecordDemo(String name, int age)
                int close = pattern.lastIndexOf(')');
                if (close > open) {
                    String[] parts = pattern.substring(open + 1, close).split(",");
                    for (String p : parts) {
                        String[] tokens = p.trim().split("\\s+");
                        if (tokens.length >= 2) {
                            out.add(tokens[tokens.length - 1]);
                        }
                    }
                }
            } else {
                // 简单类型模式:Type name(如 "String s")
                String[] tokens = pattern.trim().split("\\s+");
                if (tokens.length >= 2) {
                    out.add(tokens[tokens.length - 1]);
                }
            }
        } else if (e instanceof UnExpr u) {
            collectPatternVars(u.operand(), out);
        }
    }

    /** 收集块(含嵌套)内所有 instanceof 模式变量名,纳入已声明集合. */
    private void collectPatternVarsInBlock(Statement s, Set<String> out) {
        if (s instanceof BlockStatement bs) {
            for (Statement c : bs.statements()) {
                collectPatternVarsInStmt(c, out);
            }
        } else {
            collectPatternVarsInStmt(s, out);
        }
    }

    /** 单条语句内 instanceof 模式变量(条件/返回值/初始化器等表达式). */
    private void collectPatternVarsInStmt(Statement s, Set<String> out) {
        if (s instanceof IfStatement i) {
            collectPatternVars(i.condition(), out);
            collectPatternVarsInBlock(i.thenBranch(), out);
            if (i.elseBranch() != null) {
                collectPatternVarsInBlock(i.elseBranch(), out);
            }
        } else if (s instanceof ReturnStatement rs && rs.value() != null) {
            collectPatternVarsInExpr(rs.value(), out);
        } else if (s instanceof ExpressionStatement es) {
            collectPatternVarsInExpr(es.expression(), out);
        } else if (s instanceof VariableDeclaration vd && vd.initializer() != null) {
            collectPatternVarsInExpr(vd.initializer(), out);
        } else if (s instanceof ThrowStatement ts && ts.expression() != null) {
            collectPatternVarsInExpr(ts.expression(), out);
        }
    }

    /** 递归收集表达式中的 instanceof 模式变量(仅 "Type name" 简单模式). */
    private void collectPatternVarsInExpr(Expression e, Set<String> out) {
        if (e instanceof BinExpr b
                && b.operator() == com.bingbaihanji.bdec.ast.expr.BinaryOperator.INSTANCEOF
                && b.right() instanceof VarExpr tv) {
            String[] tokens = tv.name().trim().split("\\s+");
            if (tokens.length >= 2) {
                out.add(tokens[tokens.length - 1]);
            }
        }
        if (e instanceof BinExpr b) {
            collectPatternVarsInExpr(b.left(), out);
            collectPatternVarsInExpr(b.right(), out);
        } else if (e instanceof com.bingbaihanji.bdec.ast.expr.CondExpr cn) {
            collectPatternVarsInExpr(cn.condition(), out);
            collectPatternVarsInExpr(cn.trueExpr(), out);
            collectPatternVarsInExpr(cn.falseExpr(), out);
        } else if (e instanceof UnExpr u) {
            collectPatternVarsInExpr(u.operand(), out);
        } else if (e instanceof com.bingbaihanji.bdec.ast.expr.CastExpr ce) {
            collectPatternVarsInExpr(ce.operand(), out);
        } else if (e instanceof com.bingbaihanji.bdec.ast.expr.InvocationExpr inv) {
            for (Expression a : inv.arguments()) {
                collectPatternVarsInExpr(a, out);
            }
            if (inv.target() != null) {
                collectPatternVarsInExpr(inv.target(), out);
            }
        } else if (e instanceof com.bingbaihanji.bdec.ast.expr.ArrayAccessExpr aa) {
            collectPatternVarsInExpr(aa.array(), out);
            collectPatternVarsInExpr(aa.index(), out);
        }
    }

    /**
     * 递归收集语句中引用的所有变量名.
     *
     * @param s   待遍历的语句
     * @param out 输出集合,收集到的变量名将添加至此
     */
    private void collectVarNames(Statement s, Set<String> out) {
        if (s instanceof ExpressionStatement es) {
            collectVarNamesInExpr(es.expression(), out);
        } else if (s instanceof ReturnStatement rs && rs.value() != null) {
            collectVarNamesInExpr(rs.value(), out);
        } else if (s instanceof ThrowStatement ts && ts.expression() != null) {
            collectVarNamesInExpr(ts.expression(), out);
        } else if (s instanceof IfStatement i) {
            // 仅收集条件中的变量.分支体有独立作用域,
            // 由递归 fix() 处理——此处收集会把分支体内引用的
            // 变量(如记录模式的 name/age)错误地提升到外层声明.
            collectVarNamesInExpr(i.condition(), out);
        } else if (s instanceof VariableDeclaration vd && vd.initializer() != null) {
            collectVarNamesInExpr(vd.initializer(), out);
        }
    }

    /**
     * 递归收集表达式中引用的所有变量名.
     *
     * @param e   待遍历的表达式
     * @param out 输出集合
     */
    private void collectVarNamesInExpr(Expression e, Set<String> out) {
        switch (e) {
            case null -> {
                return;
            }
            case VarExpr v -> {
                // 合法局部变量名才可能是变量引用.表达式翻译对匿名合成类
                // (如 FillRenderer$1)静态字段所有者按最后一个 '$' 截断,产生
                // VarExpr("1") 这类非法标识符占位,不能当未声明变量自动补声明.
                if (isValidIdentifier(v.name())) {
                    out.add(v.name());
                }
            }
            case BinExpr b -> {
                collectVarNamesInExpr(b.left(), out);
                collectVarNamesInExpr(b.right(), out);
            }
            case UnExpr u -> collectVarNamesInExpr(u.operand(), out);
            case InvocationExpr inv -> {
                if (inv.target() != null) {
                    collectVarNamesInExpr(inv.target(), out);
                }
                for (Expression a : inv.arguments()) {
                    collectVarNamesInExpr(a, out);
                }
            }
            case FieldAccessExpr fa when fa.target() != null -> {
                // 静态字段访问的目标是类型名(如 System.out,
                // java.util.concurrent.TimeUnit.SECONDS,int.class 的 "int"),
                // 不是局部变量——仅收集实例字段访问的真实变量目标.
                if (!(fa.target() instanceof VarExpr tv && SourceCleanupSupport.isTypeName(tv.name()))) {
                    collectVarNamesInExpr(fa.target(), out);
                }
            }
            case AssignExpr a -> {
                collectVarNamesInExpr(a.target(), out);
                collectVarNamesInExpr(a.value(), out);
            }
            case NewExpr ne -> {
                // 对象创建实参含变量引用(如 new IllegalArgumentException("..." + v))
                for (Expression a : ne.constructorArgs()) {
                    collectVarNamesInExpr(a, out);
                }
                for (Expression d : ne.dimensions()) {
                    collectVarNamesInExpr(d, out);
                }
                // 数组初始化器元素(new float[]{pts[i1], ...})同样是真实引用
                for (Expression a : ne.arrayInitializer()) {
                    collectVarNamesInExpr(a, out);
                }
            }
            case com.bingbaihanji.bdec.ast.expr.CastExpr ce -> collectVarNamesInExpr(ce.operand(), out);
            case com.bingbaihanji.bdec.ast.expr.CondExpr cn -> {
                collectVarNamesInExpr(cn.condition(), out);
                collectVarNamesInExpr(cn.trueExpr(), out);
                collectVarNamesInExpr(cn.falseExpr(), out);
            }
            case com.bingbaihanji.bdec.ast.expr.ArrayAccessExpr aa -> {
                collectVarNamesInExpr(aa.array(), out);
                collectVarNamesInExpr(aa.index(), out);
            }
            default -> {
            }
        }
    }

    /**
     * 判断名称是否为 Java 内置关键字/字面量.
     *
     * @param name 待检查的名称
     * @return 若为内置关键字或字面量返回 {@code true}
     */
    private boolean isBuiltin(String name) {
        return "null".equals(name) || "this".equals(name)
                || "true".equals(name) || "false".equals(name)
                || "super".equals(name);
    }

    /**
     * 判断名称是否为合法 Java 标识符.
     *
     * <p>用于过滤表达式翻译产生的 "1" 等非法变量名占位,避免被误当
     * 未声明局部变量自动补声明.</p>
     *
     * @param name 待检查的名称,可为 null
     * @return 若为合法标识符(且非 Java 9+ 保留的单独下划线)返回 {@code true}
     */
    private static boolean isValidIdentifier(String name) {
        if (name == null || name.isEmpty() || "_".equals(name)
                || !Character.isJavaIdentifierStart(name.charAt(0))) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            if (!Character.isJavaIdentifierPart(name.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * 根据 Java 类型返回对应的默认值表达式.
     *
     * @param t Java 类型
     * @return 默认值表达式(整型为 0,浮点为 0.0,布尔为 false,对象为 null)
     */
    private Expression defaultVal(JavaType t) {
        if (t == null) {
            return new VarExpr("null");
        }
        return switch (t.kind()) {
            case INT, SHORT, BYTE, CHAR -> new LitExpr(0, JavaType.INT);
            case LONG -> new LitExpr(0L, JavaType.LONG);
            case FLOAT -> new LitExpr(0.0f, JavaType.FLOAT);
            case DOUBLE -> new LitExpr(0.0d, JavaType.DOUBLE);
            case BOOLEAN -> new LitExpr(false, JavaType.BOOLEAN);
            default -> new VarExpr("null");
        };
    }

    /** this.clone() → super.clone() 的表达式重写. */
    private static final class CloneCallRewriter extends com.bingbaihanji.bdec.ast.rewrite.AstTransformer {

        @Override
        protected Expression transformInvocation(InvocationExpr e) {
            if ("clone".equals(e.methodName())
                    && e.target() instanceof VarExpr v
                    && "this".equals(v.name())) {
                return new InvocationExpr(new VarExpr("super"), "clone",
                        e.arguments(), e.returnType());
            }
            return super.transformInvocation(e);
        }
    }
}
