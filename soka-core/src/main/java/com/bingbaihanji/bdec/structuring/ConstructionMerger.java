package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.ir.InstructionRef;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.LinearIr;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.semantic.SemanticTag;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 构造器合并预遍历——从 {@link BlockReducer} 中提取的跨组 NEW + INVOKE
 * {@code <init>} 对合并逻辑(里程碑 Phase 3).
 *
 * <p>对标 CFR 的 CondenseConstruction 和 Vineflower 的
 * {@code SimplifyExprentsHelper.isSimpleConstructorInvocation()}.
 * 当 NEW 指令和对应的 CONSTRUCTOR_DELEGATION INVOKE 被拆分到
 * 不同的 BlockGroup 中时(例如记录,sealed 类构造),执行合并.</p>
 */
final class ConstructionMerger {

    private ConstructionMerger() {}

    /**
     * 全局预遍历:合并跨组的 NEW + INVOKE {@code <init>} 对.
     *
     * <p>如果仅做组内合并,会产生:
     * <pre>{@code
     *   RecordDemo("Alice", 25);  // 孤立的构造函数调用
     *   RecordDemo r = new RecordDemo(); // 无参 new
     * }</pre>
     * 而不是正确的:
     * <pre>{@code RecordDemo r = new RecordDemo("Alice", 25);}</pre>
     */
    static MergeResult merge(List<BlockGroup> groups, LinearIr ir) {
        // 接收者可以跨组定义, 因此在整个方法内查找初始化调用.
        List<IrInstruction> allInsns = new ArrayList<>();
        for (BlockGroup group : groups) {
            allInsns.addAll(group.allIrInstructions(ir));
        }

        // 合并所有 CONSTRUCTOR_DELEGATION INVOKE(非 this/super)到其对应的 NEW 指令中
        Map<Integer, List<IrInstruction>> newToInit = new HashMap<>();
        Set<Integer> initToSkip = new HashSet<>();
        // 转换器可能将未初始化对象暂存在局部槽后再跨保护区调用无参构造器.
        Map<Variable, IrInstruction> allocations = new HashMap<>();
        Map<Variable, IrInstruction> stores = new HashMap<>();
        Map<Integer, IrInstruction> deferred = new HashMap<>();
        for (IrInstruction insn : allInsns) {
            if (insn.opcode() == IrOpcode.STORE && insn.operands().size() == 2
                    && insn.operands().getFirst() instanceof Variable target
                    && insn.operands().getLast() instanceof InstructionRef ref
                    && ref.instruction().opcode() == IrOpcode.NEW) {
                allocations.put(target, ref.instruction());
                stores.put(target, insn);
            }
            if (insn.opcode() == IrOpcode.INVOKE
                    && insn.hasTag(SemanticTag.CONSTRUCTOR_DELEGATION)
                    && !insn.hasTag(SemanticTag.THIS_CONSTRUCTOR)
                    && !insn.hasTag(SemanticTag.SUPER_CONSTRUCTOR)) {
                // 只有第一个操作数是接收者. 构造参数中的其他 new 不能绑定到本次调用.
                if (!insn.operands().isEmpty() && insn.operands().getFirst() instanceof InstructionRef ref
                        && ref.instruction().opcode() == IrOpcode.NEW) {
                    newToInit.computeIfAbsent(ref.instruction().id(), k -> new ArrayList<>()).add(insn);
                    initToSkip.add(insn.id());
                } else if (!insn.operands().isEmpty() && insn.operands().getFirst() instanceof Variable receiver) {
                    var allocation = allocations.get(receiver);
                    if (allocation != null && insn.operands().size() > 1
                            && canDefer(stores.get(receiver), insn, ir, receiver)) {
                        // 构造实参可能有前置调用和局部赋值. 声明在实际初始化点发射, 不提前求值.
                        newToInit.put(allocation.id(), List.of(insn));
                        deferred.put(insn.id(), stores.get(receiver));
                    } else if (allocation != null && insn.operands().size() == 1 && onlyCopiesBetween(allocation, insn, ir)) {
                        newToInit.computeIfAbsent(allocation.id(), k -> new ArrayList<>()).add(insn);
                        initToSkip.add(insn.id());
                    }
                }
            }
        }
        return new MergeResult(newToInit, initToSkip, deferred);
    }

    // 必须是无分支, 无别名的唯一初始化路径. 允许 DEX 将同一路径按异常表拆块.
    private static boolean canDefer(IrInstruction store, IrInstruction init, LinearIr ir, Variable receiver) {
        int start = store.sourceOffset();
        int end = init.sourceOffset();
        if (start >= end || init.operands().subList(1, init.operands().size()).contains(receiver)) {
            return false;
        }
        var graph = ir.controlFlowGraph();
        for (var block : graph.blocks()) {
            if (block.endOffset() < start || block.startOffset() > end) {
                continue;
            }
            if (block.startOffset() > start && graph.incomingOf(block).size() != 1
                    || block.endOffset() < end && graph.outgoingOf(block).stream().anyMatch(e -> switch (e.kind()) {
                        case EXCEPTION, FALL_THROUGH -> false;
                        default -> true;
                    })) {
                return false;
            }
            for (var i : ir.instructionsOf(block)) {
                if (i.sourceOffset() > start && i.sourceOffset() < end && i.opcode() != IrOpcode.LOAD
                        && i.operands().contains(receiver)) {
                    return false;
                }
            }
        }
        return true;
    }

    // 不将构造移过其他调用或控制流分支.
    private static boolean onlyCopiesBetween(IrInstruction allocation, IrInstruction init, LinearIr ir) {
        if (allocation.sourceOffset() >= init.sourceOffset()) {
            return false;
        }
        // 保护区可以拆分, 但处理器的类型, 目标和匹配次序必须保持一致.
        record Handler(String type, com.bingbaihanji.bdec.cfg.BasicBlock target) { }
        var allocationHandlers = new ArrayList<Handler>();
        var initHandlers = new ArrayList<Handler>();
        for (var range : ir.controlFlowGraph().exceptionRanges()) {
            var handler = new Handler(range.catchType(), range.handlerBlock());
            if (allocation.sourceOffset() >= range.startPc() && allocation.sourceOffset() < range.endPc()) {
                allocationHandlers.add(handler);
            }
            if (init.sourceOffset() >= range.startPc() && init.sourceOffset() < range.endPc()) {
                initHandlers.add(handler);
            }
        }
        if (!allocationHandlers.equals(initHandlers)) {
            return false;
        }
        for (var insn : ir.method().instructions()) {
            if (insn.offset() > allocation.sourceOffset() && insn.offset() < init.sourceOffset()
                    && !insn.mnemonic().startsWith("aload") && !insn.mnemonic().startsWith("astore")) {
                return false;
            }
        }
        return true;
    }

    /** 合并结果:NEW 指令 ID → 对应 {@code <init>} 调用列表,及需跳过的 INVOKE ID. */
    record MergeResult(Map<Integer, List<IrInstruction>> newToInit,
                       Set<Integer> initToSkip, Map<Integer, IrInstruction> deferred) {}
}
