package com.bingbaihanji.bdec.ast.rewrite;

import com.bingbaihanji.bdec.DecompileContext;
import com.bingbaihanji.bdec.ast.AstNode;
import com.bingbaihanji.bdec.ast.CompilationUnit;
import com.bingbaihanji.bdec.ast.TypeDeclaration;
import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.FieldAccessExpr;
import com.bingbaihanji.bdec.ast.expr.InvocationExpr;
import com.bingbaihanji.bdec.ast.expr.NewExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.FieldDeclaration;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.LoopStatement;
import com.bingbaihanji.bdec.ast.stmt.MethodDeclaration;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.SwitchStatement;
import com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement;
import com.bingbaihanji.bdec.ast.stmt.TryStatement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.util.ClassNames;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.ast.rewrite.InnerClassRewriter.captureField;

/**
 * 匿名类内联重写器——将反编译为独立嵌套类的匿名类(如 {@code X$1})
 * 内联回实例化处,还原 {@code new InterfaceA() { ... }} 形式,并消除
 * {@code this$0} / {@code val$X} 合成字段与捕获痕迹.
 *
 * <p>参考 CFR 的 {@code CodeAnalyserWholeClass} 与 Vineflower 的
 * {@code NestedClassProcessor} 设计.匿名类字节码形如:</p>
 * <pre>
 *   class X$1 implements Runnable {
 *       final X this$0;                 // 合成外围引用(可能仅作为构造参数存在)
 *       final int val$local;            // 合成捕获局部变量
 *       X$1(X this$0, int val$local) {  // 合成构造参数
 *           this.this$0 = this$0; this.val$local = val$local; super();
 *       }
 *       public void run() { ... this$0.field + val$local ... }
 *   }
 *   // 使用点:return new X$1(this, 10);
 * </pre>
 *
 * <p>内联后还原为 {@code new Runnable() { public void run() { ... field + local ... } }},
 * 其中外围字段访问 {@code this$0.field} → {@code field},捕获字段 {@code val$local}
 * → 原局部变量 {@code local}(剥离 {@code val$} 前缀),合成构造参数从 {@code new}
 * 实参中剥离.</p>
 *
 * <p><b>捕获局部变量重建</b>:捕获值在 SSA 复制传播中可能被常量内联导致外层
 * 局部变量声明被死代码消除(如 {@code int local = 10} 被折叠为常量实参),
 * 匿名类体中的 {@code local} 引用即失去声明.本重写器在实例化语句前重建
 * {@code int local = 10;} 声明,使输出可重新编译.</p>
 */
public class AnonymousClassRewriter implements RewriteRule {

    /** 匿名类内联期间的外层类型名(渲染 this$0 → Enclosing.this 用). */
    private String currentEnclosingName = "";

    /** 剥离 {@code val$} 前缀得到原局部变量名({@code val$local} → {@code local}). */
    private static String stripVal(String name) {
        return name.startsWith("val$") ? name.substring(4) : name;
    }

    /** 剥离类型引用中的泛型参数(如 "List<String>" → "List"),供父类型解析用. */
    private static String stripGenericArgs(String ref) {
        int lt = ref.indexOf('<');
        return lt >= 0 ? ref.substring(0, lt) : ref;
    }

    /**
     * 解析匿名类父类引用(可能携带泛型实参,如 {@code MapCollections<K, V>}).
     * 匿名类继承泛型父类时方法体使用继承的类型变量(如 colPut(K key)),raw
     * 实例化 {@code new MapCollections()} 使类型变量无法解析——须保留实参
     * 渲染为 {@code new MapCollections<K, V>()}.
     */
    private static JavaType parseBaseRef(String ref) {
        int lt = ref.indexOf('<');
        if (lt < 0) {
            return JavaType.classType(ref);
        }
        String base = ref.substring(0, lt).trim();
        String argsStr = ref.substring(lt + 1, Math.max(lt + 1, ref.lastIndexOf('>')));
        List<JavaType> typeArgs = new ArrayList<>();
        for (String tok : argsStr.split(",")) {
            String t = tok.trim();
            if (t.isEmpty()) {
                continue;
            }
            // 简单类型变量名(单大写字母,如 K/V)→ TYPE_VARIABLE;否则按类名(粗粒度)
            if (Character.isUpperCase(t.charAt(0)) && t.length() == 1) {
                typeArgs.add(JavaType.typeVariable(t));
            } else {
                typeArgs.add(JavaType.classType(t));
            }
        }
        return new JavaType(com.bingbaihanji.bdec.type.TypeKind.CLASS, base,
                "L" + base + ";", typeArgs, 0);
    }

