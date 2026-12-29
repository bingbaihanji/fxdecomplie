package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.List;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 同步区和清理区外前向菱形的两个直线臂及汇合后仍需读取的值. */
record DexMonitorChoice(DexFrontend.Preview first, DexFrontend.Preview second, List<Value> values) {
    /** 两个表达式均在原分支末尾读取, 不提升可能抛出的求值. */
    record Value(String type, String name, String first, String second) {}

    // 区间与跳转已由调用方核准. segment 只允许直线动作, 不允许跳入另一臂或提前释放.
    static DexMonitorChoice decode(DexTypedMethod method, DexTypedSsa ssa, DexTypedRegisters slots,
                                   String result, int pc, int jump, int other, int merge) {
        var left = slots.copy();
        var right = slots.copy();
        var first = method.segment(pc + 2, jump, result, left, false);
        var second = method.segment(other, merge, result, right, false);
        var changed = ssa.overwritten(pc + 2, merge);
        changed.and(ssa.liveness().snapshot(merge));
        slots.retain(left);
        slots.retain(right);
        var values = new ArrayList<Value>();
        for (int slot = changed.nextSetBit(0); slot >= 0; slot = changed.nextSetBit(slot + 1)) {
            ssa.joins().verifyLive(merge, slot);
            String type = left.descriptor(slot);
            require(type.equals(right.descriptor(slot)) && !type.contains("$"));
            require(left.generic(slot).equals(right.generic(slot)));
            // 不让单臂的多义零值证据越过 PHI. 缺少唯一声明时宁可拒绝.
            require(!left.isSharedNull(slot) && !right.isSharedNull(slot)
                    && left.sharedInteger(slot) == null && right.sharedInteger(slot) == null);
            String generic = left.generic(slot);
            String source = generic.isEmpty() ? DexTypedMethod.type(type) : generic;
            // 分支指令自身不产生临时值. 额外汇合槽使用超出普通指令地址的独立编号.
            String name = "value" + (values.isEmpty() ? pc : ((long) pc + 1) * 65536 + slot);
            values.add(new Value(source, name, left.read(slot, type), right.read(slot, type)));
            slots.put(slot, type, name, generic);
        }
        return new DexMonitorChoice(first, second, List.copyOf(values));
    }
}
