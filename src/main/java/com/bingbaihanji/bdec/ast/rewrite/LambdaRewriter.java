package com.bingbaihanji.bdec.ast.rewrite;

import com.bingbaihanji.bdec.DecompileContext;
import com.bingbaihanji.bdec.ast.AstNode;
import com.bingbaihanji.bdec.ast.CompilationUnit;
import com.bingbaihanji.bdec.ast.TypeDeclaration;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.InvocationExpr;
import com.bingbaihanji.bdec.ast.expr.LambdaExpr;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.NewExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.MethodDeclaration;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.bytecode.model.ClassFileModel;
import com.bingbaihanji.bdec.bytecode.model.MethodModel;
import com.bingbaihanji.bdec.bytecode.model.constantpool.BootstrapMethodEntry;
import com.bingbaihanji.bdec.cfg.CfgBuilder;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.ir.IrBuilder;
import com.bingbaihanji.bdec.ir.LinearIr;
import com.bingbaihanji.bdec.semantic.SemanticReconstructor;
import com.bingbaihanji.bdec.structuring.ControlFlowStructurer;
import com.bingbaihanji.bdec.structuring.StructuredMethod;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.util.ParameterNameResolver;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lambda 表达式重写器,检测 {@code invokedynamic} / {@code LambdaMetafactory} 模式,
 * 将其转换为 Java lambda 表达式.
 *
 * <p>在 IR/AST 层面的模式:
 * <pre>
 *   invokeDynamic("lambda$method$0", ...)  →  (args) -> body
 *   invokeDynamic("methodRef", ...)        →  Class::method
 * </pre>
 *
 * <p>利用类文件中的引导方法数据来解析函数式接口类型,目标方法句柄和捕获的参数.
 *
 * <p>设计参考 CFR 的 {@code LambdaExpressionRewriter}
 * 和 Vineflower 的 {@code LambdaProcessor}.
 */
public class LambdaRewriter implements RewriteRule {

    /** 嵌套 lambda 临时变量重命名序号(避免与外围方法同名 tmp 局部变量冲突). */
    private int lambdaTmpSeq = 0;

    /** 在类文件中按名称查找 lambda 合成方法 */
    private static MethodModel findLambdaMethod(ClassFileModel cfm, String methodName) {
        for (MethodModel m : cfm.methods()) {
            if (methodName.equals(m.name())) {
                return m;
            }
        }
        return null;
    }

    /**
     * 若方法体为单条 "return expr;" 语句,则提取其中的表达式.
     * 也尝试将 boolean if-else-return 模式折叠为表达式:
     * <pre>
     *   if (cond) { return true; } return false;  →  return cond;
     *   if (cond) { return false; } return true;  →  return !cond;
     * </pre>
     * 若方法体包含多条语句或不是简单 return 语句,则返回 null.
     */
    private static Expression extractReturnExpr(BlockStatement body) {
        List<Statement> stmts = body.statements();
        // 单条 return expr; 直接提取
        if (stmts.size() == 1 && stmts.get(0) instanceof ReturnStatement rs
                && rs.value() != null) {
            return rs.value();
        }
        // boolean if-else-return 折叠:if (cond) { return true; } return false;
        Expression collapsed = collapseBooleanIfReturn(stmts);
        if (collapsed != null) {
            return collapsed;
        }
        // 处理 if(cond) return false; 无 else 且无尾随 return 的情况
        // (共享合并块中的 return 被 if-else 结构吸收后导致)
        collapsed = collapseIfReturnFalse(body);
        if (collapsed != null) {
            return collapsed;
        }
        // void 方法调用 lambda(如 e -> result.put(...)):合成方法体形如
        // { <孤儿 e;> result.put(...); return; }.剥离孤儿纯表达式与尾部
        // return;,提取唯一表达式语句为表达式体.
        List<Statement> filtered = new ArrayList<>();
        for (Statement s : stmts) {
            if (isOrphanPureExpr(s)) {
                continue;
            }
            if (s instanceof ReturnStatement rs && rs.value() == null) {
                continue; // void return
            }
            filtered.add(s);
        }
        if (filtered.size() == 1 && filtered.get(0) instanceof ExpressionStatement es
                && es.expression() != null) {
            return es.expression();
        }
        return null;
    }

