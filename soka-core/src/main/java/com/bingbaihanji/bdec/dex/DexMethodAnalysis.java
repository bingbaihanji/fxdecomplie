package com.bingbaihanji.bdec.dex;

import java.lang.constant.MethodTypeDesc;

/** 一个方法的一次解码. 共享只读指令图, 预检得到的 SSA 只交给同一上下文的一次发射. */
final class DexMethodAnalysis {
    final DexCode code;
    private DexExceptionGraph graph;
    // 仅同步外壳预检会提前求解, 普通方法不保留已发射的 SSA.
    private PreparedSsa prepared;

    /** 只记录求解完成时的诊断阶段, 不持有预检调用方的可变进度. */
    private record PreparedSsa(String owner, MethodTypeDesc proto, DexWorkspace workspace,
                               DexTypedSsa ssa, DexDiagnostic.Reason stage) {}

    // 按需建图, 未通过签名及容量检查时不付出图解析成本.
    DexMethodAnalysis(DexCode code) {
        this.code = code;
    }

    // 锁槽检查只读定义表. 即使随后走整数路径或需要重新绑定泛型, 此处也必须完整求解.
    DexTypedSsa prepareTypedSsa(String owner, MethodTypeDesc proto, DexWorkspace workspace) {
        var progress = new DexDiagnostic.Progress();
        var ssa = new DexTypedSsa(this, owner, proto, workspace, null, null, progress);
        if (code.signature().isEmpty()) {
            prepared = new PreparedSsa(owner, proto, workspace, ssa, progress.stage);
        }
        return ssa;
    }

    // 发射会消耗 SSA 的合流预算, 因此预检结果只能移交一次, 上下文不符时也立即丢弃.
    DexTypedSsa typedSsa(String owner, MethodTypeDesc proto, DexWorkspace workspace,
                         DexGenericSignature signature, DexGenericBindings bindings, DexDiagnostic.Progress progress) {
        var ready = prepared;
        prepared = null;
        if (ready != null && signature == null && bindings == null && ready.workspace() == workspace
                && ready.owner().equals(owner) && ready.proto().equals(proto)) {
            progress.stage = ready.stage();
            return ready.ssa();
        }
        return new DexTypedSsa(this, owner, proto, workspace, signature, bindings, progress);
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
