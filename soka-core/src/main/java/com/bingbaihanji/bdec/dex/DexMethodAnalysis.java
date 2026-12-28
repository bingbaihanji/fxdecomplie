package com.bingbaihanji.bdec.dex;

/** 一个方法的一次解码. 多种结构化尝试和最终校验只共享原始代码和只读指令图. */
final class DexMethodAnalysis {
    final DexCode code;
    private DexExceptionGraph graph;

    // 按需建图, 未通过签名及容量检查时不付出图解析成本.
    DexMethodAnalysis(DexCode code) {
        this.code = code;
    }

    // 整数路径可能使用多路跳转, 发射完毕后独立读取真实边界, 不把多路图传给二路结构化器.
    DexExceptionGraph publicationGraph() {
        return graph != null ? graph : DexExceptionGraph.readForPreview(code);
    }

    // 不跨方法缓存, 子方法及匿名回调始终使用独立的分析实例.
    DexExceptionGraph graph() {
        if (graph == null) {
            graph = DexExceptionGraph.read(code);
        }
        return graph;
    }
}
