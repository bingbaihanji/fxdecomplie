package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.LinearIr;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.semantic.SemanticTag;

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

    // DEX 转换器在可能抛异常的指令之间插入保存槽复制. 只扩展由保护区独占的无异常直线块.
    static TryCatchInfo includeLocalCopies(TryCatchInfo info, LinearIr ir) {
        var graph = ir.controlFlowGraph();
        Set<BasicBlock> region = new LinkedHashSet<>(info.tryBlocks());
        // 对同一处理器之间的局部搬运和条件跳转求闭包. 仅从已受保护的前驱进入,
        // 不把其他处理器或可能抛异常的未保护指令搬进 try.
        if (!isCatchAll(info) && region.size() > 1) {
            var gaps = new ArrayDeque<>(region);
            while (!gaps.isEmpty()) {
                var block = gaps.remove();
                for (var edge : graph.outgoingOf(block)) {
                    var next = edge.target();
                    if (edge.kind() == EdgeKind.EXCEPTION || next == graph.exitBlock() || region.contains(next)
                            || next.startOffset() < info.startPc() || next.endOffset() >= info.endPc()
                            || graph.incomingOf(next).stream().anyMatch(e -> e.kind() == EdgeKind.EXCEPTION
                            || !region.contains(e.source()))) {
                        continue;
                    }
                    if (next.instructions().stream().allMatch(i -> safeGap(i.opcode()))) {
                        region.add(next);
                        gaps.add(next);
                    }
                }
            }
        }
        var pending = new ArrayDeque<>(region);
        while (!pending.isEmpty()) {
            for (var edge : graph.outgoingOf(pending.remove())) {
                var next = edge.target();
                if (edge.kind() == EdgeKind.EXCEPTION || region.contains(next) || next == graph.exitBlock()
                        || next == info.handlerBlock() || graph.outgoingOf(next).size() != 1) {
                    continue;
                }
                // 只补保护区之间的空隙和共享清理调用前的保存槽, 不跨过正常的 try 后续代码.
                var follow = graph.outgoingOf(next).getFirst().target();
                // 正常路径与 catch 分别复制寄存器再回到同一循环头. 正常副本不能移到 catch 之后.
                boolean latchCopy = !isCatchAll(info) && follow.startOffset() < info.startPc()
                        && graph.incomingOf(follow).stream().anyMatch(e -> graph.incomingOf(e.source()).stream()
                        .anyMatch(in -> in.kind() == EdgeKind.EXCEPTION && info.tryBlocks().contains(in.source())))
                        && next.instructions().size() == 3 && next.firstInstruction().mnemonic().startsWith("aload")
                        && next.instructions().get(1).mnemonic().startsWith("astore")
                        && next.lastInstruction().mnemonic().startsWith("goto");
                if (!latchCopy && (!isCopyBlock(next)
                        || !info.tryBlocks().contains(follow) && !isSharedJump(follow, ir))) {
                    continue;
                }
                // 循环头可能另有一个纯 goto 回边, 其来源也必须在保护区内.
                if (graph.incomingOf(next).stream().allMatch(e -> e.kind() != EdgeKind.EXCEPTION
                        && (region.contains(e.source()) || isProtectedBackEdge(e.source(), next, graph, region)))) {
                    region.add(next);
                    pending.add(next);
                }
            }
        }
        return new TryCatchInfo(region, info.handlerBlock(), info.catchType(), info.startPc(), info.endPc());
    }

    // 限制入口为单一异常保存和可选跳转, 不吞掉其他处理器中的业务指令.
    private static boolean isHandlerStub(BasicBlock block, ControlFlowGraph graph, String type) {
        var code = block.instructions();
        return !code.isEmpty() && code.getFirst().mnemonic().startsWith("astore")
                && (code.size() == 1 || code.size() == 2 && code.getLast().mnemonic().startsWith("goto"))
                && !graph.incomingOf(block).isEmpty()
                && graph.incomingOf(block).stream().allMatch(e -> e.kind() == EdgeKind.EXCEPTION
                        && type.equals(e.catchType()));
    }

    // 常量, 寄存器读写和条件比较不会引入新的受保护异常.
    private static boolean safeGap(int op) {
        return op <= 17 || op >= 21 && op <= 45 || op >= 54 && op <= 78 || op >= 133 && op <= 167
                || op == 198 || op == 199 || op == 200;
    }

    // 只允许局部引用的装载和存储, 不把数组访问、调用、类型转换等移入保护区.
    private static boolean isCopyBlock(BasicBlock block) {
        var code = block.instructions();
        if (code.isEmpty() || code.size() % 2 != 0) {
            return false;
        }
        for (int i = 0; i < code.size(); i += 2) {
            if (!code.get(i).mnemonic().startsWith("aload") || !code.get(i + 1).mnemonic().startsWith("astore")) {
                return false;
            }
        }
        return true;
    }

    // 独立跳转块不能引入保护区外的入口.
    private static boolean isProtectedBackEdge(BasicBlock from, BasicBlock to, ControlFlowGraph graph,
                                                Set<BasicBlock> region) {
        return from.startOffset() > to.startOffset() && from.instructions().size() == 1
                && graph.outgoingOf(from).stream().anyMatch(e -> e.kind() == EdgeKind.GOTO)
                && !graph.incomingOf(from).isEmpty()
                && graph.incomingOf(from).stream().allMatch(e -> e.kind() != EdgeKind.EXCEPTION
                        && region.contains(e.source()));
    }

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
                        // DEX 同类型 catch 的多个 astore/goto 入口可共享唯一的终止体.
                        // 仅接受异常入口的跳板, 普通路径汇入的块仍属于 try 之后.
                        if (!isCatchAll(info) && !b.instructions().isEmpty()
                                && (b.instructions().getLast().mnemonic().endsWith("return")
                                || b.instructions().getLast().mnemonic().equals("athrow"))
                                && cfg.incomingOf(b).stream().anyMatch(e -> e.source() == start)
                                && cfg.incomingOf(b).stream().allMatch(e -> e.kind() != EdgeKind.EXCEPTION
                                && isHandlerStub(e.source(), cfg, info.catchType()))) {
                            continue;
                        }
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
                // STORE 右侧同样可能是捕获参数, 不能把入口定义本身算作读取.
                if (insn.opcode() == IrOpcode.STORE ? insn.operands().getLast().equals(fallbackVar)
                        : insn.operands().contains(fallbackVar)) {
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

    // javac 资源处理器必须重抛主异常, 并把 close 的次异常精确添加到该主异常.
    static String suppressedResource(TryCatchInfo info, LinearIr ir, List<IrInstruction> handler) {
        if (!"java/lang/Throwable".equals(info.catchType())) {
            return null;
        }
        var primary = findCatchVar(ir.instructionsOf(info.handlerBlock()));
        if (primary == null) {
            return null;
        }
        IrInstruction close = null;
        IrInstruction suppress = null;
        boolean rethrow = false;
        for (var i : handler) {
            var args = i.operands();
            if (i.opcode() == IrOpcode.THROW) {
                if (args.isEmpty() || !isThrowOfVar(args.getFirst(), primary)) {
                    return null;
                }
                rethrow = true;
            } else if (i.opcode() == IrOpcode.INVOKE) {
                if (i.hasTag(SemanticTag.DECLARING_CLASS) || i.hasTag(SemanticTag.INDY)) {
                    return null;
                }
                if ("close".equals(i.nameHint()) && args.size() == 1 && close == null) {
                    close = i;
                } else if ("addSuppressed".equals(i.nameHint()) && args.size() == 2
                        && primary.equals(args.getFirst()) && suppress == null) {
                    suppress = i;
                } else {
                    return null;
                }
            }
        }
        if (!rethrow || suppress == null || close == null || !(close.operands().getFirst() instanceof Variable v)) {
            return null;
        }
        for (var range : ir.controlFlowGraph().exceptionRanges()) {
            if (range.tryBlock().id() == close.blockId() && range.handlerBlock().id() == suppress.blockId()
                    && range.startPc() <= close.sourceOffset() && close.sourceOffset() < range.endPc()
                    && "java/lang/Throwable".equals(range.catchType())) {
                var secondary = findCatchVar(ir.instructionsOf(range.handlerBlock()));
                if (secondary != null && !primary.equals(secondary)
                        && secondary.equals(suppress.operands().getLast())) {
                    return v.name();
                }
            }
        }
        return null;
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
            if (patterns.isEmpty() || isSharedJump(b, ir) || !isFinallyCopyBlock(b, patterns, ir)) {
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

    // 正常路径与 catch 共享的单调用跳转块必须由 FinallyRecognizer 校验调用目标和每条入边的实参.
    static boolean isSharedJump(BasicBlock block, LinearIr ir) {
        return ir.controlFlowGraph().incomingOf(block).size() > 1
                && ir.controlFlowGraph().outgoingOf(block).stream().anyMatch(e -> e.kind() == EdgeKind.GOTO)
                && ir.instructionsOf(block).stream().filter(i -> i.opcode() != IrOpcode.LOAD).count() == 1
                && ir.instructionsOf(block).stream().anyMatch(i -> i.opcode() == IrOpcode.INVOKE
                        && i.operands().size() == 1 && i.operands().getFirst() instanceof Variable);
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