    @Override
    public String name() {return "anonymous-class";}

    @Override
    public CompilationUnit rewrite(CompilationUnit unit, DecompileContext context) {
        Map<String, TypeDeclaration> anonTypes = new HashMap<>();
        collectAnon(unit.types(), anonTypes);
        // 单独打开 Outer$1.class 时没有外层实例化点, 保留根类型及其构造器供查看和定位.
        if (unit.types().size() == 1) {
            anonTypes.remove(unit.types().getFirst().simpleName());
        }
        if (anonTypes.isEmpty()) {
            return unit;
        }

        List<TypeDeclaration> types = new ArrayList<>();
        for (TypeDeclaration td : unit.types()) {
            if (anonTypes.containsKey(td.simpleName())) {
                continue; // 顶层匿名类:内联后无需独立声明
            }
            types.add(rewriteType(td, anonTypes));
        }
        return new CompilationUnit(unit.packageName(), unit.imports(), types,
                unit.innerClassNames());
    }

    // ── 语句级内联(支持在实例化语句前重建捕获局部变量声明) ──

    /** 收集所有匿名类 TypeDeclaration(顶层或嵌套),按简单名索引. */
    private void collectAnon(List<TypeDeclaration> types, Map<String, TypeDeclaration> anonTypes) {
        for (TypeDeclaration td : types) {
            if (ClassNames.isAnonymousClassName(td.simpleName())) {
                anonTypes.put(td.simpleName(), td);
            }
            for (AstNode m : td.children()) {
                if (m instanceof TypeDeclaration nested) {
                    collectAnon(List.of(nested), anonTypes);
                }
            }
        }
    }

    /** 递归处理类型:移除匿名类声明,并在方法体/字段初始化器中内联实例化. */
    private TypeDeclaration rewriteType(TypeDeclaration td,
                                        Map<String, TypeDeclaration> anonTypes) {
        // 匿名类内联期间的外层类型名:this$0(外层引用)渲染为 Enclosing.this
        currentEnclosingName = td.simpleName();
        List<AstNode> members = new ArrayList<>();
        for (AstNode m : td.children()) {
            if (m instanceof TypeDeclaration nested) {
                if (anonTypes.containsKey(nested.simpleName())) {
                    continue; // 移除独立匿名类声明(已内联到实例化处)
                }
                members.add(rewriteType(nested, anonTypes));
                currentEnclosingName = td.simpleName();
            } else if (m instanceof MethodDeclaration md && md.body() != null) {
                members.add(withBody(md, rewriteMethodBody(md.body(), anonTypes)));
            } else if (m instanceof FieldDeclaration fd && fd.initializer() != null) {
                members.add(withInitializer(fd, inlineExpr(fd.initializer(), anonTypes)));
            } else {
                members.add(m);
            }
        }
        return withMembers(td, members);
    }

    /** 字段初始化器内联(字段级无捕获局部变量,重建声明列表为空,可丢弃). */
    private Expression inlineExpr(Expression e, Map<String, TypeDeclaration> anonTypes) {
        InlineTransformer tr = new InlineTransformer(anonTypes);
        return tr.transformExpr(e);
    }

    private Statement rewriteMethodBody(Statement body, Map<String, TypeDeclaration> anonTypes) {
        if (body instanceof BlockStatement bs) {
            return new BlockStatement(rewriteStatements(bs.statements(), anonTypes));
        }
        List<Statement> stmts = rewriteStatement(body, anonTypes);
        return stmts.size() == 1 ? stmts.getFirst() : new BlockStatement(stmts);
    }

    // ── 表达式级内联 ──

    private List<Statement> rewriteStatements(List<Statement> stmts,
                                              Map<String, TypeDeclaration> anonTypes) {
        List<Statement> out = new ArrayList<>();
        for (Statement s : stmts) {
            out.addAll(rewriteStatement(s, anonTypes));
        }
        return out;
    }

