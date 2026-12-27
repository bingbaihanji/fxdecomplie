package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.IfStatement;
import com.bingbaihanji.bdec.ast.stmt.LoopStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.TryStatement;
import com.bingbaihanji.bdec.bytecode.model.Instruction;
import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.LinearIr;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.TypeKind;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * finally 块识别与合并器.
 *
 * <p>后处理遍历,将共享同一异常处理器的相邻 try-catch-finally 块
 * 合并为单个统一的 TryStatement.
 *
 * <p>设计参考了 Vineflower 的 {@code FinallyProcessor},
 * 该处理器遍历结构化语句图以检测并合并 try-exit 路径和 catch-all 处理器
 * 路径上的重复代码.
 *
 * <p>检测的模式(源自 RingBuffer.offer 示例):
 * <pre>
 *   try { lock.unlock(); return false; } finally { lock.unlock(); throw e; }
 *   try { enqueue(e); return true; }    finally { lock.unlock(); throw e; }
 *   → 合并为单个 try-finally,try 体为二者组合
 * </pre>
 */
public final class FinallyRecognizer {

    // 一侧提前返回时后支配点是方法出口, 另一侧跨过重抛处理器的 goto 才是 try 后续代码的入口.
    static BasicBlock branchFollow(BasicBlock header, BasicBlock left, BasicBlock right, LinearIr ir) {
        var graph = ir.controlFlowGraph();
        for (var edge : graph.outgoingOf(header)) {
            if (edge.kind() != EdgeKind.EXCEPTION || edge.catchType() != null) {
                continue;
            }
            var handler = edge.target();
            var cleanup = rethrowChain(handler, ir);
            if (cleanup.isEmpty()) {
                continue;
            }
            for (var branch : List.of(left, right)) {
                var edges = graph.outgoingOf(branch);
                if (edges.stream().noneMatch(e -> e.kind() == EdgeKind.EXCEPTION && e.target() == handler)) {
                    continue;
                }
                for (var next : edges) {
                    if (next.kind() != EdgeKind.FALL_THROUGH || !sameCleanup(next.target(), cleanup)) {
                        continue;
                    }
                    for (var jump : graph.outgoingOf(next.target())) {
                        if (jump.kind() == EdgeKind.GOTO && jump.target().startOffset() > cleanup.getLast().offset()) {
                            return jump.target();
                        }
                    }
                }
            }
        }
        return graph.exitBlock();
    }

    // 自保护异常表可能把保存异常的 astore 单独切成一个块, 只接受唯一的顺序后继.
    private static List<Instruction> rethrowChain(BasicBlock handler, LinearIr ir) {
        var instructions = handler.instructions();
        var body = ir.instructionsOf(handler);
        if (instructions.size() == 1 && instructions.getFirst().mnemonic().startsWith("astore")) {
            var edges = ir.controlFlowGraph().outgoingOf(handler).stream()
                    .filter(e -> e.kind() != EdgeKind.EXCEPTION).toList();
            if (edges.size() != 1 || edges.getFirst().kind() != EdgeKind.FALL_THROUGH) {
                return List.of();
            }
            var next = edges.getFirst().target();
            instructions = new ArrayList<>(instructions);
            instructions.addAll(next.instructions());
            body = new ArrayList<>(body);
            body.addAll(ir.instructionsOf(next));
        }
        return TryRegionAnalyzer.handlerRethrowsCatchVar(body) ? instructions : List.of();
    }

    // javac 正常路径以 goto 跳过异常路径的 astore / 清理 / aload / athrow. 中间指令逐条核对操作数.
    private static boolean sameCleanup(BasicBlock copy, List<Instruction> exceptional) {
        var normal = copy.instructions();
        if (normal.size() < 2 || normal.size() + 2 != exceptional.size()
                || !normal.getLast().mnemonic().startsWith("goto")
                || copy.startOffset() >= exceptional.getFirst().offset()
                || !exceptional.getFirst().mnemonic().startsWith("astore")
                || !exceptional.get(exceptional.size() - 2).mnemonic().startsWith("aload")
                || !exceptional.getLast().mnemonic().equals("athrow")) {
            return false;
        }
        for (int i = 0; i < normal.size() - 1; i++) {
            var a = normal.get(i);
            var b = exceptional.get(i + 1);
            if (a.opcode() != b.opcode() || !a.rawOperands().equals(b.rawOperands())) {
                return false;
            }
        }
        return true;
    }

