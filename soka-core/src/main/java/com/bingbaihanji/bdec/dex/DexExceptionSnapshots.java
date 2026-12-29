package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexRegionJoins.Join;

import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 各捕获臂的独立入口变量. 只有单入口前向保护区才能在一次拓扑遍历内消除冗余副本. */
record DexExceptionSnapshots(List<Join> arms, Map<Integer, BitSet> updates) {
    DexExceptionSnapshots {
        arms = List.copyOf(arms);
        updates = Map.copyOf(updates);
    }

    // 进入保护区时已完整保存. 合流时取各前驱写集的并集, 可能抛出的指令只在成功边记录新定义.
    static DexExceptionSnapshots forward(List<Join> arms, DexTypedSsa ssa, DexCode.Handler region) {
        var pending = new HashMap<Integer, BitSet>();
        var updates = new HashMap<Integer, BitSet>();
        pending.put(region.start(), new BitSet());
        for (var node : ssa.graph().nodes()) {
            int pc = node.pc();
            if (pc < region.start() || pc >= region.end()) {
                continue;
            }
            var dirty = pending.remove(pc);
            require(dirty != null);
            if (!node.handlers().isEmpty()) {
                updates.put(pc, dirty);
                dirty = new BitSet();
            }
            ssa.recordWrite(pc, dirty);
            for (int next : node.next()) {
                require(next > pc && next <= region.end());
                pending.computeIfAbsent(next, ignored -> new BitSet()).or(dirty);
            }
        }
        require(!updates.isEmpty());
        return new DexExceptionSnapshots(arms, updates);
    }

    // 包围整个循环的 try 仍逐点完整保存, 不能假定上一轮执行了相同的路径.
    void before(int pc, DexTypedRegisters state) {
        if (updates.isEmpty()) {
            arms.forEach(arm -> arm.transfer(state));
        } else {
            var dirty = updates.get(pc);
            require(dirty != null);
            arms.forEach(arm -> arm.refresh(state, dirty));
        }
    }
}