    /**
     * 递归重写一条语句,返回重写后的一条或多条语句(多条时首部为重建的
     * 捕获局部变量声明).容器语句(if/loop/try/switch/synchronized)递归处理
     * 其子语句;叶语句(return/throw/表达式/变量声明)内联其中出现的匿名类实例化.
     */
    private List<Statement> rewriteStatement(Statement s,
                                             Map<String, TypeDeclaration> anonTypes) {
        if (s instanceof BlockStatement bs) {
            return List.of(new BlockStatement(rewriteStatements(bs.statements(), anonTypes)));
        }
        if (s instanceof IfStatement i) {
            Statement thenB = asSingle(rewriteStatement(i.thenBranch(), anonTypes));
            Statement elseB = i.elseBranch() != null
                    ? asSingle(rewriteStatement(i.elseBranch(), anonTypes)) : null;
            return List.of(i.derived(new IfStatement(i.condition(), thenB, elseB)));
        }
        if (s instanceof LoopStatement l) {
            return List.of(withLoopBody(l, asSingle(rewriteStatement(l.body(), anonTypes))));
        }
        if (s instanceof TryStatement t) {
            Statement tryBody = asSingle(rewriteStatement(t.tryBody(), anonTypes));
            List<TryStatement.CatchClause> catches = new ArrayList<>();
            for (TryStatement.CatchClause cc : t.catchClauses()) {
                catches.add(cc.withBody(asSingle(rewriteStatement(cc.body(), anonTypes))));
            }
            Statement finBody = t.finallyBody() != null
                    ? asSingle(rewriteStatement(t.finallyBody(), anonTypes)) : null;
            return List.of(t.rebuild(tryBody, catches, finBody, t.resources()));
        }
        if (s instanceof SwitchStatement sw) {
            List<SwitchStatement.CaseGroup> cases = new ArrayList<>();
            for (SwitchStatement.CaseGroup cg : sw.cases()) {
                cases.add(new SwitchStatement.CaseGroup(cg.labels(),
                        rewriteStatements(cg.body(), anonTypes), cg.isDefault()));
            }
            return List.of(sw.derived(new SwitchStatement(sw.discriminant(), cases, sw.isExpression())));
        }
        if (s instanceof SynchronizedStatement sync) {
            return List.of(sync.derived(new SynchronizedStatement(sync.monitorObject(),
                    asSingle(rewriteStatement(sync.body(), anonTypes)))));
        }
        // 叶语句:内联表达式并前置重建的捕获局部变量声明
        InlineTransformer tr = new InlineTransformer(anonTypes);
        Statement t = tr.transformStmt(s);
        List<Statement> decls = tr.drainDecls();
        if (decls.isEmpty()) {
            return List.of(t);
        }
        List<Statement> out = new ArrayList<>(decls);
        out.add(t);
        return out;
    }

    /** 单条语句直接返回,多条时包成块(容器子语句重建捕获局部变量时). */
    private Statement asSingle(List<Statement> stmts) {
        return stmts.size() == 1 ? stmts.getFirst() : new BlockStatement(stmts);
    }

    /** 参数下标来自构造器内的字段赋值, 与字段表顺序及父类构造器参数个数无关. */
    private record Captures(Map<String, Integer> slots, List<Statement> initializers, boolean outer,
                            Map<String, String> parameterFields) {
        /** javac 无调试信息且不保存外围实例时, 由未转发的首参及其类型共同识别. */
        static Captures resolve(TypeDeclaration anon, int arity, String owner) {
            Map<String, Integer> slots = new HashMap<>();
            List<Statement> initializers = new ArrayList<>();
            Set<String> fields = new HashSet<>();
            for (var member : anon.children()) {
                if (member instanceof FieldDeclaration fd
                        && (captureField(anon, fd, "val$") || captureField(anon, fd, "this$"))) {
                    fields.add(fd.name());
                }
            }
            boolean outer = false;
            Map<String, String> parameterFields = new HashMap<>();
            for (var member : anon.children()) {
                if (!(member instanceof MethodDeclaration md) || !anon.simpleName().equals(md.name())
                        || !(md.body() instanceof BlockStatement body) || md.parameterNames().length != arity) {
                    continue;
                }
                var names = java.util.Arrays.asList(md.parameterNames());
                int forwarded = -1;
                for (var st : body.statements()) {
                    if (st instanceof ExpressionStatement es && es.expression() instanceof InvocationExpr inv
                            && "super".equals(inv.methodName())) {
                        forwarded = inv.arguments().size();
                        continue;
                    }
                    if (st instanceof ExpressionStatement es && es.expression() instanceof AssignExpr a
                            && a.target() instanceof FieldAccessExpr f && a.value() instanceof VarExpr v
                            && names.contains(v.name()) && fields.contains(f.fieldName())) {
                        slots.put(f.fieldName(), names.indexOf(v.name()));
                        parameterFields.put(v.name(), f.fieldName());
                        continue;
                    }
                    if (!(st instanceof ReturnStatement ret && ret.value() == null)) {
                        initializers.add(st);
                    }
                }
                if (!names.isEmpty() && !slots.containsValue(0) && forwarded >= 0
                        && forwarded + slots.size() + 1 == arity) {
                    String first = md.parameterTypes()[0].internalName();
                    outer = first != null && (first.equals(owner) || first.endsWith("/" + owner)
                            || first.endsWith("$" + owner) || names.getFirst().startsWith("this$"));
                }
            }
            return new Captures(Map.copyOf(slots), List.copyOf(initializers), outer, Map.copyOf(parameterFields));
        }
    }

