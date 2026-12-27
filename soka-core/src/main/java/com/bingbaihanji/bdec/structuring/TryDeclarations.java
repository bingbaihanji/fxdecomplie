package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.TryStatement;
import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.LinearIr;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 决定哪些声明需要跨越 try 作用域, 赋值仍在原来的异常保护区内执行. */
final class TryDeclarations {
    private TryDeclarations() {
        throw new AssertionError();
    }

    /**
     * 收集 try 区域内 STORE、try 区域外以同一变量(slot+version)读取的局部变量,
     * 将其在 try 体内的首次声明提升为 try 前的无初值声明,并把声明降为赋值.
     *
     * <p>与 IfTranslator.hoistBranchVariables 同思路:按 IR Variable 身份而非
     * 纯名字匹配,避免合成临时变量/同槽复用被误提升造成语义变化.</p>
     *
     * @return 需插入 try 语句之前的声明列表(按声明出现顺序)
     */
    static List<Statement> hoist(TryCatchInfo tci,
                                 Set<BasicBlock> exitBlocks,
                                 List<Statement> tryBodyStmts,
                                 LinearIr ir) {
        if (tryBodyStmts.isEmpty()) {
            return List.of();
        }
        Set<BasicBlock> region = new HashSet<>(tci.tryBlocks());
        region.addAll(exitBlocks);
        Map<String, List<Variable>> storedByName = new LinkedHashMap<>();
        for (BasicBlock b : region) {
            for (IrInstruction insn : ir.instructionsOf(b)) {
                if (insn.opcode() == IrOpcode.STORE && insn.operands().size() >= 2
                        && insn.operands().get(0) instanceof Variable v
                        && !v.isParameter() && !"this".equals(v.name())
                        && v.slot() >= 0) {
                    storedByName.computeIfAbsent(v.name(), k -> new ArrayList<>()).add(v);
                }
            }
        }
        if (storedByName.isEmpty()) {
            return List.of();
        }
        Set<Variable> readOutside = new HashSet<>();
        Set<Integer> joins = new HashSet<>();
        for (var block : region) {
            for (var edge : ir.controlFlowGraph().outgoingOf(block)) {
                if (edge.kind() != EdgeKind.EXCEPTION && !region.contains(edge.target())) {
                    joins.add(edge.target().id());
                }
            }
        }
        for (BasicBlock b : ir.controlFlowGraph().blocks()) {
            if (region.contains(b) || b == ir.controlFlowGraph().entryBlock()
                    || b == ir.controlFlowGraph().exitBlock()) {
                continue;
            }
            boolean join = joins.contains(b.id());
            Set<Variable> reads = join ? new HashSet<>() : readOutside;
            for (var insn : ir.instructionsOf(b)) {
                // STORE 左侧不是读. INC 的第一个操作数同时也是写前值.
                int start = insn.opcode() == IrOpcode.STORE ? 1 : 0;
                int end = insn.opcode() == IrOpcode.INC ? Math.min(1, insn.operands().size()) : insn.operands().size();
                for (int i = start; i < end; i++) {
                    if (insn.operands().get(i) instanceof Variable variable) {
                        reads.add(variable);
                    }
                }
            }
            if (join && !reads.isEmpty()) {
                readOutside.addAll(reads);
                addJoinedReads(ir, b, reads, readOutside);
            }
        }
        if (readOutside.isEmpty()) {
            return List.of();
        }
        Map<String, JavaType> candidates = new LinkedHashMap<>();
        for (Map.Entry<String, List<Variable>> e : storedByName.entrySet()) {
            Variable chosen = null;
            for (Variable v : e.getValue()) {
                if (readOutside.contains(v)) {
                    chosen = v;
                    break;
                }
            }
            if (chosen == null) {
                continue;
            }
            JavaType t = chosen.genericType() != null ? chosen.genericType() : chosen.type();
            boolean typeCompatible = true;
            for (Variable other : e.getValue()) {
                JavaType ot = other.genericType() != null ? other.genericType() : other.type();
                if (!ExprCleanup.sameType(t, ot)) {
                    typeCompatible = false;
                    break;
                }
            }
            if (typeCompatible) {
                candidates.put(e.getKey(), t);
            }
        }
        if (candidates.isEmpty()) {
            return List.of();
        }
        List<Statement> hoisted = new ArrayList<>();
        // 嵌套资源的合成 close 处理器虽在物理保护区外, 却在资源的词法作用域内.
        for (int i = 1; i < tryBodyStmts.size(); i++) {
            if (tryBodyStmts.get(i) instanceof TryStatement nested
                    && tryBodyStmts.get(i - 1) instanceof VariableDeclaration declaration
                    && declaration.name().equals(nested.suppressedResource())) {
                candidates.remove(declaration.name());
            }
        }
        demoteTryDeclarations(tryBodyStmts, candidates, hoisted);
        return hoisted;
    }

    // 正常路径与处理器共同赋值时, 汇合块可能只读到 catch 版本. 必须在翻译 catch
    // 之前提升 try 的声明, 否则处理器会再次声明同名变量. 不按名字或槽号猜测跨域关系.
    private static void addJoinedReads(LinearIr ir, BasicBlock join, Set<Variable> reads, Set<Variable> outside) {
        for (var phi : ir.localPhis()) {
            var definitions = phi.definitions();
            if (phi.blockId() != join.id() || definitions.size() < 2
                    || definitions.stream().noneMatch(reads::contains)) {
                continue;
            }
            var first = definitions.getFirst();
            if (definitions.stream().allMatch(v -> !v.isParameter() && v.slot() == phi.slot()
                    && first.name().equals(v.name()) && ExprCleanup.sameType(first.type(), v.type())
                    && java.util.Objects.equals(first.genericType(), v.genericType()))) {
                outside.addAll(definitions);
            }
        }
    }

    /** 将 tryBodyStmts 中命中候选名的声明降为赋值并记录提升声明. */
    private static void demoteTryDeclarations(List<Statement> stmts,
                                              Map<String, JavaType> candidates,
                                              List<Statement> hoisted) {
        for (int i = 0; i < stmts.size(); i++) {
            Statement s = stmts.get(i);
            if (s instanceof VariableDeclaration vd && candidates.containsKey(vd.name())) {
                candidates.remove(vd.name());
                hoisted.add(new VariableDeclaration(vd.type(), vd.name(), null,
                        vd.typeAnnotations()));
                if (vd.initializer() != null) {
                    stmts.set(i, Statement.inheritSourceOffset(vd, new ExpressionStatement(
                            new AssignExpr(new VarExpr(vd.name()), vd.initializer()))));
                } else {
                    stmts.remove(i);
                    i--;
                }
            } else if (s instanceof BlockStatement bs) {
                List<Statement> inner = new ArrayList<>(bs.statements());
                int before = candidates.size();
                demoteTryDeclarations(inner, candidates, hoisted);
                if (candidates.size() != before) {
                    stmts.set(i, Statement.inheritSourceOffset(bs, new BlockStatement(inner)));
                }
            }
        }
    }
}
