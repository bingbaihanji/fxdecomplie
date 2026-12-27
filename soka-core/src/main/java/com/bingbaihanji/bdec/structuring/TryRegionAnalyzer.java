package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.LinearIr;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * try 区域统一分析器.
 *
 * <p>集中计算异常处理器区域、处理器指令、catch 变量、finally 形态判定
 * 以及 finally 正常退出路径副本,供 {@link TryTranslator}、
 * {@link BlockReducer} 与 {@link SynchronizedTranslator} 共用,
 * 避免各翻译器各自重复判断处理器边界与 finally 特征.</p>
 *
 * <p>所有方法均为无状态纯分析,不修改 IR/CFG.</p>
 */
public final class TryRegionAnalyzer {

    private TryRegionAnalyzer() {}

    /**
     * 判断处理器类型是否为 catch-all(javac 的 finally/资源清理处理器).
     *
     * @param info try-catch 信息
     * @return 若捕获类型为 null 或 java/lang/Throwable 返回 {@code true}
     */
    static boolean isCatchAll(TryCatchInfo info) {
        return info.catchType() == null || "java/lang/Throwable".equals(info.catchType());
    }

    /**
     * 收集异常处理器体内所有基本块:从 handler 入口沿非异常边可达,
     * 且所有非异常前驱仍在处理器区域内(排除与 try 正常路径汇合的 follow 块).
     *
     * @param info try-catch 信息
     * @param ir   线性 IR
     * @return 处理器区域基本块集合(按可达遍历顺序)
     */
    public static Set<BasicBlock> handlerRegion(TryCatchInfo info, LinearIr ir) {
        ControlFlowGraph cfg = ir.controlFlowGraph();
        BasicBlock start = info.handlerBlock();
        Set<BasicBlock> region = new LinkedHashSet<>();
        if (start == null) {
            return region;
        }
        Deque<BasicBlock> queue = new ArrayDeque<>();
        region.add(start);
        queue.add(start);
        while (!queue.isEmpty()) {
            BasicBlock cur = queue.poll();
            for (var e : cfg.outgoingOf(cur)) {
                // 处理器内部受保护代码(如 close())抛出的异常会转到同属该
                // 处理器的子处理器(addSuppressed)再汇回重抛块,故异常边也纳入
                // 可达性;外层 try 的 catch 处理器会因存在区域外前驱在下方剔除.
                BasicBlock t = e.target();
                if (t == cfg.exitBlock() || !region.add(t)) {
                    continue;
                }
                queue.add(t);
            }
        }
        // 迭代剔除带有区域外前驱(含异常边)的块(汇合点/后续代码)
        boolean changed = true;
        while (changed) {
            changed = false;
            for (var it = region.iterator(); it.hasNext(); ) {
                BasicBlock b = it.next();
                if (b == start) {
                    continue;
                }
                for (var pe : cfg.incomingOf(b)) {
                    if (!region.contains(pe.source())) {
                        it.remove();
                        changed = true;
                        break;
                    }
                }
            }
        }
        return region;
    }

    /**
     * 收集处理器的所有 IR 指令(整个 handler 区域,含分支块,按字节码偏移排序).
     *
     * @param info try-catch 信息
     * @param ir   线性 IR
     * @return 处理器区域指令列表
     */
    public static List<IrInstruction> handlerInstructions(TryCatchInfo info, LinearIr ir) {
        Set<BasicBlock> region = handlerRegion(info, ir);
        List<BasicBlock> ordered = new ArrayList<>(region);
        ordered.sort(java.util.Comparator.comparingInt(BasicBlock::startOffset));
        List<IrInstruction> result = new ArrayList<>();
        for (BasicBlock b : ordered) {
            result.addAll(ir.instructionsOf(b));
        }
        return result;
    }