    // 识别拆分保护区中共享的单调用清理链. 正常和 catch 返回前的副本可能使用不同的暂存槽.
    static void foldExitCopies(TryCatchInfo info, LinearIr ir, List<IrInstruction> handler,
                               TryStatement result, List<Statement> out, List<Integer> indices) {
        var cleanup = StatementUtils.collectStatements(result.finallyBody());
        var calls = handler.stream().filter(i -> i.opcode() == IrOpcode.INVOKE).toList();
        if (cleanup.size() != 1 || calls.size() != 1 || info.tryBlocks().size() < 2) {
            return;
        }
        var call = calls.getFirst();
        if (call.operands().size() != 1 || !(call.operands().getFirst() instanceof Variable saved)
                || cleanup.getFirst().origins().stream().noneMatch(o -> o.offset() == call.sourceOffset())) {
            return;
        }
        // 同一方法内核对真实调用操作码和常量池引用, 不按方法名或整块操作码序列猜测.
        Map<Integer, Instruction> code = new HashMap<>();
        for (var instruction : ir.method().instructions()) {
            code.put(instruction.offset(), instruction);
        }
        var original = code.get(call.sourceOffset());
        if (original == null || original.rawOperands().isEmpty()) {
            return;
        }
        var chain = rethrowChain(info.handlerBlock(), ir);
        List<int[]> copies = new ArrayList<>();
        var origins = new ArrayList<>(cleanup.getFirst().origins());
        for (var block : ir.controlFlowGraph().blocks()) {
            // tryBlocks 可能还包含人为扩展的末尾返回块, 实际受保护范围以异常边为准.
            if (block == info.handlerBlock() || ir.controlFlowGraph().outgoingOf(block).stream()
                    .anyMatch(e -> e.kind() == EdgeKind.EXCEPTION && e.target() == info.handlerBlock())) {
                continue;
            }
            var body = ir.instructionsOf(block).stream().filter(i -> i.opcode() != IrOpcode.LOAD).toList();
            boolean jumpCopy = body.size() == 1 && (sameCleanup(block, chain)
                    || TryRegionAnalyzer.isSharedJump(block, ir));
            boolean returnCopy = (body.size() == 2 || body.size() == 3 && body.get(1).opcode() == IrOpcode.CONST)
                    && body.getLast().opcode() == IrOpcode.RETURN;
            // 外层 catch 可能只保护清理调用, 将紧邻的取局部变量并返回切到下一个块.
            if (!jumpCopy && !returnCopy && body.size() == 1) {
                var graph = ir.controlFlowGraph();
                var normal = graph.outgoingOf(block).stream().filter(e -> e.kind() != EdgeKind.EXCEPTION).toList();
                if (normal.size() == 1 && normal.getFirst().kind() == EdgeKind.FALL_THROUGH) {
                    var next = normal.getFirst().target();
                    returnCopy = graph.incomingOf(next).size() == 1 && next.instructions().size() == 2
                            && next.firstInstruction().mnemonic().matches("[ailfd]load(_[0-3])?")
                            && next.lastInstruction().mnemonic().endsWith("return");
                }
            }
            if (!jumpCopy && !returnCopy) {
                continue;
            }
            var invoke = body.getFirst();
            var candidate = code.get(invoke.sourceOffset());
            if (invoke.opcode() != IrOpcode.INVOKE || candidate == null || candidate.opcode() != original.opcode()
                    || !candidate.rawOperands().equals(original.rawOperands()) || invoke.operands().size() != 1
                    || !(invoke.operands().getFirst() instanceof Variable argument)
                    || !matchesExit(block, info, ir, saved, argument)) {
                continue;
            }
            copies.add(new int[]{invoke.sourceOffset(), invoke.sourceOffset()});
            origins.addAll(StatementUtils.origins(ir, invoke.sourceOffset()));
        }
        if (!copies.isEmpty()) {
            // 保留各自 return 和原始地址, 只把已验证的重复调用收敛到 finally 行.
            cleanup.getFirst().setOrigins(origins);
            for (int i = out.size() - 1; i >= 0; i--) {
                var stripped = AstCleanup.stripByOffsetRanges(out.get(i), copies);
                if (stripped == null) {
                    out.remove(i);
                    indices.remove(i);
                } else {
                    out.set(i, stripped);
                }
            }
        }
    }

