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
import com.bingbaihanji.bdec.ast.stmt.MethodDeclaration;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.bytecode.model.AccessFlags;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 成员内部类合成外围引用(this$0)清理重写器.
 *
 * <p>参考 CFR 的 {@code CodeAnalyserWholeClass.removeInnerClassOuterThis()}
 * 与 Vineflower 的 {@code NestedClassProcessor.getMaskLocalVars()} 设计:
 * 非静态内部类在字节码中携带 {@code final Outer this$0} 合成字段与
 * {@code Inner(Outer this$0)} 合成构造参数,源码中二者都不可见,由隐式
 * {@code Outer.this} 承担.本重写器在成员内部类被反编译为嵌套类型声明之后运行,
 * 消除这些合成痕迹:</p>
 *
 * <ol>
 *   <li>移除 {@code this$X} 合成字段声明;</li>
 *   <li>清理构造函数:去掉 {@code this$X} 参数与 {@code this.this$X = this$X} 赋值;</li>
 *   <li>方法体内 {@code this$0.field} 重写为限定访问 {@code Outer.this.field}
 *       (Java 11+ 基于 nestmate 的私有访问,无需合成 access$ 方法);</li>
 *   <li>外层类实例化处 {@code new Inner(this, ...)} 去掉外围 {@code this} 参数.</li>
 * </ol>
 *
 * <p>捕获局部变量({@code val$X})由 {@link AnonymousClassRewriter} 在匿名类内联时
 * 一并还原;命名局部类若捕获局部变量,其 {@code val$X} 字段保留(仍可编译),留待
 * 后续"局部类移入方法内"的完整实现.</p>
 */
public class InnerClassRewriter implements RewriteRule {

    @Override
    public String name() {return "inner-class";}

    @Override
    public CompilationUnit rewrite(CompilationUnit unit, DecompileContext context) {
        String prefix = unit.packageName() == null || unit.packageName().isEmpty()
                ? "" : unit.packageName().replace('.', '/') + "/";
        Map<String, String> owners = new HashMap<>();
        for (var type : unit.types()) {
            collectOwners(type, prefix + type.simpleName(), owners);
        }
        if (owners.isEmpty()) {
            return unit;
        }
        List<TypeDeclaration> types = new ArrayList<>();
        for (var type : unit.types()) {
            types.add(rewriteType(type, prefix + type.simpleName(), owners));
        }
        return new CompilationUnit(unit.packageName(), unit.imports(), types, unit.innerClassNames());
    }

    /** 按二进制名区分不同外围类下的同名成员. javac 可以省略未读的外围字段, 但保留首参. */
    private void collectOwners(TypeDeclaration td, String internal, Map<String, String> owners) {
        for (var member : td.children()) {
            if (!(member instanceof TypeDeclaration nested)) {
                continue;
            }
            String key = internal + "$" + nested.simpleName();
            if ((nested.accessFlags() & AccessFlags.ACC_STATIC) == 0) {
                for (var child : nested.children()) {
                    if (child instanceof MethodDeclaration md && nested.simpleName().equals(md.name())
                            && md.parameterTypes().length > 0 && internal.equals(md.parameterTypes()[0].internalName())) {
                        owners.put(key, td.simpleName());
                        break;
                    }
                }
            }
            collectOwners(nested, key, owners);
        }
    }

    /** DEX 转换可能丢失 ACC_SYNTHETIC. 此时还须证明 final 字段在 super 前直接保存了同型参数. */
    static boolean captureField(TypeDeclaration type, FieldDeclaration field, String prefix) {
        if (field.isStatic() || !field.name().startsWith(prefix)) {
            return false;
        }
        if ((field.accessFlags() & AccessFlags.ACC_SYNTHETIC) != 0) {
            return true;
        }
        if (!field.isFinal() || field.initializer() != null) {
            return false;
        }
        for (var member : type.children()) {
            if (!(member instanceof MethodDeclaration md) || !type.simpleName().equals(md.name())
                    || !(md.body() instanceof BlockStatement body)) {
                continue;
            }
            boolean saved = false;
            for (var st : body.statements()) {
                if (!(st instanceof ExpressionStatement es)) {
                    break;
                }
                if (es.expression() instanceof InvocationExpr call && "super".equals(call.methodName())) {
                    if (saved) {
                        return true;
                    }
                    break;
                }
                if (es.expression() instanceof AssignExpr a && a.target() instanceof FieldAccessExpr f
                        && field.name().equals(f.fieldName()) && a.value() instanceof VarExpr v) {
                    int index = Arrays.asList(md.parameterNames()).indexOf(v.name());
                    saved = index >= 0 && (!"this$".equals(prefix) || index == 0)
                            && field.type().descriptor().equals(md.parameterTypes()[index].descriptor());
                }
            }
        }
        return false;
    }