    /**
     * 查找处理器入口 STORE 的异常变量(源操作数为 slot&lt;0 的合成异常槽).
     *
     * @param handlerInsns 处理器指令列表
     * @return 异常变量,未找到返回 {@code null}
     */
    static Variable findCatchVar(List<IrInstruction> handlerInsns) {
        for (IrInstruction insn : handlerInsns) {
            if (insn.opcode() == IrOpcode.STORE && insn.operands().size() >= 2
                    && insn.operands().get(0) instanceof Variable dst
                    && insn.operands().get(1) instanceof Variable src
                    && src.slot() < 0) {
                return dst;
            }
        }
        return null;
    }

    /**
     * 处理器是否在清理后重抛入口捕获的异常(合成 finally/catch-all 形态).
     *
     * @param handlerInsns 处理器指令列表
     * @return 若存在重抛入口异常变量的 THROW 返回 {@code true}
     */
    static boolean handlerRethrowsCatchVar(List<IrInstruction> handlerInsns) {
        Variable catchVar = findCatchVar(handlerInsns);
        if (catchVar == null) {
            return false;
        }
        for (IrInstruction insn : handlerInsns) {
            if (insn.opcode() == IrOpcode.THROW && !insn.operands().isEmpty()
                    && isThrowOfVar(insn.operands().getFirst(), catchVar)) {
                return true;
            }
        }
        return false;
    }

    /**
     * THROW 操作数是否为指定变量(直接 Variable 或经 LOAD 指令).
     *
     * @param op  THROW 的操作数
     * @param var 目标变量(按 slot+version 匹配)
     * @return 若匹配返回 {@code true}
     */
    static boolean isThrowOfVar(Value op, Variable var) {
        if (op instanceof Variable v) {
            return v.slot() == var.slot() && v.version() == var.version();
        }
        if (op instanceof com.bingbaihanji.bdec.ir.InstructionRef ref
                && ref.instruction().opcode() == IrOpcode.LOAD
                && !ref.instruction().operands().isEmpty()
                && ref.instruction().operands().getFirst() instanceof Variable lv) {
            return lv.slot() == var.slot() && lv.version() == var.version();
        }
        return false;
    }

    /**
     * 查找处理器入口的异常变量名(LVT 名称),缺失或为合成名时回退 {@code e}.
     *
     * @param handlerInsns 处理器指令列表
     * @return catch 变量名
     */
    static String resolveCatchVarName(List<IrInstruction> handlerInsns) {
        Variable fallbackVar = null;
        for (IrInstruction insn : handlerInsns) {
            if (insn.opcode() == IrOpcode.STORE && insn.operands().size() >= 2
                    && insn.operands().get(0) instanceof Variable target
                    && insn.operands().get(1) instanceof Variable src
                    && src.slot() < 0) {
                String name = target.name();
                if (name != null && !name.startsWith("var")) {
                    return name;
                }
                if (fallbackVar == null) {
                    fallbackVar = target;
                }
            }
        }
        // 无调试表时若处理器引用了入口变量, 声明必须与 IR 中的实际引用同名.
        if (fallbackVar != null) {
            for (var insn : handlerInsns) {
                if (insn.opcode() != IrOpcode.STORE && insn.operands().contains(fallbackVar)) {
                    return fallbackVar.name();
                }
            }
        }
        // 无 LVT 时按异常变量槽位区分嵌套 catch(外层槽位1→e,
        // 内层槽位≥2→e{slot}),避免多层嵌套 catch 同名冲突.
        if (fallbackVar != null && fallbackVar.slot() > 1) {
            return "e" + fallbackVar.slot();
        }
        return "e";
    }

    /**
     * 判断处理器是否为 finally 形态:
     * catch-all + 重抛入口捕获的异常变量 + 未创建新异常对象.
     *
     * @param info         try-catch 信息
     * @param handlerInsns 已收集的处理器指令(避免重复计算区域)
     * @return 若为 finally 处理器返回 {@code true}
     */
    static boolean isFinallyHandler(TryCatchInfo info, List<IrInstruction> handlerInsns) {
        return isCatchAll(info) && !handlerInsns.isEmpty()
                && handlerRethrowsCatchVar(handlerInsns)
                && !StatementUtils.containsNewInstruction(handlerInsns);
    }

