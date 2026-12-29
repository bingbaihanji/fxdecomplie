package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexDiagnostic.Reason;
import com.bingbaihanji.bdec.dex.DexFrontend.Preview;

import java.util.List;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 方法级结构化调度. 选择只读分析结果对应的发射器, 不在指令解码器中串联区域特例. */
record DexControlFlow(DexCode code, DexTypedSsa ssa, DexTypedHeader header, DexTypedMethod method) {
    /** 一次遍历区分前向分支, 回边及处理器内的回边. 目标为零也是有效的循环头. */
    private record Shape(boolean conditional, int lastBackTarget, int last) {
        static Shape inspect(DexExceptionGraph graph) {
            boolean conditional = false;
            int back = -1;
            for (var node : graph.nodes()) {
                conditional |= node.next().size() == 2;
                for (int next : node.next()) {
                    if (next <= node.pc()) {
                        back = Math.max(back, next);
                    }
                }
            }
            return new Shape(conditional, back, graph.nodes().getLast().pc());
        }
    }

    // 构造调用由发射器单独消费. 从正文入口起复用区域规则, 不能回退到普通方法入口.
    Preview constructor(DexTypedRegisters slots, int start, Preview prelude) {
        require(ssa.dispatch() == null);
        if (!code.handlers().isEmpty()) {
            return new DexTypedTry(code, header.result(), method, prelude.source(), ssa)
                    .emitConstructor(slots, start, prelude);
        }
        if (!Shape.inspect(ssa.graph()).conditional()) {
            return method.linear(header, start, true);
        }
        return new DexLoopRegions(code, ssa, method, header.result(), prelude.source(), header.reserved())
                .emitConstructor(slots, start, prelude);
    }

    // 初始化器由专门的赋值验证器把关, 不得绕过构造调用或进入普通方法的回退链.
    Preview emit(DexTypedRegisters slots, DexWorkspace workspace, DexDiagnostic.Progress progress) {
        // 一个显式 case 也可能只有两个后继, 不能交给普通条件或循环结构化器.
        if (ssa.dispatch() != null) {
            progress.stage = Reason.BRANCH;
            return new DexSwitchRegion(code, ssa, method, header).emit(slots);
        }
        var shape = Shape.inspect(ssa.graph());
        if (!code.handlers().isEmpty()) {
            progress.stage = Reason.EXCEPTION_FLOW;
            return protectedBody(slots, shape);
        }
        boolean cyclic = shape.lastBackTarget >= 0;
        var words = code.units();
        progress.stage = cyclic ? Reason.LOOP : Reason.BRANCH;
        if (shape.last == words.length - 1 && (words[shape.last] & 255) == 0x27) {
            var loops = cyclic ? DexNaturalLoops.analyze(ssa.graph()) : List.<DexNaturalLoops.Loop>of();
            return regions().emit(slots, loops);
        }
        if (cyclic) {
            return new DexCountedLoop(code, ssa, method, header.result(), header.source()).emit(slots, header.reserved());
        }
        if (!shape.conditional) {
            progress.stage = Reason.STRAIGHT_LINE;
            return method.linear(header, 0, false);
        }
        if (DexPureChoice.supports(words, ssa.graph())) {
            return DexPureChoice.emit(code, slots, header.result(), header.source(), ssa, workspace);
        }
        return forward(slots, progress);
    }

    // 先尝试可读的树与自然合流区间, 最后保留显式前向跳转. 每次从相同的入口快照开始.
    private Preview forward(DexTypedRegisters slots, DexDiagnostic.Progress progress) {
        try {
            return new DexBranchTree(code, ssa.graph(), method, header.result(), header.source()).emit(slots.copy());
        } catch (IllegalArgumentException unsupportedTree) {
            require(header.signature() == null);
        }
        try {
            return regions().emit(slots.copy(), List.of());
        } catch (IllegalArgumentException unsupportedRegion) {
            progress.stage = Reason.FORWARD_REGION;
            return new DexForwardRegions(code, ssa, method, header).emit(slots);
        }
    }

    // 先按保护区和回边分类, 再校验具体的释放路径或异常前缀.
    private Preview protectedBody(DexTypedRegisters slots, Shape shape) {
        if (shape.lastBackTarget < 0) {
            return new DexTypedTry(code, header.result(), method, header.source(), ssa).emit(slots);
        }
        var first = code.handlers().getFirst();
        if (first.type() == null && header.result().equals("V")) {
            return code.handlers().size() == 1 ? regions().emitMonitorLoop(slots)
                    : regions().emitMonitor(slots, DexMonitorFinally.analyze(code, ssa));
        }
        if (shape.lastBackTarget >= first.target()) {
            return regions().emitPrefix(slots, DexTryPrefix.analyze(code, ssa));
        }
        if (DexRetryLoop.matches(code, ssa.graph(), shape.lastBackTarget)) {
            var plan = DexRetryLoop.analyze(code, ssa.graph(), shape.lastBackTarget);
            return regions().emitRetry(slots, plan);
        }
        return regions().emitGuarded(slots, DexLoopCatch.analyze(code, ssa.graph()));
    }

    // 发射器持有可变输出和合流状态, 不在不同结构化尝试之间复用.
    private DexLoopRegions regions() {
        return new DexLoopRegions(code, ssa, method, header.result(), header.source(), header.reserved());
    }
}