    /** 孤立的纯表达式语句(裸 VarExpr/字面量,如 lambda 参数 e; 的孤儿 LOAD). */
    private static boolean isOrphanPureExpr(Statement s) {
        if (!(s instanceof com.bingbaihanji.bdec.ast.stmt.ExpressionStatement es)) {
            return false;
        }
        Expression e = es.expression();
        return e instanceof VarExpr
                || e instanceof com.bingbaihanji.bdec.ast.expr.LitExpr
                || e instanceof com.bingbaihanji.bdec.ast.expr.CastExpr ce
                && ce.operand() instanceof VarExpr;
    }

    /**
     * 识别并折叠 boolean if-else-return 模式.
     * 模式1:if (cond) { return true; } return false; → cond
     * 模式2:if (cond) { return false; } return true; → !cond
     * 模式3:if (cond) { return true; } else { return false; } → cond
     * 模式4:if (cond) { return false; } else { return true; } → !cond
     */
    private static Expression collapseBooleanIfReturn(List<Statement> stmts) {
        // 模式1/2:两条语句(if + trailing return)
        if (stmts.size() == 2
                && stmts.get(0) instanceof IfStatement ifStmt
                && ifStmt.elseBranch() == null
                && stmts.get(1) instanceof ReturnStatement trailingReturn) {
            ReturnStatement thenRet = getSingleReturnFromBlock(ifStmt.thenBranch());
            if (thenRet == null) {
                return null;
            }
            return tryCollapseBoolean(ifStmt.condition(), thenRet, trailingReturn);
        }
        // 模式3/4:单条 if-else 语句
        if (stmts.size() == 1
                && stmts.get(0) instanceof IfStatement ifStmt
                && ifStmt.elseBranch() != null) {
            ReturnStatement thenRet = getSingleReturnFromBlock(ifStmt.thenBranch());
            ReturnStatement elseRet = getSingleReturnFromBlock(ifStmt.elseBranch());
            if (thenRet == null || elseRet == null) {
                return null;
            }
            return tryCollapseBoolean(ifStmt.condition(), thenRet, elseRet);
        }
        return null;
    }

    /** 从语句块中提取单条 return 语句,块内必须有且仅有一条 return */
    private static ReturnStatement getSingleReturnFromBlock(Statement s) {
        if (s instanceof ReturnStatement rs && rs.value() != null) {
            return rs;
        }
        if (s instanceof BlockStatement bs && bs.statements().size() == 1
                && bs.statements().get(0) instanceof ReturnStatement rs
                && rs.value() != null) {
            return rs;
        }
        return null;
    }

    /**
     * 处理 if(cond) return false; (无 else 且无尾随 return)的特殊情况.
     * 当共享合并块中有 return true 且被 if-else 结构吸收时,
     * if 分支体退化为仅有 then 无 else 的形式.此时将条件取反即可得到表达式形式.
     */
    private static Expression collapseIfReturnFalse(Statement s) {
        if (!(s instanceof BlockStatement bs) || bs.statements().size() != 1) {
            return null;
        }
        Statement only = bs.statements().get(0);
        if (!(only instanceof IfStatement ifStmt) || ifStmt.elseBranch() != null) {
            return null;
        }
        ReturnStatement thenRet = getSingleReturnFromBlock(ifStmt.thenBranch());
        if (thenRet == null) {
            return null;
        }
        // if (cond) { return false; } → !cond
        if (isBooleanLiteral(thenRet.value(), false)) {
            return new com.bingbaihanji.bdec.ast.expr.UnExpr(
                    com.bingbaihanji.bdec.ast.expr.UnaryOperator.NOT,
                    ifStmt.condition());
        }
        // if (cond) { return true; } → cond
        if (isBooleanLiteral(thenRet.value(), true)) {
            return ifStmt.condition();
        }
        return null;
    }

