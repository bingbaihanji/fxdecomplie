package com.bingbaihanji.bdec.ir;

import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.semantic.SemanticAnnotation;
import com.bingbaihanji.bdec.semantic.SemanticTag;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 合并异常处理器读取的等值保存槽. 只标记展示层可省略的写入, 保留原始指令和清理路径证明. */
final class ExceptionSpills {
    private ExceptionSpills() {throw new AssertionError();}

    // 识别清零 -> 受保护调用 -> 正常出口连续保存的布局. 只处理无调试名称的局部引用.
    static void fold(LinearIr ir, Map<Variable, IrInstruction> stores, List<SsaForm.LocalPhi> phis,
                     Map<Variable, List<Variable>> webs) {
        var graph = ir.controlFlowGraph();
        if (!ir.method().localVarEntries().isEmpty() || graph.exceptionRanges().isEmpty() || phis.isEmpty()) {
            return;
        }
        Set<Variable> handlers = new LinkedHashSet<>();
        Set<Integer> entries = new LinkedHashSet<>();
        graph.exceptionRanges().forEach(r -> entries.add(r.handlerBlock().id()));
        for (var phi : phis) {
            if (entries.contains(phi.blockId()) && PhiTypes.reference(phi.type())) {
                handlers.addAll(phi.definitions());
            }
        }
        for (var block : graph.blocks()) {
            var incoming = graph.incomingOf(block);
            if (incoming.size() != 1 || incoming.getFirst().kind() != EdgeKind.FALL_THROUGH
                    || graph.outgoingOf(block).stream().noneMatch(e -> e.kind() == EdgeKind.EXCEPTION)) {
                continue;
            }
            var init = incoming.getFirst().source();
            var exits = graph.outgoingOf(block).stream().filter(e -> e.kind() != EdgeKind.EXCEPTION).toList();
            if (graph.outgoingOf(init).size() != 1 || exits.size() != 1
                    || exits.getFirst().kind() != EdgeKind.FALL_THROUGH) {
                continue;
            }
            var code = ir.instructionsOf(block);
            if (code.isEmpty() || code.getLast().opcode() != IrOpcode.STORE
                    || !(code.getLast().operands().getLast() instanceof InstructionRef result)
                    || result.instruction().opcode() != IrOpcode.INVOKE || !PhiTypes.reference(result.type())
                    || block.endOffset() != code.getLast().sourceOffset()) {
                continue;
            }
            var source = (Variable) code.getLast().operands().getFirst();
            if (webs.containsKey(source) || result.instruction().blockId() != block.id()) {
                continue;
            }
            var copies = exits.getFirst().target();
            if (graph.incomingOf(copies).stream().anyMatch(e -> e.kind() == EdgeKind.EXCEPTION
                    || e.source() != block && !graph.dominatorTree().dominates(copies, e.source()))) {
                continue;
            }
            // 必须在正常返回后立即覆盖所有保存槽, 中间不能读取旧槽或执行可能抛出的操作.
            var aliases = new LinkedHashSet<Variable>();
            for (var i : ir.instructionsOf(copies)) {
                if (i.opcode() == IrOpcode.LOAD && i.operands().getFirst().equals(source)) {
                    continue;
                }
                if (i.opcode() != IrOpcode.STORE || !i.operands().getLast().equals(source)) {
                    break;
                }
                var saved = (Variable) i.operands().getFirst();
                if (!handlers.contains(saved) || !webs.containsKey(saved)) {
                    break;
                }
                // 同一读取连接的所有 PHI 已在局部 SSA 中传递闭包, 不为每个定义复制集合.
                aliases.addAll(webs.get(saved));
            }
            if (!aliases.isEmpty()) {
                verifyAndFold(ir, init, source, aliases, stores);
            }
        }
    }

    // 每个保存槽只能在入口清零或从同一组复制. 不能越过来自其他控制流路径的值.
    private static void verifyAndFold(LinearIr ir, BasicBlock init, Variable source, Set<Variable> aliases,
                                      Map<Variable, IrInstruction> stores) {
        Set<Integer> slots = new LinkedHashSet<>();
        Set<Integer> initialized = new LinkedHashSet<>();
        for (var v : aliases) {
            var store = stores.get(v);
            if (store == null || store.opcode() != IrOpcode.STORE || source.slot() == v.slot()) {
                return;
            }
            slots.add(v.slot());
            var rhs = store.operands().getLast();
            if (PhiTypes.isNull(rhs) && store.blockId() == init.id()) {
                initialized.add(v.slot());
            } else if (!source.equals(rhs) && !aliases.contains(rhs)) {
                return;
            }
        }
        if (!initialized.equals(slots)) {
            return;
        }
        // 只接受同一段连续清零. DEX 可能对同一保存槽重复写 null, 两次写入间不能有读取.
        List<Variable> zeros = new ArrayList<>();
        boolean ended = false;
        for (var insn : ir.instructionsOf(init)) {
            if (insn.opcode() == IrOpcode.CONST && PhiTypes.isNull(insn.operands().getFirst())) {
                continue;
            }
            if (insn.opcode() == IrOpcode.STORE && insn.operands().getFirst() instanceof Variable v
                    && slots.contains(v.slot()) && PhiTypes.isNull(insn.operands().getLast())) {
                if (ended) {
                    return;
                }
                zeros.add(v);
            } else if (!zeros.isEmpty()) {
                ended = true;
                if (insn.operands().stream().anyMatch(op -> op instanceof Variable v && slots.contains(v.slot()))) {
                    return;
                }
            }
        }
        if (zeros.isEmpty() || !aliases.contains(zeros.getLast())) {
            return;
        }
        aliases.addAll(zeros);
        var keep = zeros.getLast();
        String name = "var" + slots.stream().min(Integer::compareTo).orElseThrow();
        for (var v : ir.variables()) {
            if (v.name().equals(name) && !aliases.contains(v)) {
                name = keep.name();
                break;
            }
        }
        for (var v : ir.variables()) {
            if (v.name().equals(name) && !aliases.contains(v)) {
                return;
            }
        }
        source.setName(name);
        keep.setGenericType(source.type());
        for (var v : aliases) {
            v.setName(name);
            if (v != keep) {
                stores.get(v).addAnnotation(SemanticAnnotation.of(SemanticTag.SAVED_COPY));
            }
        }
    }
}
