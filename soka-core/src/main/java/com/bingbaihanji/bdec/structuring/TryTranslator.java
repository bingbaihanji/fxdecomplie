package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.ast.expr.AssignExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.ExpressionStatement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.ThrowStatement;
import com.bingbaihanji.bdec.ast.stmt.TryStatement;
import com.bingbaihanji.bdec.bytecode.opcode.Opcode;
import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.LinearIr;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * try-catch 翻译器——从 {@link BlockReducer} 中按 Vineflower
 * "每模式一处理器"风格提取的 try/synchronized 专用翻译逻辑.
 *
 * <p>包含:try 区域包装({@link #wrapTryStatements} 按组区间映射语句区间,
 * 分支体内 try 区域收集 {@link #collectBranchTryAnns}),finally 合并
 * ({@link #buildTryCatch} 剥离重复 finally 体),synchronized 块保护
 * 由 {@link SynchronizedTranslator} 根据已配对的处理器包装.依赖归约状态的能力(组翻译,处理器指令翻译)通过 {@link ReducerOps}
 * 回调 {@link BlockReducer},本类保持无状态.</p>
 */
public final class TryTranslator {

    private TryTranslator() {}

    /**
     * 后处理:根据 CFG 异常范围将语句组包装为 try-catch 结构.
     * 在 if/else/loop 结构化之后运行,以确保嵌套控制结构得以保留.
     *
     * <p>核心思路:追踪哪些原始基本块属于每个 try 范围,
     * 将最终语句重新组装回对应的组中,找出所有基本块均位于 try 范围内的组,
     * 并仅包装这些组.
     */
    static BlockStatement wrapTryCatchBlocks(ReducerOps ops,
                                             BlockStatement root,
                                             List<Integer> stmtGroupIdxSrc,
                                             List<BlockGroup> groups,
                                             List<TryCatchInfo> tryCatchAnns,
                                             LinearIr ir) {
        if (tryCatchAnns.isEmpty()) {
            return root;
        }
        List<Statement> stmts = new ArrayList<>(root.statements());
        List<Statement> wrapped = wrapTryStatements(ops, stmts, stmtGroupIdxSrc, groups,
                tryCatchAnns, ir);
        return new BlockStatement(wrapped);
    }

    /**
     * 将 try 区域包装为 TryStatement.
     * stmtGroupIdx[i] 记录 stmts[i] 由哪个 BlockGroup 翻译而来,
     * 使 try 范围的组区间可以精确映射到语句区间(分支体内的 try
     * 与顶层 try 共用同一算法,不再依赖"语句索引 == 组索引"的脆弱假设).
     */
    static List<Statement> wrapTryStatements(ReducerOps ops,
                                             List<Statement> stmts,
                                             List<Integer> stmtGroupIdx,
                                             List<BlockGroup> groups,
                                             List<TryCatchInfo> tryCatchAnns,
                                             LinearIr ir) {
        if (tryCatchAnns.isEmpty() || stmts.isEmpty()) {
            return stmts;
        }

        List<Statement> out = new ArrayList<>(stmts);
        // 与 out 同步维护的组索引(插入提升声明/移除被吸收语句时同步更新,
        // 避免后续 tci 的语句区间映射错位).
        List<Integer> outGroupIdx = new ArrayList<>(stmtGroupIdx);

        // 按处理器合并 tci:javac 为 finally 复制会将 try 区域按分支拆分
        // 为多个异常范围(同一处理器),分别包装会产生嵌套 try-finally
        // 和重复的 finally 执行.合并后以 tryBlocks 并集一次性包装.
        List<TryCatchInfo> mergedTcis = new ArrayList<>();
        for (TryCatchInfo tci : tryCatchAnns) {
            boolean mergedIntoExisting = false;
            for (int mi = 0; mi < mergedTcis.size(); mi++) {
                TryCatchInfo existing = mergedTcis.get(mi);
                if (java.util.Objects.equals(existing.handlerBlock(), tci.handlerBlock())) {
                    Set<BasicBlock> union = new HashSet<>(existing.tryBlocks());
                    union.addAll(tci.tryBlocks());
                    mergedTcis.set(mi, new TryCatchInfo(union, existing.handlerBlock(),
                            mergeCatchTypes(existing.catchType(), tci.catchType()),
                            Math.min(existing.startPc(), tci.startPc()),
                            Math.max(existing.endPc(), tci.endPc())));
                    mergedIntoExisting = true;
                    break;
                }
            }
            if (!mergedIntoExisting) {
                mergedTcis.add(tci);
            }
        }

        mergedTcis.replaceAll(info -> TryRegionAnalyzer.includeLocalCopies(info, ir));

        // 对每个 try-catch 注解,找出所有基本块均在 try 范围内的连续组
        Map<TryStatement, TryCatchInfo> wrapped = new IdentityHashMap<>();
        for (TryCatchInfo tci : mergedTcis) {
            if (SynchronizedTranslator.wrap(tci, ir, groups, out, outGroupIdx)) {
                continue;
            }
            List<IrInstruction> handlerInsns = TryRegionAnalyzer.handlerInstructions(tci, ir);

            // 跳过去糖化产生的内部机制处理器(try-with-resources 的
            // close 清理链):整个 try-handler 对嵌套在另一个 try 区域内
            //(处理器块与 tryBlocks 都在另一区域的 tryBlocks 中),
            // 不是源码层面的独立 catch/finally,包装会产生嵌套垃圾结构.
            // 注意:仅处理器块被覆盖而 tryBlocks 独立的情形
            //(如 catch 体本身受外层 finally 保护)不是内部机制,不能跳过.
            boolean handlerIsInternal = false;
            // 内部机制判定仅适用于 catch-all/null(如 try-with-resources 的 close 链).
            // 特定 catchType 的<真实 catch>不能跳过——其 handler 在 finally 保护区,
            // tryBlocks 为子集时,若跳过会导致 catch 子句丢失(如
            // try{...}catch(ISE){...}finally{...} 的 ISE catch 被误当内部机制丢弃).
            // 真实 finally/资源关闭处理器(isFinallyHandler)即使嵌套在外层 try 保护区
            // 内也必须保留(否则 TWR 异常路径 close 丢失、finally 副本重复).
            if ((tci.catchType() == null
                    || "java/lang/Throwable".equals(tci.catchType()))
                    && !TryRegionAnalyzer.isFinallyHandler(tci, handlerInsns)) {
                for (var other : mergedTcis) {
                    if (other == tci) {
                        continue;
                    }
                    if (other.tryBlocks().contains(tci.handlerBlock())
                            && other.tryBlocks().containsAll(tci.tryBlocks())) {
                        handlerIsInternal = true;
                        break;
                    }
                }
            }
            if (handlerIsInternal) {
                continue;
            }

            // 找出所有基本块均在 try 范围内的组.
            // 注意:try 组在支配树序中可能被处理器组等穿插,
            // 因此收集精确的组集合而非 [first..last] 区间.
            Set<Integer> tryGroupSet = new java.util.LinkedHashSet<>();
            int firstTryGroup = -1;
            int lastTryGroup = -1;
            for (int i = 0; i < groups.size(); i++) {
                boolean allInTry = true;
                boolean anyInTry = false;
                for (BasicBlock b : groups.get(i).blocks()) {
                    if (tci.tryBlocks().contains(b)) {
                        anyInTry = true;
                    } else {
                        allInTry = false;
                    }
                }
                if (anyInTry && allInTry) {
                    if (firstTryGroup < 0) {
                        firstTryGroup = i;
                    }
                    lastTryGroup = i;
                    tryGroupSet.add(i);
                }
            }

            if (firstTryGroup < 0) {
                continue;
            }

            // 将 try 组集合映射到语句区间
            int firstStmt = -1;
            int lastStmt = -1;
            for (int i = 0; i < outGroupIdx.size() && i < out.size(); i++) {
                int gi = outGroupIdx.get(i);
                if (tryGroupSet.contains(gi)) {
                    if (firstStmt < 0) {
                        firstStmt = i;
                    }
                    lastStmt = i;
                }
            }
            if (firstStmt < 0) {
                continue;
            }

            // 对于 finally 模式(catch-all 处理器),将 try 体扩展到
            // 包含 try 范围之后的正常退出块(finally 副本与尾部 return).
            boolean isFinally = TryRegionAnalyzer.isFinallyHandler(tci, handlerInsns);
            Set<BasicBlock> exitBlocks = isFinally
                    ? TryRegionAnalyzer.finallyExitBlocks(tci, ir)
                    : new java.util.LinkedHashSet<>();

            Set<Integer> exitGroupSet = new java.util.LinkedHashSet<>();
            if (!exitBlocks.isEmpty()) {
                for (int i = 0; i < groups.size(); i++) {
                    boolean allExit = !groups.get(i).blocks().isEmpty();
                    for (BasicBlock b : groups.get(i).blocks()) {
                        if (!exitBlocks.contains(b)) {
                            allExit = false;
                            break;
                        }
                    }
                    if (allExit) {
                        exitGroupSet.add(i);
                    }
                }
            }
            int lastStmtEnd = lastStmt;
            for (int i = lastStmt + 1; i < outGroupIdx.size() && i < out.size(); i++) {
                int gi = outGroupIdx.get(i);
                if (exitGroupSet.contains(gi)) {
                    lastStmtEnd = i;
                }
            }
            lastStmt = lastStmtEnd;

            // 构建 try 体:从 firstStmt 到 lastStmt 的语句
            List<Statement> tryBodyStmts = new ArrayList<>();
            for (int i = firstStmt; i <= lastStmt && i < out.size(); i++) {
                tryBodyStmts.add(out.get(i));
            }

            if (!tryBodyStmts.isEmpty()) {
                // 跳过 MatchException 模式匹配处理器的 try-catch 包装.
                if (isMatchExceptionHandler(tci, ir)) {
                    continue;
                }

                // 同一保护区的 catch 必须按异常表顺序并列, 否则后面的 catch 会截获前一个处理器的重抛.
                // 提升的声明可能在 try 前面, 只替换本轮已经包装过的 try, 不重新移动声明.
                if (!isFinally && tryBodyStmts.getLast() instanceof TryStatement previous) {
                    var prior = wrapped.get(previous);
                    if (prior != null && prior.startPc() == tci.startPc() && prior.endPc() == tci.endPc()
                            && prior.tryBlocks().equals(tci.tryBlocks())) {
                        var sibling = buildTryCatch(ops, tci, previous.tryBody(), ir, exitBlocks);
                        var clauses = new ArrayList<>(previous.catchClauses());
                        clauses.addAll(sibling.catchClauses());
                        var combined = previous.rebuild(previous.tryBody(), clauses, null, previous.resources());
                        wrapped.put(combined, tci);
                        out.set(lastStmt, combined);
                        continue;
                    }
                }

                // try 内首次声明、try 外仍被读取的变量(如
                // CliArgs cli; try { cli = parse(); } catch ...; use(cli);)
                // 必须在 try 前声明一次,并将 try 内声明降为赋值.
                List<Statement> hoistedDecls =
                        hoistTryDeclarations(tci, exitBlocks, tryBodyStmts, ir);
                Statement tryBody = StatementUtils.blockOf(tryBodyStmts);
                TryStatement built = buildTryCatch(ops, tci, tryBody, ir, exitBlocks);

                if (!isFinally) {
                    wrapped.put(built, tci);
                }

                int firstGi = outGroupIdx.get(firstStmt);
                int tryIdx = firstStmt + hoistedDecls.size();
                for (int k = 0; k < hoistedDecls.size(); k++) {
                    out.add(firstStmt + k, hoistedDecls.get(k));
                    outGroupIdx.add(firstStmt + k, firstGi);
                }
                out.set(tryIdx, built);
                outGroupIdx.set(tryIdx, firstGi);
                // 移除已被吸收的语句
                int shiftedLast = lastStmt + hoistedDecls.size();
                for (int i = shiftedLast; i > tryIdx; i--) {
                    if (i < out.size()) {
                        out.remove(i);
                        outGroupIdx.remove(i);
                    }
                }
                if (isFinally) {
                    FinallyRecognizer.foldExitCopies(tci, ir, handlerInsns, built, out, outGroupIdx);
                }
            }
        }

        return out;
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
    private static List<Statement> hoistTryDeclarations(TryCatchInfo tci,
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
        for (BasicBlock b : ir.controlFlowGraph().blocks()) {
            if (region.contains(b) || b == ir.controlFlowGraph().entryBlock()
                    || b == ir.controlFlowGraph().exitBlock()) {
                continue;
            }
            for (IrInstruction insn : ir.instructionsOf(b)) {
                if (insn.opcode() == IrOpcode.STORE) {
                    for (int i = 1; i < insn.operands().size(); i++) {
                        addReadVar(insn.operands().get(i), readOutside);
                    }
                } else if (insn.opcode() == IrOpcode.INC) {
                    if (!insn.operands().isEmpty()) {
                        addReadVar(insn.operands().get(0), readOutside);
                    }
                } else {
                    for (Value op : insn.operands()) {
                        addReadVar(op, readOutside);
                    }
                }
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

    private static void addReadVar(Value op, Set<Variable> out) {
        if (op instanceof Variable v) {
            out.add(v);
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

    /**
     * 收集分支体内应包装的 try 区域:仅处理 tryBlocks 完全包含在分支内
     * 的区域——若 try 区域跨越整个 if/else(如 lock+try-finally 包裹分支体),
     * 由顶层包装处理,此处包装会产生双重 finally(unlock 两次).
     */
    static List<TryCatchInfo> collectBranchTryAnns(Set<BasicBlock> branchBlocks,
                                                   List<TryCatchInfo> tryCatchAnns,
                                                   LinearIr ir) {
        List<TryCatchInfo> branchTcis = new ArrayList<>();
        for (TryCatchInfo t : tryCatchAnns) {
            // 分支包含 try 区域的入口块(最小偏移)时才在此包装.
            // 使用入口块而非全部 tryBlocks——try 区域可能包含
            // 仅经异常边可达的处理器片段,它们不属于任何正常分支.
            BasicBlock entry = t.tryBlocks().stream()
                    .min(java.util.Comparator.comparingInt(BasicBlock::startOffset))
                    .orElse(null);
            if (entry == null || !branchBlocks.contains(entry)) {
                continue;
            }
            // 与分支外的正常路径区域共享同一处理器(javac 按分支
            // 拆分 finally 范围):由外层包装处理,此处包装会产生双重 finally.
            // 仅统计正常路径范围——纯处理器范围(如 catch 体受 finally
            // 保护)不属于此模式,不应阻止分支内包装.
            boolean sharedHandlerOutside = false;
            for (TryCatchInfo other : tryCatchAnns) {
                if (other == t
                        || !java.util.Objects.equals(other.handlerBlock(), t.handlerBlock())
                        || branchBlocks.containsAll(other.tryBlocks())) {
                    continue;
                }
                // 同一分支内被 javac 按分支拆分的多个范围:保留并在
                // wrapTryStatements 中按 handler 合并,不能误判为分支外共享.
                boolean touchesBranch = other.tryBlocks().stream()
                        .anyMatch(branchBlocks::contains);
                if (touchesBranch) {
                    continue;
                }
                boolean otherIsHandlerOnly =
                        isHandlerDerivedRegion(other.tryBlocks(), ir.controlFlowGraph());
                if (!otherIsHandlerOnly) {
                    sharedHandlerOutside = true;
                    break;
                }
            }
            if (!sharedHandlerOutside) {
                branchTcis.add(t);
            }
        }
        return branchTcis;
    }

    /** 区域是否完全由异常处理器块(经非异常边可达)组成. */
    private static boolean isHandlerDerivedRegion(Set<BasicBlock> blocks,
                                                  com.bingbaihanji.bdec.cfg.ControlFlowGraph graph) {
        if (blocks == null || blocks.isEmpty()) {
            return false;
        }
        java.util.Deque<BasicBlock> queue = new java.util.ArrayDeque<>();
        Set<BasicBlock> seen = new HashSet<>();
        for (BasicBlock b : blocks) {
            boolean hasExceptionPred = graph.incomingOf(b).stream()
                    .anyMatch(e -> e.kind() == EdgeKind.EXCEPTION);
            if (hasExceptionPred && seen.add(b)) {
                queue.add(b);
            }
        }
        if (seen.isEmpty()) {
            return false;
        }
        while (!queue.isEmpty()) {
            BasicBlock cur = queue.poll();
            for (var e : graph.outgoingOf(cur)) {
                BasicBlock t = e.target();
                if (blocks.contains(t) && seen.add(t)) {
                    queue.add(t);
                }
            }
        }
        return seen.containsAll(blocks);
    }

    /**
     * 检测 TryCatchInfo 是否表示 MatchException 模式匹配处理器.
     *
     * <p>记录模式/类型模式 switch 在字节码中生成 MatchException 处理器,
     * 其形式为:NEW MatchException + INVOKE <init> + THROW.
     * 这些处理器是编译器合成的,不是真正的 Java catch 子句.
     *
     * <p>若将此类处理器包装为 try-catch,会导致 try 体中的 INVOKE 和 STORE
     * 指令被拆分到不同基本块中,产生死代码(return 后跟随未执行语句).
     * 直接跳过 try-catch 包装,使 INVOKE+STORE 保持在一起.
     */
    static boolean isMatchExceptionHandler(TryCatchInfo info, LinearIr ir) {
        List<IrInstruction> handlerInsns = TryRegionAnalyzer.handlerInstructions(info, ir);
        if (handlerInsns.isEmpty()) {
            return false;
        }
        // 检查是否包含 NEW 指令(创建异常对象)
        boolean hasNew = false;
        boolean hasThrow = false;
        for (IrInstruction insn : handlerInsns) {
            if (insn.opcode() == IrOpcode.NEW) {
                // 检查创建的异常类型是否为 MatchException
                JavaType rt = insn.resultType();
                if (rt != null && rt.internalName() != null
                        && rt.internalName().contains("MatchException")) {
                    hasNew = true;
                }
            }
            if (insn.opcode() == IrOpcode.THROW) {
                hasThrow = true;
            }
        }
        return hasNew && hasThrow;
    }

    /** 递归移除合成重抛 {@code throw <catchVar>} 语句. */
    private static Statement stripSyntheticRethrow(Statement s, String catchVarName) {
        if (s == null || catchVarName == null) {
            return s;
        }
        if (s instanceof ThrowStatement ts && ts.expression() instanceof VarExpr v
                && catchVarName.equals(v.name())) {
            return null;
        }
        if (s instanceof BlockStatement bs) {
            List<Statement> out = new ArrayList<>();
            for (Statement c : bs.statements()) {
                Statement r = stripSyntheticRethrow(c, catchVarName);
                if (r != null) {
                    out.add(r);
                }
            }
            return new BlockStatement(out);
        }
        if (s instanceof com.bingbaihanji.bdec.ast.stmt.IfStatement i) {
            Statement then = stripSyntheticRethrow(i.thenBranch(), catchVarName);
            Statement els = i.elseBranch() != null
                    ? stripSyntheticRethrow(i.elseBranch(), catchVarName) : null;
            return new com.bingbaihanji.bdec.ast.stmt.IfStatement(i.condition(),
                    then != null ? then : new BlockStatement(List.of()), els);
        }
        return s;
    }

    /** 结构化翻译处理器区域(支持 catch 体内 if/else/分支). */
    static Statement translateHandlerRegion(ReducerOps ops, BasicBlock entry,
                                            Set<BasicBlock> region, LinearIr ir) {
        ControlFlowGraph graph = ir.controlFlowGraph();
        com.bingbaihanji.bdec.cfg.PostDominatorTree postDom =
                com.bingbaihanji.bdec.cfg.PostDominatorTree.compute(graph);
        List<Statement> stmts = RegionTranslator.translateRegion(ops, entry,
                region, ir, graph, new HashSet<>(), postDom, null);
        if (stmts.isEmpty()) {
            return new BlockStatement(List.of());
        }
        return stmts.size() == 1 ? stmts.get(0) : new BlockStatement(stmts);
    }

    /** 构建一个覆盖所有处理器块的 BlockGroup,沿 fallthrough 链从初始处理器块开始追踪 */
    static BlockGroup buildHandlerBlockGroup(TryCatchInfo info, LinearIr ir) {
        BlockGroup group = new BlockGroup(info.handlerBlock());
        ControlFlowGraph cfg = ir.controlFlowGraph();
        BasicBlock current = info.handlerBlock();
        Set<BasicBlock> visited = new HashSet<>();
        visited.add(current);
        while (true) {
            // 沿单一非异常后继追踪
            BasicBlock next = null;
            for (var edge : cfg.outgoingOf(current)) {
                if (edge.kind() != EdgeKind.EXCEPTION) {
                    if (next == null) {
                        next = edge.target();
                    } else {
                        next = null; // 多个后继 → 停止
                        break;
                    }
                }
            }
            if (next == null || next == cfg.exitBlock() || !visited.add(next)) {
                break;
            }
            // 停止于汇合点:后继有处理器链之外的非异常前驱
            //(如 try 的正常退出路径),说明已到达 try 的 follow 块,
            // 继续追踪会把后续无关代码(含 NEW 指令)误判为处理器体.
            boolean isJoin = false;
            for (var pe : cfg.incomingOf(next)) {
                if (pe.kind() != EdgeKind.EXCEPTION && !visited.contains(pe.source())) {
                    isJoin = true;
                    break;
                }
            }
            // 重抛终点(try-with-resources 的 throw t 共享块)仍是处理器的一部分,
            // 不能当作汇合点提前停止,否则重抛丢失,异常被吞.
            if (isJoin && !isRethrowTerminal(next, ir)) {
                break;
            }
            group.add(next);
            current = next;
        }
        return group;
    }

    /** 判断块是否为重抛终点(以 THROW 指令结尾). */
    private static boolean isRethrowTerminal(BasicBlock block, LinearIr ir) {
        List<IrInstruction> insns = ir.instructionsOf(block);
        return !insns.isEmpty() && insns.getLast().opcode() == IrOpcode.THROW;
    }

    /**
     * 根据 try-catch 信息构建 TryStatement.
     *
     * <p>检测 finally 块:当处理器为 catch-all(null 或 Throwable)
     * 且以 THROW 结尾(重新抛出模式)时,提取处理器体中除去 throw 之外的部分作为 finally 块.
     */
    static TryStatement buildTryCatch(ReducerOps ops, TryCatchInfo info, Statement tryBody, LinearIr ir) {
        return buildTryCatch(ops, info, tryBody, ir, null);
    }

    // 从异常表指向的处理器入口取异常对象绑定位置.
    private static List<Statement.Origin> handlerOrigins(TryCatchInfo info, LinearIr ir) {
        // 只绑定入口实际消费异常对象的指令, 不把处理器里的第一条业务语句归到 catch 行.
        var block = info.handlerBlock();
        if (block == null || block.instructions().isEmpty()) {
            return List.of();
        }
        var first = block.instructions().getFirst();
        int op = first.opcode();
        if (op == Opcode.ASTORE.code() || op == Opcode.POP.code()
                || (op >= Opcode.ASTORE_0.code() && op <= Opcode.ASTORE_3.code())) {
            return StatementUtils.origins(ir, first.offset());
        }
        return List.of();
    }

    // 从受保护区域和处理器构造 try 语句.
    static TryStatement buildTryCatch(ReducerOps ops, TryCatchInfo info, Statement tryBody,
                                      LinearIr ir, Set<BasicBlock> exitBlocks) {
        // 沿 handler 区域收集所有处理器指令.
        // CFG 可能因 finally 处理器中的自引用异常边而将处理器块分割,
        // 因此 THROW 可能位于后继块中.
        List<IrInstruction> handlerInsns = TryRegionAnalyzer.handlerInstructions(info, ir);

        // 检查是否为 finally 模式:catch-all + 重抛入口异常 + 未创建新异常对象.
        // 若处理器创建了新的异常对象(含 NEW 指令),则是 catch 子句
        //(如 record 模式匹配的 MatchException),而非 finally.
        boolean isFinally = TryRegionAnalyzer.isFinallyHandler(info, handlerInsns);

        if (isFinally) {
            // 结构化翻译整个处理器区域为 finally 体,并剥离合成重抛
            // throw <catchVar>(javac 在 finally 末尾重抛入口捕获的异常).
            Set<BasicBlock> finallyRegion = TryRegionAnalyzer.handlerRegion(info, ir);
            Variable finallyCatchVar = TryRegionAnalyzer.findCatchVar(handlerInsns);
            String catchVarName = finallyCatchVar != null ? finallyCatchVar.name() : null;
            // try 体内的局部声明在 finally 块中不可见(Java 块作用域):
            // 临时屏蔽这些名字,使 finally 中同名局部变量(如 try 正常路径副本
            // 中的 long cost 与 finally 自己的 long cost)独立声明而非误生成赋值.
            Set<String> tryDeclaredNames = new HashSet<>();
            AstCleanup.collectDeclaredNames(tryBody, tryDeclaredNames);
            Statement finallyBody;
            if (ops instanceof BlockReducer blockReducer) {
                blockReducer.beginIsolatedHandlerScope(tryDeclaredNames);
                try {
                    finallyBody = translateHandlerRegion(ops, info.handlerBlock(),
                            finallyRegion, ir);
                } finally {
                    blockReducer.endIsolatedHandlerScope();
                }
            } else {
                finallyBody = translateHandlerRegion(ops, info.handlerBlock(),
                        finallyRegion, ir);
            }
            finallyBody = stripSyntheticRethrow(finallyBody, catchVarName);
            if (finallyBody == null) {
                finallyBody = new BlockStatement(List.of());
            }

            // 基于 IR 偏移精确剥离 finally 正常退出路径副本(含循环/临时变量),
            // 再以结构化比较兜底剥离其余重复语句.
            Set<BasicBlock> effectiveExit = exitBlocks != null
                    ? exitBlocks : TryRegionAnalyzer.finallyExitBlocks(info, ir);
            List<int[]> copyRanges = TryRegionAnalyzer.finallyCopyRanges(
                    info, effectiveExit, ir);
            if (!copyRanges.isEmpty()) {
                Statement stripped = AstCleanup.stripByOffsetRanges(tryBody, copyRanges);
                tryBody = stripped != null ? stripped : new BlockStatement(List.of());
            }
            // 已按偏移剥离单次清理调用后, 不能再删除用户在保护区中主动执行的同名调用.
            if (copyRanges.isEmpty() || StatementUtils.collectStatements(finallyBody).size() != 1
                    || handlerInsns.stream().filter(insn -> insn.opcode() == IrOpcode.INVOKE).count() != 1) {
                tryBody = AstCleanup.stripDuplicatedFinally(tryBody, finallyBody);
            }
            // 若 try 体被完全剥离(所有语句都与 finally 重复),
            // 使用空块而非 null——null 会在 AST 重写阶段引发 NPE.
            if (tryBody == null) {
                tryBody = new BlockStatement(List.of());
            }
            tryBody = AstCleanup.stripSyntheticVoidReturns(tryBody);

            var result = new TryStatement(tryBody, List.of(), finallyBody, List.of(),
                    TryRegionAnalyzer.suppressedResource(info, ir, handlerInsns));
            result.setOrigins(handlerOrigins(info, ir));
            return result;
        }

        // 常规 catch 子句
        List<TryStatement.CatchClause> catchClauses = new ArrayList<>();
        String excType = shortCatchType(info.catchType());
        String catchVarName = TryRegionAnalyzer.resolveCatchVarName(handlerInsns);
        // 仅当处理器创建了 MatchException(record 模式匹配的编译器基础设施)
        // 才用占位 throw 保持可编译;普通用户 catch 创建其他对象(如 new Alert(...))
        // 必须走正常翻译,不能误判为合成处理器.
        Statement handlerBody;
        if (isMatchExceptionHandler(info, ir)) {
            // 编译器生成的 record 模式匹配处理器——用简单的 throw e 保持可编译
            handlerBody = new BlockStatement(List.of(
                    new com.bingbaihanji.bdec.ast.stmt.ThrowStatement(
                            new VarExpr(catchVarName))));
        } else {
            // 用户编写的 catch 子句:收集整个处理器区域(含分支/多块 catch 体),
            // 结构化翻译其中的 if/三元等控制流,不能只沿单一 fallthrough 链
            // 翻译首块而把分支后续块泄漏到 try 之外.
            Set<BasicBlock> handlerRegion = TryRegionAnalyzer.handlerRegion(info, ir);
            Set<String> tryDeclaredNames = new HashSet<>();
            AstCleanup.collectDeclaredNames(tryBody, tryDeclaredNames);
            if (ops instanceof BlockReducer blockReducer) {
                blockReducer.beginIsolatedHandlerScope(tryDeclaredNames);
                try {
                    ops.tryDeclareVar(catchVarName);
                    handlerBody = translateHandlerRegion(ops, info.handlerBlock(),
                            handlerRegion, ir);
                } finally {
                    blockReducer.endIsolatedHandlerScope();
                }
            } else {
                handlerBody = translateHandlerRegion(ops, info.handlerBlock(),
                        handlerRegion, ir);
            }
            if (handlerBody == null) {
                handlerBody = new BlockStatement(List.of());
            }
        }
        catchClauses.add(new TryStatement.CatchClause(
                excType != null ? excType : "Exception",
                catchVarName,
                handlerBody, handlerOrigins(info, ir)));
        tryBody = AstCleanup.stripSyntheticVoidReturns(tryBody);
        return new TryStatement(tryBody, catchClauses, null);
    }

    /**
     * 合并两个捕获类型:相同时保持单一;不同时(多 catch 联合类型,如
     * {@code catch (IOException | RuntimeException e)})以 "|" 连接内部名称.
     *
     * <p>javac 为同一 try 区域,同一处理器块发送多个异常表项,每项一个
     * catchType;反编译器须将其合并为单一 union 类型,而非丢到只剩一个.</p>
     */
    private static String mergeCatchTypes(String a, String b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        // 合并并整体去重:多轮 merge 只查相邻项会产生重复类型
        //(如 CCE|NPE 再并 CCE → CCE|NPE|CCE,multi-catch 重复类型非法).
        java.util.LinkedHashSet<String> types = new java.util.LinkedHashSet<>();
        for (String s : (a + "|" + b).split("\\|")) {
            if (!s.isEmpty()) {
                types.add(s);
            }
        }
        return String.join("|", types);
    }

    /**
     * 将 catchType(内部名称,可能以 "|" 连接多 catch 联合)转为源码短名,
     * 多类型以 " | " 连接(如 "IOException | RuntimeException").
     */
    private static String shortCatchType(String internal) {
        if (internal == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        int start = 0;
        for (int i = 0; i <= internal.length(); i++) {
            if (i == internal.length() || internal.charAt(i) == '|') {
                String part = internal.substring(start, i);
                int slash = part.lastIndexOf('/');
                String shortName = slash >= 0 ? part.substring(slash + 1) : part;
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append(shortName);
                start = i + 1;
            }
        }
        return sb.toString();
    }

}