    /**
     * 尝试折叠 boolean 模式:thenRet 和 trailingRet 必须为一个 true 一个 false.
     * @return cond 或 !cond,或 null
     */
    private static Expression tryCollapseBoolean(Expression cond,
                                                 ReturnStatement thenRet, ReturnStatement trailingRet) {
        boolean thenIsTrue = isBooleanLiteral(thenRet.value(), true);
        boolean thenIsFalse = isBooleanLiteral(thenRet.value(), false);
        boolean otherIsTrue = isBooleanLiteral(trailingRet.value(), true);
        boolean otherIsFalse = isBooleanLiteral(trailingRet.value(), false);

        // then=true, other=false → cond (then 分支是 true,所以条件为真时执行 then)
        if (thenIsTrue && otherIsFalse) {
            return cond;
        }
        // then=false, other=true → !cond
        if (thenIsFalse && otherIsTrue) {
            return new com.bingbaihanji.bdec.ast.expr.UnExpr(
                    com.bingbaihanji.bdec.ast.expr.UnaryOperator.NOT, cond);
        }
        return null;
    }

    private static boolean isBooleanLiteral(Expression e, boolean expected) {
        if (e instanceof LitExpr lit && lit.value() instanceof Boolean b) {
            return b.booleanValue() == expected;
        }
        return false;
    }

    /**
     * 从块体中移除结尾的合成 return 语句.
     * 对于表达式式 lambda,将最后的 "return expr;" 转换为 "expr;".
     * 对于块式 lambda,移除结构化过程中添加的合成返回值.
     */
    private static BlockStatement stripOuterReturn(BlockStatement body) {
        List<Statement> stmts = new ArrayList<>(body.statements());
        // 移除非 void 方法中结构化器添加的结尾合成 "return null/0/false"
        if (!stmts.isEmpty()) {
            Statement last = stmts.get(stmts.size() - 1);
            if (last instanceof ReturnStatement rs && rs.value() instanceof LitExpr lit
                    && (lit.value() == null || lit.value() instanceof Number n
                    && n.intValue() == 0 || Boolean.FALSE.equals(lit.value()))) {
                stmts.remove(stmts.size() - 1);
            }
        }
        return new BlockStatement(stmts);
    }

    /** 块体是否已以 return/throw 结尾(或 if-else 两分支均终止). */
    private static boolean endsWithReturnOrThrow(BlockStatement body) {
        List<Statement> st = body.statements();
        if (st.isEmpty()) {
            return false;
        }
        Statement last = st.get(st.size() - 1);
        if (last instanceof ReturnStatement || last instanceof com.bingbaihanji.bdec.ast.stmt.ThrowStatement) {
            return true;
        }
        if (last instanceof IfStatement i && i.elseBranch() != null) {
            return blockTerminates(i.thenBranch()) && blockTerminates(i.elseBranch());
        }
        if (last instanceof com.bingbaihanji.bdec.ast.stmt.TryStatement) {
            return blockTerminates(last);
        }
        return false;
    }