    /** 匿名类的父类型(接口或父类). */
    private JavaType anonBaseType(TypeDeclaration anon) {
        if (!anon.interfaceNames().isEmpty()) {
            return parseBaseRef(anon.interfaceNames().getFirst());
        }
        if (anon.superName() != null && !anon.superName().isEmpty()
                && !"java/lang/Object".equals(anon.superName())) {
            return parseBaseRef(anon.superName());
        }
        return JavaType.classType("java/lang/Object");
    }

    /** JavaType 的简单名(内部名最后一段). */
    private String simpleTypeName(JavaType t) {
        if (t == null || t.internalName() == null) {
            return "";
        }
        String internal = t.internalName();
        return internal.substring(internal.lastIndexOf('/') + 1);
    }

    /** 只处理已识别的捕获字段. 外围实例保留限定符, 避免与匿名类自身的成员混淆. */
    private static final class OuterRefRewriter extends AstTransformer {
        private final String enclosingName;
        private final Set<String> captured;
        private final Map<String, String> parameterFields;

        OuterRefRewriter(String enclosingName, Set<String> captured, Map<String, String> parameterFields) {
            this.parameterFields = parameterFields;
            this.enclosingName = enclosingName;
            this.captured = captured;
        }

        @Override
        protected Expression transformVarExpr(VarExpr e) {
            String field = parameterFields.getOrDefault(e.name(), e.name());
            if (!captured.contains(field)) {
                return e;
            }
            if (field.startsWith("val$")) {
                return new VarExpr(stripVal(field));
            }
            return enclosingName.isEmpty() ? e : new VarExpr(enclosingName + ".this");
        }

        @Override
        protected Expression transformFieldAccess(FieldAccessExpr e) {
            if (captured.contains(e.fieldName()) && (e.target() == null
                    || e.target() instanceof VarExpr v && "this".equals(v.name()))) {
                return transformVarExpr(new VarExpr(e.fieldName()));
            }
            if (e.target() instanceof VarExpr tv && captured.contains(tv.name()) && tv.name().startsWith("this$")) {
                if (e.fieldName().startsWith("this$") && !enclosingName.isEmpty()) {
                    return new VarExpr(enclosingName + ".this");
                }
                if (e.fieldName().startsWith("val$")) {
                    return new VarExpr(stripVal(e.fieldName()));
                }
            }
            return super.transformFieldAccess(e);
        }
    }

    /** 在表达式中把 {@code new X$N(...)} 内联为 {@code new 父类型(...) { 体 }},
     *  并把需重建的捕获局部变量声明累积到 {@code pendingDecls}. */
    private final class InlineTransformer extends AstTransformer {

        private final Map<String, TypeDeclaration> anonTypes;

        private final List<Statement> pendingDecls = new ArrayList<>();

        InlineTransformer(Map<String, TypeDeclaration> anonTypes) {
            this.anonTypes = anonTypes;
        }

        /** 取出并清空累积的重建声明. */
        List<Statement> drainDecls() {
            if (pendingDecls.isEmpty()) {
                return List.of();
            }
            List<Statement> r = new ArrayList<>(pendingDecls);
            pendingDecls.clear();
            return r;
        }

