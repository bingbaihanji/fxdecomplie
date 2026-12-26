package com.bingbaihanji.soka.service.navigation;

import com.sun.source.tree.CaseTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;

import java.util.List;

/** 显示源码中一个方法的语句锚点. 不保留 javac 的上下文或 AST. */
public record JavaFlowSource(JavaSymbolResolver.Target target, List<Point> points) {
    /** 只提取可以与 DEX 控制转移或普通语句对应的结构. */
    public enum Kind { CONDITION, SWITCH, CASE, DEFAULT, RETURN, THROW, CATCH, STATEMENT }

    /** 显示行从零开始. caseKey 仅用于整数 switch, 不将枚举或字符串映射为整数. */
    public record Point(Kind kind, int row, Integer caseKey, int bodyRow) {
        // 非分支标签没有独立的分支体.
        Point(Kind kind, int row) {
            this(kind, row, null, -1);
        }
    }

    // 仅扫描所选方法体, 跳过嵌套类, lambda 和 javac 注入的无源码位置节点.
    static void collect(CompilationUnitTree unit, Trees trees, Tree method, List<Point> points) {
        var positions = trees.getSourcePositions();
        new TreeScanner<Void, Void>() {
            /** 条件按执行位置标记, 不把整个循环体都算作条件行. */
            @Override
            public Void scan(Tree tree, Void unused) {
                if (tree == null || tree instanceof ClassTree || tree instanceof LambdaExpressionTree
                        || Thread.currentThread().isInterrupted()) {
                    return null;
                }
                long start = positions.getStartPosition(unit, tree);
                if (start < 0 || positions.getEndPosition(unit, tree) <= start) {
                    return null;
                }
                int row = (int) unit.getLineMap().getLineNumber(start) - 1;
                var kind = switch (tree.getKind()) {
                    case IF, FOR_LOOP, ENHANCED_FOR_LOOP, WHILE_LOOP, DO_WHILE_LOOP -> Kind.CONDITION;
                    case SWITCH, SWITCH_EXPRESSION -> Kind.SWITCH;
                    case RETURN -> Kind.RETURN;
                    case THROW -> Kind.THROW;
                    case CATCH -> Kind.CATCH;
                    case EXPRESSION_STATEMENT -> Kind.STATEMENT;
                    case VARIABLE -> ((VariableTree) tree).getInitializer() == null ? null : Kind.STATEMENT;
                    default -> null;
                };
                if (tree instanceof CaseTree branch) {
                    // 仅标记该分支自己的首条语句. 空 case 不跨标签借用下个分支的源码.
                    Tree body = branch.getBody();
                    if (branch.getStatements() != null && !branch.getStatements().isEmpty()) {
                        body = branch.getStatements().getFirst();
                    }
                    long pos = body == null ? -1 : positions.getStartPosition(unit, body);
                    int bodyRow = pos < 0 ? -1 : (int) unit.getLineMap().getLineNumber(pos) - 1;
                    for (var label : branch.getLabels()) {
                        if (label.getKind() == Tree.Kind.DEFAULT_CASE_LABEL) {
                            points.add(new Point(Kind.DEFAULT, row, null, bodyRow));
                        }
                    }
                    for (var expression : branch.getExpressions()) {
                        if (expression instanceof LiteralTree literal && literal.getValue() instanceof Integer key) {
                            points.add(new Point(Kind.CASE, row, key, bodyRow));
                        }
                    }
                } else if (kind != null) {
                    points.add(new Point(kind, row));
                }
                return super.scan(tree, unused);
            }
        }.scan(method instanceof MethodTree m ? m.getBody() : method, null);
    }
}