    // 所有进入清理副本的路径必须来自该保护区, 中途不能有调用或覆盖锁定的参数槽.
    private static boolean matchesExit(BasicBlock exit, TryCatchInfo info, LinearIr ir,
                                       Variable saved, Variable argument) {
        var cfg = ir.controlFlowGraph();
        var pending = new ArrayDeque<BasicBlock>();
        Set<BasicBlock> seen = new HashSet<>();
        pending.add(exit);
        boolean reached = false;
        while (!pending.isEmpty()) {
            var current = pending.remove();
            if (!seen.add(current)) {
                continue;
            }
            if (cfg.incomingOf(current).isEmpty()) {
                return false;
            }
            for (var edge : cfg.incomingOf(current)) {
                var before = edge.source();
                if (edge.kind() == EdgeKind.EXCEPTION || before == cfg.entryBlock()) {
                    return false;
                }
                if (info.tryBlocks().contains(before)) {
                    if (!sameArgument(before, ir, saved, argument)) {
                        return false;
                    }
                    reached = true;
                    continue;
                }
                for (var insn : ir.instructionsOf(before)) {
                    if (insn.opcode() == IrOpcode.LOAD || insn.opcode() == IrOpcode.CONDITION
                            || insn.opcode() == IrOpcode.CONST) {
                        continue;
                    }
                    if (insn.opcode() != IrOpcode.STORE || !(insn.operands().getFirst() instanceof Variable v)
                            || v.slot() == argument.slot() || v.slot() == saved.slot()) {
                        return false;
                    }
                }
                pending.add(before);
            }
        }
        return reached;
    }

    // 沿唯一正常前驱逆向替换局部复制, 到达同一槽才证明两个清理实参相等. 不跨越汇合点和异常边.
    private static boolean sameArgument(BasicBlock block, LinearIr ir, Variable saved, Variable argument) {
        if (saved.equals(argument)) {
            return true;
        }
        // 不用整数槽的复制推导引用别名, 尤其不能越过 IINC.
        if (saved.type().kind() != TypeKind.CLASS
                || argument.type().kind() != TypeKind.CLASS) {
            return false;
        }
        int left = saved.slot();
        int right = argument.slot();
        Set<BasicBlock> seen = new HashSet<>();
        while (seen.add(block)) {
            for (var insn : ir.instructionsOf(block).reversed()) {
                if (insn.opcode() != IrOpcode.STORE || !(insn.operands().getFirst() instanceof Variable v)
                        || v.slot() != left && v.slot() != right) {
                    continue;
                }
                if (!(insn.operands().getLast() instanceof Variable source) || source.slot() < 0) {
                    return false;
                }
                if (v.slot() == left) {
                    left = source.slot();
                } else {
                    right = source.slot();
                }
                if (left == right) {
                    return true;
                }
            }
            var incoming = ir.controlFlowGraph().incomingOf(block);
            if (incoming.size() != 1 || incoming.getFirst().kind() == EdgeKind.EXCEPTION) {
                break;
            }
            block = incoming.getFirst().source();
        }
        return false;
    }

    /**
     * 合并共享同一处理器的相邻 try-catch-finally 块.
     *
     * @param root         BlockReducer 生成的顶层 BlockStatement
     * @param tryCatchAnns try 入口块 → TryCatchInfo 的映射
     * @return 合并后的语句树(若无变更则返回同一对象)
     */
    public BlockStatement merge(BlockStatement root,
                                List<TryCatchInfo> tryCatchAnns) {
        List<Statement> merged = mergeList(root.statements(), tryCatchAnns);
        return new BlockStatement(merged);
    }

    /**
     * 在语句列表中合并共享同一处理器的相邻 try-finally 块.
     *
     * @param stmts        语句列表
     * @param tryCatchAnns try 入口块 → TryCatchInfo 映射
     * @return 合并后的语句列表
     */
    private List<Statement> mergeList(List<Statement> stmts,
                                      List<TryCatchInfo> tryCatchAnns) {
        // 构建索引:对每个 TryStatement 找到其处理器块,
        // 使用 TryCatchInfo.handlerBlock() 作为合并键
        Map<Statement, BasicBlock> tryToHandler = new HashMap<>();
        for (Statement s : stmts) {
            findTryStatements(s, tryCatchAnns, tryToHandler, new HashSet<>());
        }

        // 合并:遍历扁平的语句列表,将具有相同处理器的相邻 TryStatement 合并为一个
        List<Statement> result = new ArrayList<>();
        List<Statement> pendingTryBodies = null;
        TryStatement pendingFinally = null;
        BasicBlock pendingHandler = null;

        for (Statement s : stmts) {
            BasicBlock handler = tryToHandler.get(s);

            if (handler != null && s instanceof TryStatement ts && ts.finallyBody() != null) {
                // 这是一个 try-finally.检查是否应与待处理组合并.
                if (pendingHandler != null && pendingHandler.equals(handler)) {
                    // 合并:将此 try 体添加到待处理组
                    pendingTryBodies.add(ts.tryBody());
                    // 保留第一个 finally 体(它们共享同一个处理器)
                    continue;
                }

                // 在开始新组之前刷新待处理组
                if (pendingTryBodies != null && !pendingTryBodies.isEmpty()) {
                    result.add(buildMergedTry(pendingTryBodies, pendingFinally));
                }

                // 开始新的待处理组
                pendingTryBodies = new ArrayList<>();
                pendingTryBodies.add(ts.tryBody());
                pendingFinally = ts;
                pendingHandler = handler;
            } else {
                // 非 try 语句:先刷新待处理组
                if (pendingTryBodies != null && !pendingTryBodies.isEmpty()) {
                    result.add(buildMergedTry(pendingTryBodies, pendingFinally));
                    pendingTryBodies = null;
                    pendingFinally = null;
                    pendingHandler = null;
                }
                result.add(s);
            }
        }

        // 刷新最后的待处理组
        if (pendingTryBodies != null && !pendingTryBodies.isEmpty()) {
            result.add(buildMergedTry(pendingTryBodies, pendingFinally));
        }

        // 递归处理嵌套语句
        List<Statement> processed = new ArrayList<>();
        for (Statement s : result) {
            processed.add(processNested(s, tryCatchAnns));
        }
        return processed;
    }

