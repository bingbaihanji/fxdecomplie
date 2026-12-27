package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.ast.stmt.BlockStatement;
import com.bingbaihanji.bdec.ast.stmt.Statement;
import com.bingbaihanji.bdec.ast.stmt.VariableDeclaration;
import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.ir.InstructionRef;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.LinearIr;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.TypeKind;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** DEX 在不同出口写同一局部 PHI 时, 只提前初始化新局部的常量默认值. */
final class LocalExit {
    private LocalExit() {
        throw new AssertionError();
    }

    // 普通出口赋常量, 另一条路径可能经异常处理器回到普通出口, 也可能直接写入成功值.
    private record Pair(BasicBlock fallback, BasicBlock success, BasicBlock join, IrInstruction store) {
        Variable variable() {
            return (Variable) store.operands().getFirst();
        }
    }

    private static Pair pair(BasicBlock fallback, LinearIr ir) {
        var graph = ir.controlFlowGraph();
        var next = graph.outgoingOf(fallback);
        if (next.size() != 1 || next.getFirst().kind() == EdgeKind.EXCEPTION) {
            return null;
        }
        var join = next.getFirst().target();
        var edges = graph.incomingOf(join);
        if (edges.size() != 2 || join == graph.exitBlock() || join.startOffset() <= fallback.startOffset()) {
            return null;
        }
        var other = edges.getFirst().source() == fallback ? edges.getLast() : edges.getFirst();
        var success = other.source();
        if (other.kind() != EdgeKind.GOTO || success == fallback || success.startOffset() >= join.startOffset()
                || graph.outgoingOf(success).size() != 1) {
            return null;
        }
        var store = singleStore(fallback, ir);
        var alt = singleStore(success, ir);
        if (store == null || alt == null || !(store.operands().get(1) instanceof InstructionRef ref)
                || ref.instruction().opcode() != IrOpcode.CONST || !(store.operands().getFirst() instanceof Variable v)
                || !(alt.operands().getFirst() instanceof Variable w) || v.isParameter() || w.isParameter()
                || v.type().kind() != TypeKind.INT
                || !v.name().equals(w.name()) || !v.type().equals(w.type()) || v.slot() != w.slot()) {
            return null;
        }
        return ir.localPhis().stream().anyMatch(phi -> phi.blockId() == join.id() && phi.slot() == v.slot()
                && phi.definitions().size() == 2 && phi.definitions().contains(v) && phi.definitions().contains(w))
                ? new Pair(fallback, success, join, store) : null;
    }

    private static IrInstruction singleStore(BasicBlock block, LinearIr ir) {
        IrInstruction store = null;
        for (var i : ir.instructionsOf(block)) {
            if (i.opcode() == IrOpcode.STORE && i.operands().size() == 2 && store == null) {
                store = i;
            } else if (i.opcode() != IrOpcode.CONST && i.opcode() != IrOpcode.LOAD) {
                return null;
            }
        }
        return store;
    }

    // 不移动调用或参数写入. 只有声明成功后才消费默认值块, 原来的成功赋值留在分支内.
    private static Statement initialize(ReducerOps ops, Pair pair, List<BlockGroup> groups, Set<BlockGroup> consumed) {
        var group = groups.stream().filter(g -> g.first() == pair.fallback() && g.blocks().size() == 1)
                .findFirst().orElse(null);
        var v = pair.variable();
        if (group == null || consumed.contains(group) || ops.isSkippedInstruction(pair.store().id())
                || groups.stream().noneMatch(g -> g.first() == pair.success() && !consumed.contains(g))
                || !ops.tryDeclareVar(v.name())) {
            return null;
        }
        consumed.add(group);
        ops.registerSkippedInstruction(pair.store().id());
        var init = new VariableDeclaration(v.type(), v.name(), ops.valueToExpr(pair.store().operands().get(1)));
        return StatementUtils.trace(init, ops.currentIr(), pair.store().sourceOffset());
    }

    // catch 和 guard 共享一个默认值块, 该块不是公共后续. 真正的合流点是赋值后的 PHI.
    static IfInfo guard(ReducerOps ops, IfInfo info, List<BlockGroup> groups, Set<BlockGroup> consumed,
                        List<Statement> prefix) {
        var ir = ops.currentIr();
        var graph = ir.controlFlowGraph();
        var fallback = info.follow();
        if (fallback == null || !info.elseBlocks().isEmpty() || !info.thenBlocks().contains(graph.exitBlock())
                || graph.incomingOf(fallback).stream().noneMatch(e -> ops.handlerBlocks().contains(e.source()))) {
            return info;
        }
        var pair = pair(fallback, ir);
        if (pair == null || !info.thenBlocks().contains(pair.success()) || !info.thenBlocks().contains(pair.join())) {
            return info;
        }
        var arm = IfTranslator.collectReachableBlocks(info.header(), pair.join(), graph);
        arm.remove(info.header());
        arm.remove(graph.exitBlock());
        arm.remove(fallback);
        if (!info.thenBlocks().containsAll(arm)) {
            return info;
        }
        var init = initialize(ops, pair, groups, consumed);
        if (init == null) {
            return info;
        }
        prefix.add(init);
        return new IfInfo(info.header(), pair.join(), arm, Set.of(), info.negateCondition());
    }