    /**
     * 收集 finally 正常退出路径上应并入 try 体的块:
     * finally 副本块与尾部 return 块,遇到后续代码/返回块边界停止.
     *
     * <p>旧实现要求退出块的全部非异常前驱都在已接受区域内,遇到循环副本
     * (cleanup 循环的回边)时前驱尚未加入区域,导致循环头被跳过、整个
     * cleanup 副本泄漏到 try 之外.现改为从 try 区域正常出口按“副本块”
     * 逐块推进:只有操作码序列与 handler 区 finally 体匹配的块才继续向内
     * 传播,循环/RETURN 终止块同样受支持.</p>
     *
     * @param info try-catch 信息
     * @param ir   线性 IR
     * @return 应拉入 try 体的退出块集合(按遍历顺序)
     */
    static Set<BasicBlock> finallyExitBlocks(TryCatchInfo info, LinearIr ir) {
        ControlFlowGraph graph = ir.controlFlowGraph();
        Set<BasicBlock> tryRegion = new HashSet<>(info.tryBlocks());
        Set<BasicBlock> handlerRegion = handlerRegion(info, ir);
        Set<List<IrOpcode>> patterns = handlerFinallyPatterns(info, ir);
        Set<BasicBlock> pullIn = new LinkedHashSet<>();
        Deque<BasicBlock> queue = new ArrayDeque<>();
        Set<BasicBlock> visited = new HashSet<>(tryRegion);
        visited.addAll(handlerRegion);
        // 从 try 区域的正常出口开始,沿正常控制流追踪 finally 副本.
        for (BasicBlock b : tryRegion) {
            for (var e : graph.outgoingOf(b)) {
                if (e.kind() == EdgeKind.EXCEPTION) {
                    continue;
                }
                BasicBlock t = e.target();
                if (t == graph.exitBlock() || !visited.add(t)) {
                    continue;
                }
                queue.add(t);
            }
        }
        while (!queue.isEmpty()) {
            BasicBlock b = queue.poll();
            boolean hasReturn = false;
            for (IrInstruction insn : ir.instructionsOf(b)) {
                if (insn.opcode() == IrOpcode.RETURN) {
                    hasReturn = true;
                    break;
                }
            }
            if (hasReturn) {
                if (isTailReturn(b, ir, info.tryBlocks())) {
                    pullIn.add(b);
                }
                continue; // 返回块及其后不再拉入 try 体
            }
            if (patterns.isEmpty() || !isFinallyCopyBlock(b, patterns, ir)) {
                continue; // 非 finally 副本的后续代码——停止追踪
            }
            pullIn.add(b);
            for (var e : graph.outgoingOf(b)) {
                if (e.kind() == EdgeKind.EXCEPTION) {
                    continue;
                }
                BasicBlock t = e.target();
                if (t == graph.exitBlock() || !visited.add(t)) {
                    continue;
                }
                queue.add(t);
            }
        }
        return pullIn;
    }

