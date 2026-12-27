package com.bingbaihanji.bdec.ir;

import java.util.HashMap;
import java.util.Map;

/** 汇总局部 SSA 和栈 SSA. 局部活跃性在 IR 构建结束时分析, 早于可选的语义优化. */
public final class SsaBuilder {

    /** 保留栈 PHI 的原始操作数和顺序, 通过独立元数据提供局部变量合流信息. */
    public SsaForm build(LinearIr ir) {
        var cfg = ir.controlFlowGraph();
        Map<Integer, Integer> versions = new HashMap<>();
        for (var v : ir.variables()) {
            versions.merge(v.slot(), v.version(), Math::max);
        }
        return new SsaForm(cfg, cfg.dominatorTree(), ir.instructions(), versions, ir.localPhis());
    }
}