    private static boolean blockTerminates(Statement s) {
        if (s instanceof ReturnStatement || s instanceof com.bingbaihanji.bdec.ast.stmt.ThrowStatement) {
            return true;
        }
        if (s instanceof BlockStatement bs) {
            return endsWithReturnOrThrow(bs);
        }
        if (s instanceof IfStatement i && i.elseBranch() != null) {
            return blockTerminates(i.thenBranch()) && blockTerminates(i.elseBranch());
        }
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.TryStatement t) {
            // try 体与所有 catch 体都终止时,try 语句不会正常完成
            if (!blockTerminates(t.tryBody())) {
                return false;
            }
            for (var cc : t.catchClauses()) {
                if (!blockTerminates(cc.body())) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static BlockStatement appendStatement(BlockStatement body, Statement extra) {
        List<Statement> stmts = new ArrayList<>(body.statements());
        stmts.add(extra);
        return new BlockStatement(stmts);
    }

    /** 根据返回类型生成默认返回字面量(lambda 块体缺省返回补齐用). */
    private static Expression defaultReturnLiteral(com.bingbaihanji.bdec.type.JavaType t) {
        if (t == null) {
            return new LitExpr(null, com.bingbaihanji.bdec.type.JavaType.classType("java/lang/Object"));
        }
        return switch (t.kind()) {
            case BOOLEAN -> new LitExpr(false, com.bingbaihanji.bdec.type.JavaType.BOOLEAN);
            case BYTE, SHORT, INT -> new LitExpr(0, com.bingbaihanji.bdec.type.JavaType.INT);
            case LONG -> new LitExpr(0L, com.bingbaihanji.bdec.type.JavaType.LONG);
            case FLOAT -> new LitExpr(0.0f, com.bingbaihanji.bdec.type.JavaType.FLOAT);
            case DOUBLE -> new LitExpr(0.0d, com.bingbaihanji.bdec.type.JavaType.DOUBLE);
            case CHAR -> new LitExpr(' ', com.bingbaihanji.bdec.type.JavaType.CHAR);
            default -> new LitExpr(null, t);
        };
    }

    /** 收集语句/表达式中声明的 tmpN 临时变量名(跳过嵌套 lambda 体). */
    private static void collectTmpNames(AstNode node, java.util.Set<String> out) {
        if (node == null || node instanceof LambdaExpr) {
            return;
        }
        if (node instanceof VariableDeclaration vd && vd.name() != null
                && vd.name().startsWith("tmp")) {
            out.add(vd.name());
        }
        for (AstNode c : node.children()) {
            collectTmpNames(c, out);
        }
    }

    /** 将 lambda 体内的 tmpN 局部变量重命名为唯一名字,避免与外围方法变量同名冲突. */
    private BlockStatement renameLambdaTmpVars(BlockStatement body) {
        java.util.Set<String> names = new java.util.HashSet<>();
        collectTmpNames(body, names);
        if (names.isEmpty()) {
            return body;
        }
        String suffix = "_l" + (++lambdaTmpSeq);
        java.util.Map<String, String> mapping = new java.util.HashMap<>();
        for (String n : names) {
            mapping.put(n, n + suffix);
        }
        Statement renamed = new TmpRenamer(mapping).transformStmt(body);
        return renamed instanceof BlockStatement bs ? bs : body;
    }

    /** 按映射重命名变量引用(lambda 形参冲突改名用;递归进入嵌套 lambda). */
    private static final class VarRenamer extends AstTransformer {
        private final java.util.Map<String, String> mapping;

        VarRenamer(java.util.Map<String, String> mapping) {
            this.mapping = mapping;
        }

        @Override
        protected Expression transformVarExpr(VarExpr e) {
            String newName = mapping.get(e.name());
            return newName != null ? new VarExpr(newName) : e;
        }
    }

    /** 按映射重命名 tmp 变量声明与引用. */
    private static final class TmpRenamer extends AstTransformer {
        private final java.util.Map<String, String> mapping;

        TmpRenamer(java.util.Map<String, String> mapping) {
            this.mapping = mapping;
        }

        @Override
        protected Statement transformVarDecl(VariableDeclaration s) {
            Expression init = s.initializer() != null ? transformExpr(s.initializer()) : null;
            String newName = mapping.getOrDefault(s.name(), s.name());
            if (init == s.initializer() && newName.equals(s.name())) {
                return s;
            }
            return Statement.inheritSourceOffset(s,
                    new VariableDeclaration(s.type(), newName, init, s.typeAnnotations()));
        }

        @Override
        protected Expression transformVarExpr(VarExpr e) {
            String newName = mapping.get(e.name());
            return newName != null ? new VarExpr(newName) : e;
        }

        @Override
        protected Expression transformLambda(LambdaExpr e) {
            return e; // 嵌套 lambda 已在自己的 pass 中重命名
        }
    }

    /** 检测表达式是否为孤立的 lambda 占位符(不应作为独立语句存在的 lambda) */
    private static boolean isOrphanLambda(Expression e) {
        if (e instanceof LambdaExpr lambda && !lambda.isMethodRef()
                && lambda.bodyExpr() instanceof VarExpr ve
                && ve.name().startsWith("/* lambda")) {
            return true;
        }
        return false;
    }

    /** 从 lambda 合成方法中提取参数列表(类型优先使用 Signature 属性,名称来自 LVT) */
    private static List<LambdaExpr.Param> buildLambdaParams(MethodModel m, int capturedCount) {
        List<LambdaExpr.Param> params = new ArrayList<>();
        // 优先使用 Signature 属性获取泛型参数类型(而非擦除后的描述符类型).
        // 例如 lambda 方法描述符为 (Object,Object)Object,
        // 但 Signature 为 (Integer,Integer)Integer.
        JavaType[] paramTypes = m.parameterTypes();
        String sig = m.signature();
        if (sig != null && !sig.isEmpty()) {
            JavaType[] sigTypes = com.bingbaihanji.bdec.bytecode.parser.SignatureParser
                    .parseMethodSignature(sig);
            if (sigTypes != null && sigTypes.length == paramTypes.length + 1) {
                // sigTypes = [paramTypes..., returnType]
                paramTypes = new JavaType[paramTypes.length];
                System.arraycopy(sigTypes, 0, paramTypes, 0, paramTypes.length);
            }
        }
        String[] names = ParameterNameResolver.resolveNames(m, "arg");
        // 合成方法的前 capturedCount 个参数是被捕获的外部变量(this/局部变量),
        // 而非 lambda 自身的形参——javac 把捕获变量编码为合成方法的前导参数,
        // 真正的 lambda 形参紧随其后.跳过前导捕获参数,仅保留 lambda 形参,
        // 否则 `() -> x + 1` 会被误渲染为 `(int x) -> x + 1`(捕获变量当形参).
        for (int i = capturedCount; i < paramTypes.length; i++) {
            String name = i < names.length ? names[i] : ("arg" + i);
            params.add(new LambdaExpr.Param(name, paramTypes[i]));
        }
        return params;
    }


    @Override
    public String name() {return "lambda";}

    @Override
    public RewriteRuleKind kind() {return RewriteRuleKind.LAMBDA;}

    @Override
    public CompilationUnit rewrite(CompilationUnit unit, DecompileContext context) {
        List<BootstrapMethodEntry> bootstrapMethods = context.bootstrapMethods();
        ClassFileModel cfm = context.classFile();

        List<TypeDeclaration> types = new ArrayList<>();
        for (TypeDeclaration td : unit.types()) {
            types.add(rewriteType(td, bootstrapMethods, cfm, context));
        }
        return new CompilationUnit(unit.packageName(), unit.imports(), types, unit.innerClassNames());
    }

    /** 重写类型声明,过滤掉 lambda 合成方法并重写方法体 */
    private TypeDeclaration rewriteType(TypeDeclaration td,
                                        List<BootstrapMethodEntry> bootstrapMethods,
                                        ClassFileModel cfm,
                                        DecompileContext ctx) {
        List<AstNode> members = new ArrayList<>();
        for (AstNode m : td.children()) {
            if (m instanceof MethodDeclaration md) {
                // 过滤 lambda 合成方法:lambda$xxx$N 或方法引用桥接方法
                if (isLambdaSyntheticMethod(md)) {
                    continue;
                }
                // lambda 形参不得遮蔽外层方法参数/局部变量(JLS 15.27.1),
                // 收集外层已声明名称供 buildLambdaBody 在冲突时重命名 lambda 形参.
                Set<String> outerNames = new HashSet<>();
                if (md.parameterNames() != null) {
                    outerNames.addAll(java.util.Arrays.asList(md.parameterNames()));
                }
                collectOuterDeclaredNames(md.body(), outerNames);
                LambdaTransformer transformer = new LambdaTransformer(
                        bootstrapMethods, cfm, ctx, outerNames);
                members.add(withBody(md, md.body() != null
                        ? transformer.transformMethodBody(md.body()) : null));
            } else {
                members.add(m);
            }
        }
        return withMembers(td, members);
    }

    /** 收集方法体内声明的局部变量/循环变量/catch 变量名(跳过嵌套 lambda 体). */
    private static void collectOuterDeclaredNames(AstNode node, Set<String> out) {
        if (node == null || node instanceof LambdaExpr) {
            return;
        }
        if (node instanceof VariableDeclaration vd && vd.name() != null) {
            out.add(vd.name());
        }
        if (node instanceof com.bingbaihanji.bdec.ast.stmt.TryStatement t) {
            for (var cc : t.catchClauses()) {
                if (cc.varName() != null) {
                    out.add(cc.varName());
                }
            }
        }
        if (node instanceof com.bingbaihanji.bdec.ast.stmt.LoopStatement l
                && l.forEachVar() instanceof VarExpr v) {
            out.add(v.name());
        }
        for (AstNode child : node.children()) {
            collectOuterDeclaredNames(child, out);
        }
    }

    /** 检查方法是否为 lambda 合成方法(lambda$xxx$N 或方法引用桥接方法) */
    private boolean isLambdaSyntheticMethod(MethodDeclaration md) {
        String name = md.name();
        return name != null && name.startsWith("lambda$");
    }

    /**
     * 将 lambda 占位符替换为反编译后的 lambda 体,并递归处理全部语句/表达式类型.
     *
     * <p>基于 {@link AstTransformer} 完整递归遍历(if/loop/switch/try/new 实参/
     * 数组初始化器等),避免遗漏嵌套 lambda(如 lambda 体内的 lambda).</p>
     */
    private final class LambdaTransformer extends AstTransformer {

        private final List<BootstrapMethodEntry> bootstrapMethods;

        private final ClassFileModel cfm;

        private final DecompileContext ctx;

        private final Set<String> outerNames;

        LambdaTransformer(List<BootstrapMethodEntry> bootstrapMethods,
                          ClassFileModel cfm, DecompileContext ctx) {
            this(bootstrapMethods, cfm, ctx, Set.of());
        }

        LambdaTransformer(List<BootstrapMethodEntry> bootstrapMethods,
                          ClassFileModel cfm, DecompileContext ctx, Set<String> outerNames) {
            this.bootstrapMethods = bootstrapMethods;
            this.cfm = cfm;
            this.ctx = ctx;
            this.outerNames = outerNames;
        }

        @Override
        protected Statement transformStmt(Statement s) {
            if (s instanceof ExpressionStatement es) {
                Expression e = transformExpr(es.expression());
                if (isOrphanLambda(e)) {
                    return null;
                }
                if (e != es.expression()) {
                    return Statement.inheritSourceOffset(es, new ExpressionStatement(e));
                }
                return s;
            }
            return super.transformStmt(s);
        }

        @Override
        protected Expression transformExpr(Expression e) {
            if (e instanceof LambdaExpr lambda && !lambda.isMethodRef()
                    && lambda.bodyExpr() instanceof VarExpr ve
                    && ve.name().startsWith("/* lambda")) {
                return buildLambdaBody(lambda, ve.name(), cfm, ctx, outerNames);
            }
            return super.transformExpr(e);
        }

        @Override
        protected Expression transformInvocation(InvocationExpr e) {
            String name = e.methodName();
            if (name != null && name.startsWith("lambda$") && e.target() == null) {
                return convertLambda(e);
            }
            return super.transformInvocation(e);
        }

        @Override
        protected Expression transformNew(NewExpr e) {
            List<Expression> args = transformExprList(e.constructorArgs());
            List<Expression> dims = transformExprList(e.dimensions());
            List<Expression> init = transformExprList(e.arrayInitializer());
            if (args == e.constructorArgs() && dims == e.dimensions()
                    && init == e.arrayInitializer()) {
                return e;
            }
            return new NewExpr(e.instantiatedType(), dims, args, e.anonymousBody(), init,
                    e.typeAnnotations(), e.diamond());
        }
    }

    /** 将 lambda 调用转换为 lambda 表达式占位符 */
    private Expression convertLambda(InvocationExpr inv) {
        String name = inv.methodName();
        String descriptor = name.replace("lambda$", "");

        List<Expression> args = inv.arguments();
        StringBuilder lambdaText = new StringBuilder("(");
        if (!args.isEmpty()) {
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) {
                    lambdaText.append(", ");
                }
                lambdaText.append("arg").append(i);
            }
        }
        lambdaText.append(") -> /* ").append(descriptor).append(" */");

        return new VarExpr(lambdaText.toString());
    }

