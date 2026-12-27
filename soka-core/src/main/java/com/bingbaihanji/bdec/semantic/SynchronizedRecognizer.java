package com.bingbaihanji.bdec.semantic;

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
                if (range.startPc() != enter.sourceOffset() + 1 || range.catchType() != null
                        || range.handlerBlock() == null) {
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
        if (!verifyExits(ir, entry, handler, release, exits)) {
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
    private boolean verifyExits(LinearIr ir, BasicBlock entry, BasicBlock handler, List<Value> release,
                                List<IrInstruction> exits) {
        var cfg = ir.controlFlowGraph();
        var pending = new ArrayDeque<BasicBlock>();
        for (var edge : cfg.outgoingOf(entry)) {
            if (edge.kind() == EdgeKind.FALL_THROUGH) {
                pending.add(edge.target());
            }
        }
        Set<BasicBlock> seen = new HashSet<>();
        boolean terminal = false;
        while (!pending.isEmpty()) {
            var block = pending.remove();
            if (!seen.add(block)) {
                continue;
            }
            if (block == handler || cfg.outgoingOf(block).stream().noneMatch(e -> e.kind() == EdgeKind.EXCEPTION
                    && e.target() == handler)) {
                return false;
            }
            boolean done = false;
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
