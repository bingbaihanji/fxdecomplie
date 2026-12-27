package com.bingbaihanji.bdec.semantic;

import com.bingbaihanji.bdec.bytecode.opcode.Opcode;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * synchronized 块识别器.
 *
 * <p>从 {@code monitorenter/monitorexit} IR 指令及其关联的异常处理器中
 * 识别出 Java 语言的 synchronized 块结构.
 *
 * <p>JVM 中 {@code synchronized(obj) { ... }} 的字节码模式为:
 * <pre>
 *   load obj        → 加载监视器对象
 *   dup             (可选——为 monitorexit 保存一份副本)
 *   store tmp       → 存储到临时变量
 *   monitorenter    (弹出 obj)
 *   try {
 *     ... 方法体 ...
 *     load tmp
 *     monitorexit   → 正常退出路径
 *   } catch (Throwable t) {
 *     load tmp
 *     monitorexit   → 异常退出路径
 *     athrow
 *   }
 * </pre>
 *
 * <p>设计参考了 Vineflower 的 {@code DomHelper.buildSynchronized()}(在结构化后检测模式)
 * 和 CFR 的 {@code SynchronizedBlocks}(从 monitorenter 进行 DFS).
 */
public final class SynchronizedRecognizer {

    /**
     * 识别 IR 中的 synchronized 块并添加语义注解标记.
     *
     * @param ir  待处理的线性 IR
     * @param cfg 控制流图(用于异常处理器分析)
     * @return 如果识别出任何 synchronized 块则返回 true
     */
    public boolean recognize(LinearIr ir, ControlFlowGraph cfg) {
        boolean changed = false;
        Map<Integer, BasicBlock> blocks = new HashMap<>();
        for (IrInstruction enter : ir.instructions()) {
            if (enter.opcode() != IrOpcode.MONITOR_ENTER || enter.operands().isEmpty()
                    || enter.hasTag(SemanticTag.SYNCHRONIZED_BLOCK)) {
                continue;
            }
            if (blocks.isEmpty()) {
                for (BasicBlock block : cfg.blocks()) {
                    blocks.put(block.id(), block);
                }
            }
            BasicBlock entry = blocks.get(enter.blockId());
            if (entry == null) {
                continue;
            }
            // monitorenter 自身抛出的异常不归本层锁处理. 仅检查紧随它的保护范围.
            for (var range : cfg.exceptionRanges()) {
                if (range.startPc() != entry.endOffset() + 1 || range.catchType() != null
                        || range.handlerBlock() == null) {
                    continue;
                }
                if (entry.instructions().stream().anyMatch(i -> i.offset() > enter.sourceOffset()
                        && !safeGap(i.opcode()))) {
                    continue;
                }
                if (pair(ir, enter, entry, range.handlerBlock())) {
                    changed = true;
                    break;
                }
            }
        }
        return changed;
    }

