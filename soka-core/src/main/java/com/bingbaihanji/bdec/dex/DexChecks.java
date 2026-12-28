package com.bingbaihanji.bdec.dex;

/** 解析, 分析和发布共用的拒绝约定. 下层无需依赖特定的控制流还原方案. */
final class DexChecks {
    private DexChecks() {
        throw new AssertionError();
    }

    // 证据不充分时中止当前方案, 由入口决定回退并记录失败阶段.
    static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException();
        }
    }
}