    /** 递归处理成员声明和实例化点. */
    private TypeDeclaration rewriteType(TypeDeclaration td, String internal, Map<String, String> owners) {
        List<AstNode> members = new ArrayList<>();
        String owner = owners.get(internal);
        String thisField = null;
        var stripper = new OuterThisArgStripper(owners);
        for (AstNode m : td.children()) {
            if (m instanceof TypeDeclaration nested) {
                members.add(rewriteType(nested, internal + "$" + nested.simpleName(), owners));
            } else if (owner != null && m instanceof FieldDeclaration fd && captureField(td, fd, "this$")) {
                thisField = fd.name();
            } else if (m instanceof MethodDeclaration md && md.body() != null) {
                members.add(withBody(md, stripper.transformMethodBody(md.body())));
            } else if (m instanceof FieldDeclaration fd && fd.initializer() != null) {
                members.add(withInitializer(fd, stripper.transformExpr(fd.initializer())));
            } else {
                members.add(m);
            }
        }
        td = withMembers(td, members);
        return owner == null ? td : cleanOuterThis(td, thisField, owner);
    }

    /** 保留 Outer.this 限定符, 避免字段, 局部变量及同名方法遮蔽. */
    private TypeDeclaration cleanOuterThis(TypeDeclaration td, String thisField, String owner) {
        List<AstNode> members = new ArrayList<>();
        var refs = new OuterThisRefRewriter(thisField, null, owner);
        for (AstNode m : td.children()) {
            if (m instanceof MethodDeclaration md && md.body() != null) {
                if (td.simpleName().equals(md.name()) && md.parameterNames().length > 0) {
                    members.add(cleanConstructor(md, thisField, owner));
                } else {
                    members.add(withBody(md, refs.transformMethodBody(md.body())));
                }
            } else if (m instanceof FieldDeclaration fd && fd.initializer() != null) {
                members.add(withInitializer(fd, refs.transformExpr(fd.initializer())));
            } else {
                members.add(m);
            }
        }
        return withMembers(td, members);
    }

    /** 仅移除首参到合成字段的赋值以及传给同类构造器的外围首参. */
    private MethodDeclaration cleanConstructor(MethodDeclaration md, String thisField, String owner) {
        String[] names = md.parameterNames();
        JavaType[] types = md.parameterTypes();
        String[] anns = md.parameterAnnotations();
        var typeAnns = md.typeAnnotations().onParameters();
        Statement body = md.body();
        if (body instanceof BlockStatement bs) {
            List<Statement> stmts = new ArrayList<>();
            for (Statement s : bs.statements()) {
                if (s instanceof ExpressionStatement es && es.expression() instanceof AssignExpr a
                        && a.target() instanceof FieldAccessExpr fa && fa.fieldName().equals(thisField)
                        && a.value() instanceof VarExpr v && names[0].equals(v.name())) {
                    continue;
                }
                stmts.add(s);
            }
            body = new BlockStatement(stmts);
        }
        body = new OuterThisRefRewriter(thisField, names[0], owner).transformMethodBody(body);
        return withParamsAndBody(md, Arrays.copyOfRange(names, 1, names.length),
                Arrays.copyOfRange(types, 1, types.length),
                anns != null && anns.length == names.length ? Arrays.copyOfRange(anns, 1, anns.length) : anns,
                typeAnns.size() == names.length ? typeAnns.subList(1, typeAnns.size()) : typeAnns, body);
    }

    /** 处理外围实例作为值, 调用目标及构造器委托实参的情形. */
    private static final class OuterThisRefRewriter extends AstTransformer {
        private final String field;
        private final String parameter;
        private final String owner;

        OuterThisRefRewriter(String field, String parameter, String owner) {
            this.field = field;
            this.parameter = parameter;
            this.owner = owner;
        }

        @Override
        protected Expression transformVarExpr(VarExpr e) {
            return e.name().equals(field) || e.name().equals(parameter) ? new VarExpr(owner + ".this") : e;
        }

        @Override
        protected Expression transformFieldAccess(FieldAccessExpr e) {
            if (e.fieldName().equals(field) && (e.target() == null
                    || e.target() instanceof VarExpr v && "this".equals(v.name()))) {
                return new VarExpr(owner + ".this");
            }
            return super.transformFieldAccess(e);
        }

        @Override
        protected Expression transformInvocation(InvocationExpr e) {
            var args = e.arguments();
            if ("this".equals(e.methodName()) && !args.isEmpty()
                    && args.getFirst() instanceof VarExpr v && v.name().equals(parameter)) {
                return new InvocationExpr(e.target(), e.methodName(),
                        transformExprList(args.subList(1, args.size())), e.returnType());
            }
            return super.transformInvocation(e);
        }
    }

    /** 仅对已识别的成员类实例化去掉外围参数. */
    private static final class OuterThisArgStripper extends AstTransformer {
        private final Map<String, String> owners;

        OuterThisArgStripper(Map<String, String> owners) {
            this.owners = owners;
        }

        @Override
        protected Expression transformNew(NewExpr e) {
            if (e.anonymousBody().isEmpty() && e.instantiatedType() != null
                    && owners.containsKey(e.instantiatedType().internalName()) && !e.constructorArgs().isEmpty()) {
                var args = e.constructorArgs();
                Expression receiver = transformExpr(args.getFirst());
                if (receiver instanceof VarExpr v && "this".equals(v.name())) {
                    receiver = null;
                }
                return new NewExpr(e.instantiatedType(), e.dimensions(), transformExprList(args.subList(1, args.size())),
                        e.anonymousBody(), e.arrayInitializer(), e.typeAnnotations(), e.diamond(), receiver);
            }
            return super.transformNew(e);
        }
    }
}
