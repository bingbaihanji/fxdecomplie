package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;

/** 单个方法的区域合流规则. 分支, 回边及异常快照共享类型证据, 每个目标独立保留写入状态. */
record DexRegionJoins(DexCode code, DexTypedSsa ssa, DexTypedMethod method, DexLoopOutput output, String result) {
    // 变更范围与汇合位置不一定相同, 例如循环回边的目标为循环头.
    Join at(int start, int end, int pc, DexTypedRegisters before) {
        return new Join(start, end, pc, before);
    }

    /** 仅为本区间内重定义且在目标处活跃的槽分配 PHI, 每个前驱均须提供可赋值的值. */
    final class Join {
        final int pc;
        final DexTypedRegisters state;
        private final BitSet changes;
        private boolean ready;

        // 清除作用域内临时定义, 防止错误沿用执行前的寄存器或残缺宽值.
        private Join(int start, int end, int pc, DexTypedRegisters before) {
            this.pc = pc;
            state = before.copy();
            changes = ssa.overwritten(start, end);
            changes.stream().forEach(state::invalidate);
            changes.and(ssa.loopInputs().get(pc));
            ssa.loopInputs().get(pc).stream().forEach(slot -> ssa.verifyLive(pc, slot));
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
            var copies = new ArrayList<String>();
            var pendingWrites = new HashSet<String>();
            for (int slot = changes.nextSetBit(0); slot >= 0; slot = changes.nextSetBit(slot + 1)) {
                String actual = incoming.descriptor(slot);
                String type = ready ? state.descriptor(slot) : actual;
                if (!ready && actual.length() > 1) {
                    // 泛型循环不能只凭擦除结果声明 PHI, 避免把类型变量改写成 Object.
                    require(code.signature().isEmpty());
                    type = ssa.loopReference(pc, slot);
                }
                // 返回点的 PHI 由方法原型定型. 同一 const/4 还可能用于数组下标, 不能按首条边认定为 int.
                boolean scalarReturn = (code.units()[pc] & 255) == 0x0f && (Short.toUnsignedInt(code.units()[pc]) >>> 8) == slot
                        && "ZBSC".contains(result);
                if (scalarReturn) {
                    type = result;
                }
                Integer bits = scalarReturn ? incoming.sharedInteger(slot) : null;
                require(bits != null || ssa.acceptsType(actual, type));
                String javaType = method.localType(type);
                if (!ready) {
                    String name = output.declare(javaType);
                    state.put(slot, type, name);
                }
                String dest = state.read(slot, type);
                String value = bits == null ? incoming.read(slot, actual) : DexTypedMethod.literal(type, bits);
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
