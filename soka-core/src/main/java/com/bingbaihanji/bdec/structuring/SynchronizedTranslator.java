package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.SynchronizedStatement;
import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.ir.InstructionRef;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.LinearIr;
import com.bingbaihanji.bdec.semantic.SemanticAnnotation;
import com.bingbaihanji.bdec.semantic.SemanticTag;

import com.bingbaihanji.bdec.cfg.EdgeKind;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;

/** 在分支归约后按已验证的监视器入口和异常范围还原同步块. */
public final class SynchronizedTranslator {

    // 仅提供无状态翻译操作.
    private SynchronizedTranslator() {
        throw new AssertionError();
    }

    // 保留锁表达式和入口在当前语句列表中的顺序, 不提前消费保护区内的组.
    static Statement header(ReducerOps ops, IrInstruction enter) {
        if (!enter.hasTag(SemanticTag.SYNCHRONIZED_BLOCK)) {
            return null;
        }
        return new SynchronizedStatement(ops.valueToExpr(enter.operands().getFirst()), new BlockStatement(List.of()));
    }

    // 每个释放处理器只填充对应的入口, 不再把返回块单独包装成第二个 synchronized.
    static boolean wrap(TryCatchInfo info, LinearIr ir, List<BlockGroup> groups,
                        List<Statement> statements, List<Integer> indices) {
        if (!TryRegionAnalyzer.isCatchAll(info)) {
            return false;
        }
        var handler = ir.instructionsOf(info.handlerBlock());
        if (handler.isEmpty() || handler.getFirst().opcode() != IrOpcode.STORE) {
            return false;
        }
        var tag = handler.getFirst().getAnnotation(SemanticTag.SYNCHRONIZED_BLOCK);
        if (tag == null || !(tag.get(SemanticAnnotation.KEY_MONITOR_ENTER, null) instanceof Integer offset)) {
            return false;
        }
        for (int i = 0; i < statements.size(); i++) {
            if (!(statements.get(i) instanceof SynchronizedStatement header) || header.sourceOffset() != offset) {
                continue;
            }
            // 共享释放尾部的第二个入口不能把已填入的同步体重新覆盖成空块.
            if (!StatementUtils.isEmptyBlock(header.body())) {
                return true;
            }
            var protectedBlocks = protectedBlocks(ir, offset);
            int end = i + 1;
            while (end < indices.size() && end < statements.size()) {
                var group = groups.get(indices.get(end));
                if (!group.blocks().stream().allMatch(b -> protectedBlocks.contains(b) || protectedOrReturn(b, info, ir))) {
                    break;
                }
                end++;
            }
            var body = new BlockStatement(List.copyOf(statements.subList(i + 1, end)));
            var sync = new SynchronizedStatement(header.monitorObject(), body);
            sync.setSourceOffset(offset);
            // Java 隐式完成两条释放路径和重抛, 均归属同一个同步语句, 不归到锁内业务行.
            var origins = new ArrayList<>(header.origins());
            for (var insn : ir.instructions()) {
                var source = insn.getAnnotation(SemanticTag.SYNCHRONIZED_BLOCK);
                if (source != null && offset.equals(source.get(SemanticAnnotation.KEY_MONITOR_ENTER, null))
                        && (insn.opcode() != IrOpcode.STORE || insn == handler.getFirst())) {
                    origins.addAll(StatementUtils.origins(ir, insn.sourceOffset()));
                }
            }
            sync.setOrigins(origins);
            statements.set(i, sync);
            statements.subList(i + 1, end).clear();
            indices.subList(i + 1, end).clear();
            break;
        }
        // 入口可能已在内部分支归约, 对应清理链仍然不能再生成 finally.
        return true;
    }

    // 重走识别器已验证的正常路径, 跨越多个保护片段, 但不跨越本层已配对的释放点.
    private static java.util.Set<BasicBlock> protectedBlocks(LinearIr ir, int offset) {
        var graph = ir.controlFlowGraph();
        var pending = new ArrayDeque<BasicBlock>();
        var visited = new HashSet<BasicBlock>();
        for (var block : graph.blocks()) {
            if (block.instructions().stream().anyMatch(i -> i.offset() == offset)) {
                visited.add(block);
                graph.outgoingOf(block).stream().filter(e -> e.kind() == EdgeKind.FALL_THROUGH)
                        .forEach(e -> pending.add(e.target()));
            }
        }
        while (!pending.isEmpty()) {
            var block = pending.remove();
            if (!visited.add(block)) {
                continue;
            }
            boolean released = ir.instructionsOf(block).stream().anyMatch(i -> i.opcode() == IrOpcode.MONITOR_EXIT
                    && i.hasTag(SemanticTag.SYNCHRONIZED_BLOCK) && Integer.valueOf(offset).equals(i.getAnnotation(
                    SemanticTag.SYNCHRONIZED_BLOCK).get(SemanticAnnotation.KEY_MONITOR_ENTER, null)));
            if (!released) {
                graph.outgoingOf(block).stream().filter(e -> e.kind() != EdgeKind.EXCEPTION)
                        .forEach(e -> pending.add(e.target()));
            }
        }
        return visited;
    }

    // javac 把栈上返回值留到解锁后返回, DEX 还会生成临时变量的 LOAD. 不移动锁外计算.
    private static boolean protectedOrReturn(BasicBlock block, TryCatchInfo info, LinearIr ir) {
        if (info.tryBlocks().contains(block) && block.startOffset() < info.endPc()) {
            return true;
        }
        var code = ir.instructionsOf(block);
        if (code.isEmpty() || code.getLast().opcode() != IrOpcode.RETURN) {
            return false;
        }
        if (info.tryBlocks().contains(block)) {
            return code.size() == 1 || code.size() == 2 && code.getFirst().opcode() == IrOpcode.LOAD;
        }
        // 嵌套锁会连续解锁再返回栈顶值. 只有返回值确实在本层锁内求值时才归入该层.
        return code.size() == 1 && !code.getFirst().operands().isEmpty()
                && code.getFirst().operands().getFirst() instanceof InstructionRef ref
                && info.tryBlocks().stream().anyMatch(b -> b.id() == ref.instruction().blockId());
    }
}