    // 验证异常路径只保存异常, 释放同一把锁并重抛原异常. 不接受额外调用或分支.
    private boolean pair(LinearIr ir, IrInstruction enter, BasicBlock entry, BasicBlock handler) {
        // def-use 合并可能已移除 LOAD, 用消费指令的实际操作数核对变量身份.
        List<IrInstruction> chain = cleanupChain(ir, handler).stream()
                .filter(i -> i.opcode() != IrOpcode.LOAD).toList();
        if (chain.size() != 3 || chain.get(0).opcode() != IrOpcode.STORE
                || chain.get(0).hasTag(SemanticTag.SYNCHRONIZED_BLOCK)
                || chain.get(0).operands().size() != 2
                || !(chain.get(0).operands().getFirst() instanceof Variable caught)
                || !(chain.get(0).operands().getLast() instanceof Variable exception) || exception.slot() >= 0
                || chain.get(1).opcode() != IrOpcode.MONITOR_EXIT || chain.get(2).opcode() != IrOpcode.THROW
                || !chain.get(2).operands().equals(List.of(caught))) {
            return false;
        }
        Value lock = enter.operands().getFirst();
        var release = chain.get(1).operands();
        if (release.size() != 1 || release.getFirst().equals(caught)) {
            return false;
        }
        // javac 的 dup + astore 副本和 DEX 直接复用原变量是两种不同模式.
        IrInstruction copy = null;
        if (!release.getFirst().equals(lock)) {
            var before = ir.instructionsOf(entry);
            int index = before.indexOf(enter);
            if (index <= 0) {
                return false;
            }
            copy = before.get(index - 1);
            if (copy.opcode() != IrOpcode.STORE || !copy.operands().equals(List.of(release.getFirst(), lock))) {
                return false;
            }
        }
        var exits = new ArrayList<IrInstruction>();
        // D8 可以让不同的异常保存入口跳往同一对 monitorexit/athrow.
        var handlers = new HashSet<BasicBlock>();
        handlers.add(handler);
        for (var range : ir.controlFlowGraph().exceptionRanges()) {
            var other = range.handlerBlock();
            if (range.catchType() != null || other == null || handlers.contains(other)) {
                continue;
            }
            var tail = cleanupChain(ir, other).stream().filter(i -> i.opcode() != IrOpcode.LOAD).toList();
            if (tail.size() == 3 && tail.get(1) == chain.get(1) && tail.get(2) == chain.get(2)
                    && tail.getFirst().opcode() == IrOpcode.STORE && tail.getFirst().operands().size() == 2
                    && tail.getFirst().operands().getFirst() instanceof Variable alias && alias.slot() == caught.slot()
                    && tail.getFirst().operands().getLast() instanceof Variable error && error.slot() < 0) {
                handlers.add(other);
                exits.add(tail.getFirst());
            }
        }
        if (!verifyExits(ir, entry, handlers, release, exits)) {
            return false;
        }
        var tag = SemanticAnnotation.of(SemanticTag.SYNCHRONIZED_BLOCK,
                SemanticAnnotation.KEY_MONITOR_ENTER, enter.sourceOffset());
        enter.addAnnotation(SemanticAnnotation.of(SemanticTag.SYNCHRONIZED_BLOCK,
                SemanticAnnotation.KEY_MONITOR_OBJECT, describeMonitor(lock)));
        if (copy != null) {
            copy.addAnnotation(tag);
        }
        exits.forEach(i -> i.addAnnotation(tag));
        chain.forEach(i -> i.addAnnotation(tag));
        return true;
    }

    // 沿正常边验证每个出口. 自身异常重试链不能充当正常释放, 纯 throw 路径无需额外解锁.
    private boolean verifyExits(LinearIr ir, BasicBlock entry, Set<BasicBlock> handlers, List<Value> release,
                                List<IrInstruction> exits) {
        var cfg = ir.controlFlowGraph();
        var pending = new ArrayDeque<BasicBlock>();
        for (var edge : cfg.outgoingOf(entry)) {
            if (edge.kind() == EdgeKind.FALL_THROUGH) {
                pending.add(edge.target());
            }
        }
        Set<BasicBlock> seen = new HashSet<>();
        boolean splitMethod = splitMethodLock(ir, entry, handlers);
        boolean terminal = false;
        while (!pending.isEmpty()) {
            var block = pending.remove();
            if (!seen.add(block)) {
                continue;
            }
            // DEX 异常表不必覆盖不会抛出的条件, 寄存器搬运和回边. 仍逐条检查真实的 JVM 指令.
            boolean protectedBlock = cfg.outgoingOf(block).stream().anyMatch(e -> e.kind() == EdgeKind.EXCEPTION
                    && handlers.contains(e.target()));
            if (handlers.contains(block) || block == cfg.exitBlock()) {
                return false;
            }
            boolean done = false;
            if (!protectedBlock) {
                // 未保护的出口只允许本锁的释放及其后的返回, 不能跳过另一把锁或提前 return.
                int unlock = ir.instructionsOf(block).stream().filter(i -> i.opcode() == IrOpcode.MONITOR_EXIT
                        && i.operands().equals(release)).mapToInt(IrInstruction::sourceOffset).findFirst().orElse(-1);
                for (var raw : block.instructions()) {
                    int op = raw.opcode();
                    if (safeGap(op) || op == Opcode.MONITOREXIT.code() && raw.offset() == unlock
                            || unlock >= 0 && raw.offset() > unlock && op >= 172 && op <= 177
                            || splitMethod && (op >= 46 && op <= 53 || op >= 79 && op <= 86
                            || op == Opcode.LDC.code() || op == Opcode.FDIV.code() || op == Opcode.DDIV.code())) {
                        continue;
                    }
                    return false;
                }
            }
            for (var insn : ir.instructionsOf(block)) {
                if (insn.opcode() == IrOpcode.MONITOR_EXIT && insn.operands().equals(release)) {
                    exits.add(insn);
                    done = true;
                    break;
                }
                if (insn.opcode() == IrOpcode.THROW) {
                    done = true;
                    break;
                }
            }
            if (done) {
                terminal = true;
                continue;
            }
            for (var edge : cfg.outgoingOf(block)) {
                if (edge.kind() != EdgeKind.EXCEPTION) {
                    pending.add(edge.target());
                }
            }
        }
        return terminal;
    }