        @Override
        protected Expression transformNew(NewExpr e) {
            if (!e.anonymousBody().isEmpty() || e.instantiatedType() == null) {
                return super.transformNew(e);
            }
            TypeDeclaration anon = anonTypes.get(simpleTypeName(e.instantiatedType()));
            if (anon == null) {
                return super.transformNew(e);
            }
            return buildAnonymousNew(e, anon);
        }

        @Override
        protected Statement transformVarDecl(VariableDeclaration s) {
            if (s.initializer() == null) {
                return s;
            }
            // 匿名类实例化的变量声明类型应改为父类型(VarAnon$1 → Runnable)
            JavaType newType = s.type();
            if (s.initializer() instanceof NewExpr ne) {
                TypeDeclaration anon = anonTypes.get(simpleTypeName(ne.instantiatedType()));
                if (anon != null) {
                    newType = anonBaseType(anon);
                }
            }
            Expression init = transformExpr(s.initializer());
            return (init != s.initializer() || newType != s.type())
                    ? new VariableDeclaration(newType, s.name(), init, s.typeAnnotations()) : s;
        }

        /** 构建匿名类实例化:父类型 + 去合成参数的实参 + 清理合成字段后的类体. */
        private NewExpr buildAnonymousNew(NewExpr ne, TypeDeclaration anon) {
            List<Expression> rawArgs = ne.constructorArgs();
            var captures = Captures.resolve(anon, rawArgs.size(), currentEnclosingName);
            List<Expression> args = new ArrayList<>();
            // javac 通常先传显式父类实参, 再传捕获值. DEX 字段表则可能按名称排序.
            for (int i = 0; i < rawArgs.size(); i++) {
                if (!(i == 0 && captures.outer()) && !captures.slots().containsValue(i)) {
                    args.add(transformExpr(rawArgs.get(i)));
                }
            }
            for (var member : anon.children()) {
                if (!(member instanceof FieldDeclaration fd) || !fd.name().startsWith("val$")) {
                    continue;
                }
                Integer slot = captures.slots().get(fd.name());
                if (slot == null) {
                    continue;
                }
                Expression value = rawArgs.get(slot);
                String name = stripVal(fd.name());
                if (!(value instanceof VarExpr v && name.equals(v.name()))) {
                    pendingDecls.add(new VariableDeclaration(fd.type(), name, value, fd.typeAnnotations()));
                }
            }

            // 类体:方法与字段声明(排除构造器与合成字段),并重写外围/捕获引用
            // 只递归内联当前匿名类内部声明的匿名类, 自引用和相互引用不参与展开.
            var nested = new HashMap<String, TypeDeclaration>();
            anonTypes.forEach((key, type) -> {
                if (key.startsWith(anon.simpleName() + "$")) {
                    nested.put(key, type);
                }
            });
            OuterRefRewriter ref = new OuterRefRewriter(currentEnclosingName, captures.slots().keySet(), Map.of());
            List<AstNode> body = new ArrayList<>();
            for (AstNode m : anon.children()) {
                if (m instanceof MethodDeclaration md && md.name() != null
                        && !md.name().equals(anon.simpleName())) {
                    Statement newBody = md.body() != null
                            ? ref.transformMethodBody(md.body()) : null;
                    if (newBody != null && !nested.isEmpty()) {
                        newBody = rewriteMethodBody(newBody, nested);
                    }
                    body.add(withBody(md, newBody));
                } else if (m instanceof FieldDeclaration fd
                        && !captures.slots().containsKey(fd.name())) {
                    body.add(fd.initializer() == null ? fd : withInitializer(fd, ref.transformExpr(fd.initializer())));
                }
            }
            // 匿名类没有显式构造器. 保留委托和合成赋值以外的实例初始化语句.
            if (!captures.initializers().isEmpty()) {
                var initRefs = new OuterRefRewriter(currentEnclosingName, captures.slots().keySet(),
                        captures.parameterFields());
                body.add(initRefs.transformMethodBody(new BlockStatement(captures.initializers())));
            }
            return new NewExpr(anonBaseType(anon), List.of(), args, body, List.of(),
                    ne.typeAnnotations());
        }
    }
}
