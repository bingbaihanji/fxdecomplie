package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.ir.InstructionRef;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.LinearIr;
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
        for (IrInstruction insn : allInsns) {
            if (insn.opcode() == IrOpcode.INVOKE
                    && insn.hasTag(SemanticTag.CONSTRUCTOR_DELEGATION)
                    && !insn.hasTag(SemanticTag.THIS_CONSTRUCTOR)
                    && !insn.hasTag(SemanticTag.SUPER_CONSTRUCTOR)) {
                // 只有第一个操作数是接收者. 构造参数中的其他 new 不能绑定到本次调用.
                if (!insn.operands().isEmpty() && insn.operands().getFirst() instanceof InstructionRef ref
                        && ref.instruction().opcode() == IrOpcode.NEW) {
                    newToInit.computeIfAbsent(ref.instruction().id(), k -> new ArrayList<>()).add(insn);
                    initToSkip.add(insn.id());
                }
            }
        }
        return new MergeResult(newToInit, initToSkip);
    }

    /** 合并结果:NEW 指令 ID → 对应 {@code <init>} 调用列表,及需跳过的 INVOKE ID. */
    record MergeResult(Map<Integer, List<IrInstruction>> newToInit,
                       Set<Integer> initToSkip) {}
}
