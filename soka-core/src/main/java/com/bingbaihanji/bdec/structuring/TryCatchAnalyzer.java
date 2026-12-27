package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.bytecode.opcode.Opcode;
import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.ExceptionRange;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * try-catch 区域分析器.
 *
 * <p>从 CFG 的异常范围元数据和方法异常处理器表中检测 try-catch 区域.
 */
public final class TryCatchAnalyzer {

    /**
     * 分析控制流图,返回检测到的 try-catch 结构列表.
     * 提取处理器区域并对 try 块进行分组.
     *
     * @param graph 控制流图
     * @return 检测到的 TryCatchInfo 列表
     */
    public List<TryCatchInfo> analyze(ControlFlowGraph graph) {
        List<ExceptionRange> ranges = graph.exceptionRanges();
        if (ranges == null || ranges.isEmpty()) {
            return List.of();
        }

        List<TryCatchInfo> results = new ArrayList<>();

        for (ExceptionRange range : ranges) {
            // 查找 try 范围 [startPc, endPc) 内的所有基本块
            Set<BasicBlock> tryBlocks = findBlocksInRange(graph, range.startPc(), range.endPc());

            // 获取处理器块
            BasicBlock handler = range.handlerBlock();

            if (handler == null || tryBlocks.isEmpty()) {
                continue;
            }

            // 保护范围不包含无法抛异常的收尾指令(如 ireturn):javac 将
            // try { return 1; } 的 return 指令放在 endPc 处.若紧随其后的块
            // 是仅从 try 体可达的终止 return 块,应并入 try 体,否则 return
            // 会被剥离到 try 之外(或空 try 体被丢弃).
            extendTerminalReturnBlock(graph, range.endPc(), handler, tryBlocks);

            // 跳过自引用的异常范围——即处理器位于自身 try 范围内的情形.
            // 这是 synchronized 块 monitorexit 重试机制的 JVM 伪影
            //(例如 try [17,20) → handler 17).
            // 不过滤此项,LoopAnalyzer 会将自循环异常边误检测为 while(true) 循环,
            // 从而破坏 CFG 结构.
            if (tryBlocks.contains(handler)) {
                // 只抛异常的同步体可能与清理入口同属一个区间. 只去掉处理器自身及重试尾部.
                if (range.catchType() != null || handler.startOffset() <= range.startPc()
                        || handler.instructions().stream().noneMatch(i -> i.opcode() == Opcode.MONITOREXIT.code())) {
                    continue;
                }
                tryBlocks.removeIf(b -> b.startOffset() >= handler.startOffset());
                if (tryBlocks.isEmpty()) {
                    continue;
                }
            }

            // DEX 的重试范围可能不含 astore 入口, 而是由入口经 goto 回到释放块.
            if (range.catchType() == null && isMonitorRetry(graph, handler, tryBlocks)) {
                continue;
            }
            results.add(new TryCatchInfo(
                    tryBlocks,
                    handler,
                    range.catchType() != null ? range.catchType() : "java/lang/Throwable",
                    range.startPc(),
                    range.endPc()
            ));
        }

        return results;
    }

    // 只过滤处理器直接进入且仅执行解锁的自保护范围, 不移除业务 catch 或原始异常边.
    private static boolean isMonitorRetry(ControlFlowGraph graph, BasicBlock handler, Set<BasicBlock> blocks) {
        if (blocks.size() != 1 || graph.successorsOf(handler).stream().noneMatch(blocks::contains)) {
            return false;
        }
        var code = blocks.iterator().next().instructions();
        return code.size() == 2 && code.getFirst().mnemonic().startsWith("aload")
                && code.getLast().opcode() == Opcode.MONITOREXIT.code();
    }

    /** 将位于 endPc 处、仅从 try 体可达且以 return 结尾的收尾块并入 try 体. */
    private void extendTerminalReturnBlock(ControlFlowGraph graph, int endPc,
                                           BasicBlock handler, Set<BasicBlock> tryBlocks) {
        BasicBlock after = null;
        for (BasicBlock b : graph.blocks()) {
            if (b == graph.entryBlock() || b == graph.exitBlock()) {
                continue;
            }
            if (b.startOffset() == endPc) {
                after = b;
                break;
            }
        }
        if (after == null || after == handler || tryBlocks.contains(after)
                || after.instructions().isEmpty()) {
            return;
        }
        boolean endsWithReturn = after.instructions().stream().anyMatch(i -> {
            int op = i.opcode();
            return op >= com.bingbaihanji.bdec.bytecode.opcode.Opcode.IRETURN.code()
                    && op <= com.bingbaihanji.bdec.bytecode.opcode.Opcode.RETURN.code();
        });
        if (!endsWithReturn) {
            return;
        }
        for (var e : graph.incomingOf(after)) {
            if (e.kind() != com.bingbaihanji.bdec.cfg.EdgeKind.EXCEPTION
                    && !tryBlocks.contains(e.source())) {
                return; // 有 try 之外的前驱,属于共享后续代码
            }
        }
        tryBlocks.add(after);
    }

    /**
     * 查找与 [startPc, endPc) 重叠的所有基本块.
     * 某块可能起始于 try 范围之前,但仍包含范围内的指令——
     * 这些块也必须被包含以正确连接异常边.
     *
     * @param graph   控制流图
     * @param startPc try 范围起始字节码偏移
     * @param endPc   try 范围结束字节码偏移(不包含)
     * @return 与 try 范围重叠的基本块集合
     */
    private Set<BasicBlock> findBlocksInRange(ControlFlowGraph graph, int startPc, int endPc) {
        Set<BasicBlock> result = new LinkedHashSet<>();
        List<BasicBlock> orderedBlocks = graph.blocks().stream()
                .filter(b -> b != graph.entryBlock() && b != graph.exitBlock())
                .sorted(java.util.Comparator.comparingInt(BasicBlock::startOffset))
                .toList();
        for (int i = 0; i < orderedBlocks.size(); i++) {
            BasicBlock b = orderedBlocks.get(i);
            int blockStart = b.startOffset();
            // 计算块结束偏移:下一个块的起始偏移,回退到 endPc
            int blockEnd = (i + 1 < orderedBlocks.size())
                    ? orderedBlocks.get(i + 1).startOffset()
                    : Integer.MAX_VALUE;
            // 重叠条件:[blockStart, blockEnd) 与 [startPc, endPc) 有交集
            if (blockStart < endPc && blockEnd > startPc) {
                result.add(b);
            }
        }
        return result;
    }
}