    /**
     * 收集 finally 正常退出路径副本所覆盖的指令字节码偏移区间,
     * 供 try 体 AST 精确剥离重复 finally 语句(含循环副本、临时数组等).
     *
     * <p>覆盖两类副本块:</p>
     * <ol>
     *   <li>{@code exitBlocks} 中与 handler finally 操作码序列匹配的块;</li>
     *   <li>被 {@code TryCatchAnalyzer.extendTerminalReturnBlock} 并入
     *       {@code tryBlocks} 的尾部返回块中,除尾部 return 之外的前缀副本.</li>
     * </ol>
     *
     * @param info       try-catch 信息
     * @param exitBlocks finally 正常退出块集合(可为空)
     * @param ir         线性 IR
     * @return 需要从 try 体删除的偏移区间 [start, end](含端点)
     */
    static List<int[]> finallyCopyRanges(TryCatchInfo info, Set<BasicBlock> exitBlocks,
                                         LinearIr ir) {
        Set<List<IrOpcode>> patterns = handlerFinallyPatterns(info, ir);
        if (patterns.isEmpty()) {
            return List.of();
        }
        Set<BasicBlock> copyBlocks = new LinkedHashSet<>();
        for (BasicBlock b : exitBlocks) {
            if (isFinallyCopyBlock(b, patterns, ir)) {
                copyBlocks.add(b);
            }
        }
        for (BasicBlock b : info.tryBlocks()) {
            if (!exitBlocks.contains(b) && containsReturn(b, ir)
                    && isTailReturn(b, ir, info.tryBlocks())
                    && isFinallyCopyBlock(b, patterns, ir)) {
                copyBlocks.add(b);
            }
        }
        List<int[]> ranges = new ArrayList<>();
        for (BasicBlock b : copyBlocks) {
            List<IrInstruction> insns = ir.instructionsOf(b);
            int end = insns.size();
            if (end > 0 && insns.get(end - 1).opcode() == IrOpcode.RETURN) {
                end--;
                if (end > 0 && insns.get(end - 1).opcode() == IrOpcode.LOAD) {
                    end--;
                }
            }
            if (end <= 0) {
                continue;
            }
            int start = insns.get(0).sourceOffset();
            int last = insns.get(end - 1).sourceOffset();
            if (start < 0) {
                start = b.startOffset();
            }
            if (last < 0) {
                last = b.endOffset();
            }
            if (start > last) {
                int tmp = start;
                start = last;
                last = tmp;
            }
            ranges.add(new int[]{start, last});
        }
        return ranges;
    }

    private static boolean containsReturn(BasicBlock block, LinearIr ir) {
        for (IrInstruction insn : ir.instructionsOf(block)) {
            if (insn.opcode() == IrOpcode.RETURN) {
                return true;
            }
        }
        return false;
    }

    /**
     * 收集 handler 可达块的 finally 体操作码序列(finally 副本识别用).
     *
     * <p>javac 将 finally 体复制两份:一份在正常退出路径,一份在异常处理器中.
     * 两者操作码序列相同(仅字节码偏移/临时变量不同).处理器块常把 finally 体
     * 与异常变量保存/合成重抛合并为单个块(如
     * {@code astore ex; ...finally体...; aload ex; athrow}),
     * 此处剥离合成 catchVar STORE 与末尾 LOAD catchVar + THROW 后再比较,
     * 使正常路径上的 finally 副本块(可能附带 return 尾部)能够匹配.</p>
     */
    static Set<List<IrOpcode>> handlerFinallyPatterns(TryCatchInfo info, LinearIr ir) {
        Set<List<IrOpcode>> patterns = new LinkedHashSet<>();
        List<IrInstruction> handlerInsns = handlerInstructions(info, ir);
        Variable catchVar = findCatchVar(handlerInsns);
        Set<BasicBlock> region = handlerRegion(info, ir);
        List<BasicBlock> ordered = new ArrayList<>(region);
        ordered.sort(java.util.Comparator.comparingInt(BasicBlock::startOffset));
        for (BasicBlock b : ordered) {
            List<IrInstruction> filtered = new ArrayList<>();
            for (IrInstruction insn : ir.instructionsOf(b)) {
                if (catchVar != null && insn.opcode() == IrOpcode.STORE
                        && storesTo(insn, catchVar)) {
                    continue;
                }
                filtered.add(insn);
            }
            // 剥离末尾合成重抛: LOAD catchVar; THROW
            if (!filtered.isEmpty() && catchVar != null) {
                IrInstruction last = filtered.getLast();
                if (last.opcode() == IrOpcode.THROW && !last.operands().isEmpty()
                        && isThrowOfVar(last.operands().getFirst(), catchVar)) {
                    filtered.removeLast();
                    if (!filtered.isEmpty() && isLoadOfVar(filtered.getLast(), catchVar)) {
                        filtered.removeLast();
                    }
                }
            }
            if (filtered.isEmpty()) {
                continue;
            }
            List<IrOpcode> ops = new ArrayList<>(filtered.size());
            for (IrInstruction insn : filtered) {
                ops.add(insn.opcode());
            }
            patterns.add(ops);
        }
        return patterns;
    }

