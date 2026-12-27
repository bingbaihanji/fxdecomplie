package com.bingbaihanji.bdec.ast.rewrite;

import com.bingbaihanji.bdec.DecompileContext;
import com.bingbaihanji.bdec.ast.AstNode;
import com.bingbaihanji.bdec.ast.CompilationUnit;
import com.bingbaihanji.bdec.ast.TypeDeclaration;
import com.bingbaihanji.bdec.ast.expr.ArrayAccessExpr;
import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.Expression;
import com.bingbaihanji.bdec.ast.expr.FieldAccessExpr;
import com.bingbaihanji.bdec.ast.expr.InvocationExpr;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.NewExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.ReturnStatement;
import com.bingbaihanji.bdec.ast.stmt.MethodDeclaration;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;

import java.util.ArrayList;
import java.util.List;

/**
 * 字面量数组内联重写器——将 javac 的数组初始化展开还原为内联初始化器.
 *
 * <p>检测模式:
 * <pre>
 *   String[] tmp0 = new String[3];
 *   tmp0[0] = "a";
 *   tmp0[1] = "b";
 *   tmp0[2] = "c";
 *   Arrays.asList(tmp0)   // tmp0 仅此一处引用
 * </pre>
 * 还原为 {@code Arrays.asList(new String[]{"a", "b", "c"})}.
 * 仅当数组变量此后被引用恰好一次时内联(多处引用时内联会
 * 产生多个独立数组实例,改变共享语义).
 */
public class ArrayInlineRewriter implements RewriteRule {

    @Override
    public String name() {return "array-inline";}

    @Override
    public CompilationUnit rewrite(CompilationUnit unit, DecompileContext context) {
        List<TypeDeclaration> types = new ArrayList<>();
        for (TypeDeclaration td : unit.types()) {
            types.add(rewriteType(td));
        }
        return new CompilationUnit(unit.packageName(), unit.imports(), types,
                unit.innerClassNames());
    }

    private TypeDeclaration rewriteType(TypeDeclaration td) {
        List<AstNode> members = new ArrayList<>();
        for (AstNode m : td.children()) {
            if (m instanceof MethodDeclaration md && md.body() != null) {
                members.add(withBody(md, new ArrayFolder().transformMethodBody(md.body())));
            } else {
                members.add(m);
            }
        }
        return withMembers(td, members);
    }

    /** 从右向左折叠连续的实参数组, 避免把第一个数组延后到第二个数组的副作用之后. */
    private static final class ArrayFolder extends AstTransformer {
        @Override
        protected Statement transformBlock(BlockStatement block) {
            var statements = new ArrayList<>(transformStmtList(block.statements()));
            for (int i = statements.size() - 1; i >= 0; i--) {
                if (!(statements.get(i) instanceof VariableDeclaration decl)
                        || !(decl.initializer() instanceof NewExpr array) || array.dimensions().size() != 1
                        || !(array.dimensions().getFirst() instanceof LitExpr dim)
                        || !(dim.value() instanceof Number number)) {
                    continue;
                }
                // 只有直接由 NEW_ARRAY 生成的临时声明可移回原表达式. 真正的 STORE 可能早于其他实参求值.
                if (decl.origins().isEmpty() || !decl.origins().equals(array.origins())
                        || !array.typeAnnotations().isEmpty() || decl.type().arrayDimensions() != 1) {
                    continue;
                }
                int size = number.intValue();
                if (size <= 0 || size >= statements.size() - i - 1) {
                    continue;
                }
                int use = i + size + 1;
                String name = decl.name();
                if (!directUse(statements.get(use), name)
                        || statements.subList(use, statements.size()).stream().mapToInt(st -> refs(st, name)).sum() != 1) {
                    continue;
                }
                List<Expression> values = elements(statements.subList(i + 1, use), name);
                if (values.size() != size) {
                    continue;
                }
                var inline = new NewExpr(decl.type(), List.of(), List.of(), List.of(), values, array.typeAnnotations());
                var origins = new ArrayList<>(array.origins());
                for (var removed : statements.subList(i, use)) {
                    origins.addAll(removed.origins());
                }
                inline.setOrigins(origins);
                var replacement = new AstTransformer() {
                    @Override
                    protected Expression transformVarExpr(VarExpr var) {
                        return name.equals(var.name()) ? inline : var;
                    }
                }.transformStmt(statements.get(use));
                statements.set(use, replacement);
                statements.subList(i, use).clear();
            }
            return new BlockStatement(statements);
        }

        /** 只内联紧邻的直接消费, 不跨越语句, 条件, 循环或延迟求值边界. */
        private static boolean directUse(Statement statement, String name) {
            Expression value = switch (statement) {
                case ExpressionStatement es -> es.expression();
                case VariableDeclaration decl -> decl.initializer();
                case ReturnStatement ret -> ret.value();
                default -> null;
            };
            if (value instanceof AssignExpr assign && assign.compoundOp() == null
                    && (assign.target() instanceof VarExpr || assign.target() instanceof FieldAccessExpr)) {
                value = assign.value();
            }
            if (value instanceof VarExpr v) {
                return name.equals(v.name());
            }
            List<Expression> args = switch (value) {
                case InvocationExpr call -> call.arguments();
                case NewExpr creation -> creation.constructorArgs();
                case null, default -> List.of();
            };
            return args.stream().anyMatch(arg -> arg instanceof VarExpr v && name.equals(v.name()));
        }

        /** 数组下标必须从零连续写入, 且元素计算不允许反向读取或泄漏该数组. */
        private static List<Expression> elements(List<Statement> stores, String name) {
            List<Expression> values = new ArrayList<>();
            for (var st : stores) {
                if (!(st instanceof ExpressionStatement es) || !(es.expression() instanceof AssignExpr a)
                        || a.compoundOp() != null || !(a.target() instanceof ArrayAccessExpr item)
                        || !(item.array() instanceof VarExpr v) || !name.equals(v.name())
                        || !(item.index() instanceof LitExpr index) || !(index.value() instanceof Number n)
                        || n.intValue() != values.size() || refs(a.value(), name) != 0) {
                    return List.of();
                }
                values.add(a.value());
            }
            return values;
        }

        /** 统计全部 AST 子节点, 包括赋值, 下标, 分支和异常处理器内的重复引用. */
        private static int refs(AstNode node, String name) {
            if (node instanceof VarExpr v) {
                return name.equals(v.name()) ? 1 : 0;
            }
            int count = 0;
            for (var child : node.children()) {
                count += refs(child, name);
            }
            return count;
        }
    }
}