    static boolean initializedExit(ReducerOps ops, BasicBlock block, List<BasicBlock> exits) {
        var pair = pair(block, ops.currentIr());
        return pair != null && exits.contains(pair.join()) && ops.isSkippedInstruction(pair.store().id());
    }

    // DEX 保护区可能恰好在赋值后结束. 处理器直接跳到默认值块时, 纯比较和局部复制
    // 只在正常路径执行. 不把任何可能抛出异常的指令纳入额外的 catch 范围.
    static List<TryCatchInfo> guardRanges(ReducerOps ops, List<TryCatchInfo> ranges, Set<BasicBlock> arm) {
        if (ranges.size() != 1) {
            return ranges;
        }
        var range = ranges.getFirst();
        var ir = ops.currentIr();
        var edges = ir.controlFlowGraph().outgoingOf(range.handlerBlock());
        if (range.catchType() == null || edges.size() != 1 || edges.getFirst().kind() != EdgeKind.GOTO
                || !arm.containsAll(range.tryBlocks())) {
            return ranges;
        }
        var pair = pair(edges.getFirst().target(), ir);
        if (pair == null || !arm.contains(pair.success()) || arm.contains(pair.join())
                || !ops.isSkippedInstruction(pair.store().id())) {
            return ranges;
        }
        for (var block : arm) {
            if (!range.tryBlocks().contains(block) && (block.startOffset() < range.endPc()
                    || ir.instructionsOf(block).stream().anyMatch(i -> switch (i.opcode()) {
                        case LOAD, STORE, CONST, CONDITION, RETURN -> false;
                        default -> true;
                    }))) {
                return ranges;
            }
        }
        return List.of(new TryCatchInfo(Set.copyOf(arm), range.handlerBlock(), range.catchType(),
                range.startPc(), range.endPc()));
    }

    // 包括最后一次失败的条件检查. 头部写入不能被 CFG 折叠移到测试之后.
    static List<Variable> liveHeaderStores(LoopInfo loop, LinearIr ir) {
        var header = loop.header();
        var instructions = ir.instructionsOf(header);
        if (loop.latches().contains(header) || instructions.stream().noneMatch(i -> i.opcode() == IrOpcode.CONDITION)) {
            return List.of();
        }
        List<Variable> live = new ArrayList<>();
        for (var i : instructions) {
            if (i.opcode() != IrOpcode.STORE || i.operands().size() != 2
                    || !(i.operands().getFirst() instanceof Variable v) || v.isParameter()
                    || !(i.operands().get(1) instanceof InstructionRef ref) || ref.instruction().opcode() != IrOpcode.CONST) {
                continue;
            }
            if (ir.instructions().stream().anyMatch(use -> use.sourceOffset() > header.endOffset()
                    && use.operands().contains(v) && (use.opcode() != IrOpcode.STORE || use.operands().getFirst() != v)
                    && loop.body().stream().noneMatch(b -> b.id() == use.blockId()))) {
                live.add(v);
            }
        }
        return live;
    }

    // 循环后读取同一 SSA 版本时, 仅提升声明, 不改变每次写入的时机.
    static List<Statement> beforeLoop(ReducerOps ops, LoopInfo loop, List<BlockGroup> groups, Set<BlockGroup> consumed) {
        var ir = ops.currentIr();
        var graph = ir.controlFlowGraph();
        List<Statement> prefix = new ArrayList<>();
        var header = loop.header();
        for (var v : liveHeaderStores(loop, ir)) {
            if (ops.tryDeclareVar(v.name())) {
                prefix.add(new VariableDeclaration(v.type(), v.name(), null));
            }
        }
        for (var edge : graph.outgoingOf(header)) {
            if (edge.kind() != EdgeKind.TRUE_BRANCH || loop.body().contains(edge.target())) {
                continue;
            }
            var pair = pair(edge.target(), ir);
            if (pair != null && pair.fallback().startOffset() > header.endOffset()
                    && loop.body().contains(pair.success()) && graph.incomingOf(pair.fallback()).size() == 1
                    && graph.incomingOf(pair.success()).size() == 1 && !loop.body().contains(pair.join())) {
                var init = initialize(ops, pair, groups, consumed);
                if (init != null) {
                    prefix.add(init);
                }
            }
        }
        return prefix;
    }

    static boolean breaksAfterStore(ReducerOps ops, BasicBlock header, BasicBlock block) {
        var ir = ops.currentIr();
        if (header == null || block == header || ir.controlFlowGraph().outgoingOf(block).size() != 1) {
            return false;
        }
        for (var edge : ir.controlFlowGraph().outgoingOf(header)) {
            if (edge.kind() == EdgeKind.TRUE_BRANCH) {
                var pair = pair(edge.target(), ir);
                if (pair != null && pair.success() == block && ops.isSkippedInstruction(pair.store().id())) {
                    return true;
                }
            }
        }
        return false;
    }

    static Statement prepend(List<Statement> prefix, Statement loop) {
        if (prefix.isEmpty()) {
            return loop;
        }
        if (loop != null) {
            prefix.add(loop);
        }
        return new BlockStatement(prefix);
    }
}