    /**
     * 反编译 lambda 合成方法的方法体,生成真正的 LambdaExpr 代替占位符.
     *
     * <p>捕获变量计数:INDY 动态参数包含被捕获的外部值;若合成方法是非静态
     * 实例方法(访问 this),第一个动态参数是接收者(this),不在方法描述符参数表中,
     * 因此从合成方法参数中剔除的捕获参数个数为
     * {@code dynamicArgs - (isStatic ? 0 : 1)}.</p>
     */
    private LambdaExpr buildLambdaBody(LambdaExpr placeholder, String bodyHint,
                                       ClassFileModel cfm, DecompileContext ctx) {
        return buildLambdaBody(placeholder, bodyHint, cfm, ctx, Set.of());
    }

    private LambdaExpr buildLambdaBody(LambdaExpr placeholder, String bodyHint,
                                       ClassFileModel cfm, DecompileContext ctx,
                                       Set<String> outerNames) {
        // 提取方法名:"/* lambda$methodName$N */" → "lambda$methodName$N"
        String methodName = bodyHint.replace("/* ", "").replace(" */", "").trim();
        if (methodName.isEmpty()) {
            return placeholder;
        }

        MethodModel lambdaMethod = findLambdaMethod(cfm, methodName);
        if (lambdaMethod == null) {
            return placeholder;
        }

        int dynamicArgs = placeholder.parameters().size();
        int capturedCount = dynamicArgs - (lambdaMethod.isStatic() ? 0 : 1);
        if (capturedCount < 0) {
            capturedCount = 0;
        }
        List<LambdaExpr.Param> params = buildLambdaParams(lambdaMethod, capturedCount);
        // lambda 形参遮蔽外层方法参数/局部变量会编译失败(javac 不允许 lambda
        // 参数与外层局部同名);反编译器展开 for 循环变量为方法级时尤其常见.
        // 冲突形参改名,并同步重命名 lambda 体内引用.
        Map<String, String> paramRenames = new HashMap<>();
        if (!outerNames.isEmpty() && !params.isEmpty()) {
            Set<String> used = new HashSet<>(outerNames);
            for (LambdaExpr.Param p : params) {
                used.add(p.name());
            }
            for (int i = 0; i < params.size(); i++) {
                String old = params.get(i).name();
                if (outerNames.contains(old)) {
                    String base = old + "Param";
                    String cand = base;
                    int seq = 2;
                    while (used.contains(cand)) {
                        cand = base + seq++;
                    }
                    used.add(cand);
                    paramRenames.put(old, cand);
                    params.set(i, new LambdaExpr.Param(cand, params.get(i).type()));
                }
            }
        }

        try {
            CfgBuilder cfgBuilder = new CfgBuilder();
            IrBuilder irBuilder = new IrBuilder();
            SemanticReconstructor sr = new SemanticReconstructor();
            ControlFlowStructurer structurer = new ControlFlowStructurer();

            ControlFlowGraph cfg = cfgBuilder.build(lambdaMethod);
            LinearIr ir = irBuilder.build(cfg, lambdaMethod,
                    cfm.constantPool(), cfm.bootstrapMethods(), cfm, ctx);
            ir = sr.reconstruct(ir, lambdaMethod, cfg, cfm);
            StructuredMethod sm = structurer.structure(ir, ctx);

            if (sm.body() == null) {
                return placeholder;
            }

            LambdaTransformer nested = new LambdaTransformer(
                    ctx.bootstrapMethods(), cfm, ctx);
            // 尝试从反编译方法体中提取表达式体.
            Expression bodyExpr = extractReturnExpr(sm.body());
            if (bodyExpr != null) {
                bodyExpr = nested.transformExpr(bodyExpr);
                if (!paramRenames.isEmpty()) {
                    bodyExpr = new VarRenamer(paramRenames).transformExpr(bodyExpr);
                }
                return LambdaExpr.expression(params, bodyExpr,
                        placeholder.functionalType());
            }

            // 块 lambda:void 方法去掉结尾 return 包装;非 void 保留
            // 结构化器生成的结尾 return(如短路过滤 lambda 的默认 return false),
            // 并递归处理其中嵌套的 lambda 占位符.
            boolean voidRet = lambdaMethod.returnType() == null
                    || lambdaMethod.returnType().kind() == com.bingbaihanji.bdec.type.TypeKind.VOID;
            Statement rawBody = voidRet ? stripOuterReturn(sm.body()) : sm.body();
            Statement rewritten = nested.transformStmt(rawBody);
            BlockStatement body = rewritten instanceof BlockStatement bs
                    ? bs
                    : new BlockStatement(rewritten == null ? List.of() : List.of(rewritten));
            if (!voidRet && !endsWithReturnOrThrow(body)) {
                body = appendStatement(body, new ReturnStatement(
                        defaultReturnLiteral(lambdaMethod.returnType())));
            }
            body = renameLambdaTmpVars(body);
            if (!paramRenames.isEmpty()) {
                Statement renamed = new VarRenamer(paramRenames).transformStmt(body);
                if (renamed instanceof BlockStatement rbs) {
                    body = rbs;
                }
            }
            return LambdaExpr.block(params, body, placeholder.functionalType());
        } catch (Exception e) {
            return placeholder;
        }
    }
}