    // dex2jar 可能仅为调用和字段访问保留异常范围, 漏掉循环中的数组读写.
    // 仅在整方法锁定 this 或其字段, 唯一正常出口先解锁再返回, 同一清理链有自保护重试时允许该形态.
    private boolean splitMethodLock(LinearIr ir, BasicBlock entry, Set<BasicBlock> handlers) {
        var code = ir.method().instructions();
        if (ir.method().isStatic() || entry.startOffset() != 0 || code.size() < 6
                || code.getFirst().opcode() != Opcode.ALOAD_0.code()
                || code.stream().filter(i -> i.opcode() == Opcode.MONITORENTER.code()).count() != 1
                || code.stream().filter(i -> i.opcode() == Opcode.MONITOREXIT.code()).count() != 2) {
            return false;
        }
        if (code.get(1).opcode() != Opcode.MONITORENTER.code() && !(code.get(1).opcode() == Opcode.GETFIELD.code()
                && code.get(2).mnemonic().startsWith("astore") && code.get(3).mnemonic().startsWith("aload")
                && code.get(2).varIndex() == code.get(3).varIndex() && code.get(4).opcode() == Opcode.MONITORENTER.code())) {
            return false;
        }
        int returns = 0;
        for (int i = 2; i < code.size(); i++) {
            int op = code.get(i).opcode();
            if (op >= 172 && op <= 177 && (++returns > 1 || code.get(i - 1).opcode() != Opcode.MONITOREXIT.code())) {
                return false;
            }
        }
        var ranges = ir.controlFlowGraph().exceptionRanges();
        return returns == 1 && ranges.size() >= 3 && ranges.stream().allMatch(range -> range.catchType() == null
                && handlers.contains(range.handlerBlock()))
                && ranges.stream().anyMatch(range -> range.startPc() > range.handlerBlock().startOffset());
    }

    // 仅接受无异常的局部操作, 数值计算和跳转. 不放行数组访问, 整数除余或其他可能抛出的指令.
    private static boolean safeGap(int op) {
        return op <= 17 || op >= 21 && op <= 45 || op >= 54 && op <= 78
                || op >= 87 && op <= 107 || op >= 116 && op <= 167 || op == 198 || op == 199 || op == 200;
    }

    // 允许重试保护区将清理代码切成多个块, 但不能沿异常边回到处理器入口.
    private List<IrInstruction> cleanupChain(LinearIr ir, BasicBlock handler) {
        var cfg = ir.controlFlowGraph();
        Set<BasicBlock> seen = new HashSet<>();
        List<IrInstruction> chain = new ArrayList<>();
        BasicBlock block = handler;
        while (block != null && block != cfg.exitBlock() && seen.add(block)) {
            chain.addAll(ir.instructionsOf(block));
            if (chain.size() > 5) {
                return List.of();
            }
            BasicBlock next = null;
            for (var edge : cfg.outgoingOf(block)) {
                if (edge.kind() != EdgeKind.EXCEPTION) {
                    if (next != null) {
                        return List.of();
                    }
                    next = edge.target();
                }
            }
            block = next;
        }
        return chain;
    }

    /** 将监视器对象 Value 转换为可读的描述字符串 */
    private String describeMonitor(Value v) {
        if (v instanceof Variable var) {
            // 仅 slot0/version0 是 this 参数;静态方法中 slot0 的后续版本是
            // 监视器副本临时变量(如 static synchronized(lock) 的 astore_0),不能当 this.
            if ("this".equals(var.name())) {
                return "this";
            }
            return var.name();
        }
        if (v instanceof com.bingbaihanji.bdec.ir.InstructionRef ref
                && ref.instruction().opcode() == IrOpcode.FIELD_LOAD
                && ref.instruction().nameHint() != null) {
            return ref.instruction().nameHint();
        }
        // 类字面量监视器:synchronized (SomeClass.class) 的 MONITOR_ENTER
        // 操作数是携带类名 String 值的 CONST,渲染为 SomeClass.class.
        if (v instanceof com.bingbaihanji.bdec.ir.InstructionRef ref
                && ref.instruction().opcode() == IrOpcode.CONST
                && !ref.instruction().operands().isEmpty()
                && ref.instruction().operands().getFirst() instanceof com.bingbaihanji.bdec.ir.ConstantValue cv
                && cv.value() instanceof String className) {
            int slash = className.lastIndexOf('/');
            String simple = slash >= 0 ? className.substring(slash + 1) : className;
            return simple + ".class";
        }
        return v.toString();
    }
}
