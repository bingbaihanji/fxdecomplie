package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;

/** 单个方法的区域合流规则. 分支, 回边及异常快照共享类型证据, 每个目标独立保留写入状态. */
record DexRegionJoins(DexCode code, DexTypedSsa ssa, DexTypedMethod method, DexLoopOutput output, String result) {
    // 变更范围与汇合位置不一定相同, 例如循环回边的目标为循环头.
    Join at(int start, int end, int pc, DexTypedRegisters before) {
        return new Join(start, end, pc, before, false);
    }

    // 前向块不含回边和处理器, 可以按目标处的实际到达定义剔除已退出路径的写入.
    Join forward(int start, int target, DexTypedRegisters before) {
        return reaching(start, target, target, before);
    }

    // 只统计确实到达入口的写入. 直接返回的异常臂即使占用宽值的尾槽也不污染回边.
    Join reaching(int start, int end, int pc, DexTypedRegisters before) {
        return new Join(start, end, pc, before, true);
    }

    /** 仅为本区间内重定义且在目标处活跃的槽分配 PHI, 每个前驱均须提供可赋值的值. */
    final class Join {
        final int pc;
        final DexTypedRegisters state;
        private final BitSet changes;
        private boolean ready;

        // 清除作用域内临时定义, 防止错误沿用执行前的寄存器或残缺宽值.
        private Join(int start, int end, int pc, DexTypedRegisters before, boolean filterUnreachable) {
            this.pc = pc;
            var live = ssa.liveness().snapshot(pc);
            state = before.copy();
            changes = ssa.overwritten(start, end);
            if (filterUnreachable) {
                // 活跃性按值的首槽记录. 已退出路径对尾槽的写入不能废弃出口仍可用的宽值.
                state.retainLive(live);
                changes.and(live);
                for (int slot = changes.nextSetBit(0); slot >= 0; slot = changes.nextSetBit(slot + 1)) {
                    if (!ssa.joins().definedSince(pc, slot, start)) {
                        changes.clear(slot);
                    }
                }
            }
            changes.stream().forEach(state::invalidate);
            changes.and(live);
            live.stream().forEach(slot -> ssa.joins().verifyLive(pc, slot));
        }

        // 无需更新活跃值时, 空分支无需额外的 else.
        boolean changed() {
            return !changes.isEmpty();
        }

        // 没有前驱写入的汇合点不允许作为后续区域的输入.
        boolean ready() {
            return ready;
        }

        // 先保存所有 RHS 再提交, 避免交叉 move 或共享旧定义被顺序赋值破坏.
        boolean transfer(DexTypedRegisters incoming) {
            return transfer(incoming, changes);
        }

        // 处理器快照已经在 try 入口完整初始化, 后续仅同步可能改变的活跃槽.
        void refresh(DexTypedRegisters incoming, BitSet dirty) {
            require(ready);
            if (changes.intersects(dirty)) {
                var update = (BitSet) changes.clone();
                update.and(dirty);
                transfer(incoming, update);
            }
        }

        private boolean transfer(DexTypedRegisters incoming, BitSet update) {
            var copies = new ArrayList<String>();
            var pendingWrites = new HashSet<String>();
            for (int slot = update.nextSetBit(0); slot >= 0; slot = update.nextSetBit(slot + 1)) {
                String actual = incoming.descriptor(slot);
                String type = ready ? state.descriptor(slot) : actual;
                if (!ready && actual.length() > 1) {
                    // 泛型循环不能只凭擦除结果声明 PHI, 避免把类型变量改写成 Object.
                    require(code.signature().isEmpty());
                    type = ssa.loopReference(pc, slot);
                }
                // 返回点的 PHI 由方法原型定型. 同一常量还可能用于数组下标, 不能按首条边认定为 int.
                boolean scalarReturn = (code.units()[pc] & 255) == 0x0f && (Short.toUnsignedInt(code.units()[pc]) >>> 8) == slot
                        && "ZBSC".contains(result);
                if (scalarReturn) {
                    type = result;
                }
                if (!ready && incoming.sharedInteger(slot) != null && !scalarReturn && ssa.booleanMerge(pc, slot)) {
                    type = "Z";
                }
                Integer bits = "ZBSC".contains(type) ? incoming.sharedInteger(slot) : null;
                // 共享零的 Object 只是占位类型. 只有 SSA 已由其他数组定义定型时才写入 null,
                // 不能把普通 Object 表达式或仍按整数使用的零强制转换成数组.
                boolean nullArray = type.startsWith("[") && incoming.isSharedNull(slot)
                        && actual.equals("Ljava/lang/Object;");
                require(nullArray || bits != null || ssa.acceptsType(actual, type));
                String javaType = method.localType(type);
                if (!ready) {
                    String name = output.declare(javaType);
                    state.put(slot, type, name);
                }
                String dest = state.read(slot, type);
                String value = nullArray ? "null" : bits == null ? incoming.read(slot, actual)
                        : DexTypedMethod.literal(type, bits);
                if (!dest.equals(value)) {
                    if (pendingWrites.contains(value)) {
                        String saved = output.freshName();
                        output.line(javaType + " " + saved + " = " + value + ";");
                        value = saved;
                    }
                    pendingWrites.add(dest);
                    copies.add(dest + " = " + value + ";");
                }
            }
            copies.forEach(output::line);
            ready = true;
            return !copies.isEmpty();
        }
    }
}