    /** 从多个 try 体和单个共享 finally 构建合并后的 TryStatement */
    private TryStatement buildMergedTry(List<Statement> tryBodies, TryStatement original) {
        Statement mergedBody;
        if (tryBodies.size() == 1) {
            mergedBody = tryBodies.get(0);
        } else {
            mergedBody = new BlockStatement(new ArrayList<>(tryBodies));
        }
        return original.rebuild(mergedBody, List.of(), original.finallyBody(), original.resources());
    }

    /** 递归处理嵌套的 BlockStatement */
    private Statement processNested(Statement s, List<TryCatchInfo> tryCatchAnns) {
        if (s instanceof BlockStatement bs) {
            List<Statement> merged = mergeList(bs.statements(), tryCatchAnns);
            return new BlockStatement(merged);
        }
        if (s instanceof IfStatement ifStmt) {
            Statement thenBody = processNested(ifStmt.thenBranch(), tryCatchAnns);
            Statement elseBody = ifStmt.elseBranch() != null
                    ? processNested(ifStmt.elseBranch(), tryCatchAnns) : null;
            return ifStmt.derived(new IfStatement(ifStmt.condition(), thenBody, elseBody));
        }
        if (s instanceof LoopStatement loop) {
            Statement body = processNested(loop.body(), tryCatchAnns);
            return loop.derived(new LoopStatement(loop.loopKind(), loop.condition(), body));
        }
        if (s instanceof TryStatement ts) {
            Statement tryBody = processNested(ts.tryBody(), tryCatchAnns);
            List<TryStatement.CatchClause> catchClauses = ts.catchClauses();
            Statement finallyBody = ts.finallyBody() != null
                    ? processNested(ts.finallyBody(), tryCatchAnns) : null;
            return ts.rebuild(tryBody, catchClauses, finallyBody, ts.resources());
        }
        return s;
    }

    /**
     * 使用 tryCatchAnns 将 TryStatement 映射到其处理器块.
     * 只合并入口地址一致的片段, 不依赖异常表排列顺序.
     */
    private void findTryStatements(Statement s,
                                   List<TryCatchInfo> tryCatchAnns,
                                   Map<Statement, BasicBlock> result,
                                   Set<Statement> visited) {
        if (!visited.add(s)) {
            return;
        }
        if (s instanceof TryStatement ts && ts.finallyBody() != null) {
            for (TryCatchInfo tci : tryCatchAnns) {
                if (ts.catchClauses().isEmpty() && ts.origins().size() == 1 && tci.handlerBlock() != null
                        && ts.origins().getFirst().offset() == tci.handlerBlock().startOffset()) {
                    result.put(s, tci.handlerBlock());
                    break;
                }
            }
        }
        // 递归处理子语句
        if (s instanceof BlockStatement bs) {
            for (Statement child : bs.statements()) {
                findTryStatements(child, tryCatchAnns, result, visited);
            }
        }
        if (s instanceof IfStatement ifStmt) {
            findTryStatements(ifStmt.thenBranch(), tryCatchAnns, result, visited);
            if (ifStmt.elseBranch() != null) {
                findTryStatements(ifStmt.elseBranch(), tryCatchAnns, result, visited);
            }
        }
        if (s instanceof LoopStatement loop) {
            findTryStatements(loop.body(), tryCatchAnns, result, visited);
        }
        if (s instanceof TryStatement ts) {
            findTryStatements(ts.tryBody(), tryCatchAnns, result, visited);
            if (ts.finallyBody() != null) {
                findTryStatements(ts.finallyBody(), tryCatchAnns, result, visited);
            }
        }
    }
}