    private static boolean isLoadOfVar(IrInstruction insn, Variable var) {
        return insn.opcode() == IrOpcode.LOAD && !insn.operands().isEmpty()
                && insn.operands().getFirst() instanceof Variable lv
                && lv.slot() == var.slot() && lv.version() == var.version();
    }

    /**
     * 块是否为 finally 副本:其指令操作码序列(去掉尾部 return 的 LOAD/RETURN 后)
     * 是某 handler 块 finally 体序列的连续子序列.
     */
    static boolean isFinallyCopyBlock(BasicBlock b, Set<List<IrOpcode>> patterns,
                                      LinearIr ir) {
        List<IrInstruction> insns = ir.instructionsOf(b);
        if (insns.isEmpty()) {
            return false;
        }
        int end = insns.size();
        if (insns.get(end - 1).opcode() == IrOpcode.RETURN) {
            end--;
            if (end > 0 && insns.get(end - 1).opcode() == IrOpcode.LOAD) {
                end--;
            }
        }
        if (end <= 0) {
            return false;
        }
        List<IrOpcode> ops = new ArrayList<>(end);
        for (int i = 0; i < end; i++) {
            ops.add(insns.get(i).opcode());
        }
        for (List<IrOpcode> hp : patterns) {
            if (isContiguousSubsequence(ops, hp)) {
                return true;
            }
        }
        return false;
    }

    /** needle 是否为 haystack 的连续子序列. */
    private static boolean isContiguousSubsequence(List<IrOpcode> needle, List<IrOpcode> haystack) {
        if (needle.size() > haystack.size()) {
            return false;
        }
        outer:
        for (int i = 0; i + needle.size() <= haystack.size(); i++) {
            for (int j = 0; j < needle.size(); j++) {
                if (needle.get(j) != haystack.get(i + j)) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    /**
     * 判断退出块是否为尾部返回(tail return):RETURN 的值是 try 区内
     * STORE 的临时变量.
     *
     * <p>{@code try { return X; } finally {...}} 中,X 在 try 区被求值并存入
     * 临时变量,退出块的 RETURN 直接返回该临时变量(应保留在 try 体内,
     * 使 X 在 finally 之前求值).而 {@code try {...} finally {...} return X;}
     * 中,return X 的值在退出块计算(字段加载/表达式),属 try 之后的代码,
     * 不应拉入 try 体.</p>
     */
    private static boolean isTailReturn(BasicBlock block, LinearIr ir, Set<BasicBlock> tryRegion) {
        for (IrInstruction insn : ir.instructionsOf(block)) {
            if (insn.opcode() != IrOpcode.RETURN) {
                continue;
            }
            if (insn.operands().isEmpty()) {
                return false; // void return,非 tail return
            }
            Value v = insn.operands().get(0);
            if (!(v instanceof Variable var)) {
                return false; // 返回计算值(字段加载/表达式),非 try 区临时变量
            }
            // 该变量是否在 try 区内被 STORE(即 return 值在 try 区准备)
            for (BasicBlock rb : tryRegion) {
                for (IrInstruction ri : ir.instructionsOf(rb)) {
                    if (ri.opcode() == IrOpcode.STORE && storesTo(ri, var)) {
                        return true;
                    }
                }
            }
            return false;
        }
        return false; // 块内无 RETURN
    }

    /** STORE 指令的目标变量是否为 var(按 slot+version 匹配). */
    private static boolean storesTo(IrInstruction insn, Variable var) {
        if (insn.opcode() != IrOpcode.STORE || insn.operands().isEmpty()) {
            return false;
        }
        Value target = insn.operands().get(0);
        return target instanceof Variable sv
                && sv.slot() == var.slot() && sv.version() == var.version();
    }
}
