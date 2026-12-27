package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.googlecode.d2j.DexLabel;
import com.googlecode.d2j.node.DexCodeNode;
import com.googlecode.d2j.node.insn.DexLabelStmtNode;
import com.googlecode.d2j.node.insn.DexStmtNode;
import com.googlecode.d2j.node.insn.JumpStmtNode;
import com.googlecode.d2j.node.insn.Stmt1RNode;
import com.googlecode.d2j.node.insn.Stmt2RNode;
import com.googlecode.d2j.reader.Op;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 还原转换器合并的异常入口. 普通跳转和异常体内的业务指令不参与位置扩展. */
final class DexHandlerOrigins {
    // 转发链预算, 截断异常方法的过长路径.
    private static final int MAX_FORWARD_STEPS = 32;

    // 禁止实例化.
    private DexHandlerOrigins() {
        throw new AssertionError("utility class");
    }

    /** 要求汇合时异常对象的所有寄存器别名相同, 不能只按异常类型分组. */
    record Join(String type, int target, Set<Integer> registers) { }

    // 在重放插入临时标签前读取原始指令, 结果只保存代码单元偏移, 不持有 DEX 节点.
    static Map<Join, Set<Integer>> groups(DexCodeNode code, MethodFlow flow) {
        if (flow.handlers().size() < 2) {
            return Map.of();
        }
        var labels = new HashMap<DexLabel, Integer>();
        var instructions = new ArrayList<DexStmtNode>();
        for (var stmt : code.stmts) {
            if (stmt instanceof DexLabelStmtNode label) {
                labels.put(label.label, instructions.size());
            } else {
                instructions.add(stmt);
            }
        }
        if (instructions.size() != flow.instructions().size()
                || !DexDisassembly.handlers(code, labels).equals(flow.handlers())) {
            return Map.of();
        }
        // 同一处理器可被多个范围复用, 但多重捕获不能拆成独立的单类型入口.
        var types = new HashMap<Integer, Set<String>>();
        for (var handler : flow.handlers()) {
            types.computeIfAbsent(handler.handler(), _ -> new HashSet<>()).add(handler.type());
        }
        var groups = new HashMap<Join, Set<Integer>>();
        for (var entry : types.entrySet()) {
            int index = entry.getKey();
            if (entry.getValue().size() != 1 || index < 0 || index >= instructions.size()
                    || !(instructions.get(index) instanceof Stmt1RNode first) || first.op != Op.MOVE_EXCEPTION) {
                continue;
            }
            var join = follow(instructions, labels, index + 1, entry.getValue().iterator().next(), first.a);
            if (join != null) {
                int offset = flow.instructions().get(index).dexOffset();
                groups.computeIfAbsent(join, _ -> new LinkedHashSet<>()).add(offset);
            }
        }
        groups.values().removeIf(entries -> entries.size() < 2);
        return groups;
    }

    // 仅穿过对象搬移和无条件跳转. 覆盖最后一个异常别名, 分支或环路均不能证明等价.
    private static Join follow(List<DexStmtNode> code, Map<DexLabel, Integer> labels, int index,
                               String type, int register) {
        var registers = new HashSet<Integer>();
        registers.add(register);
        var visited = new HashSet<Integer>();
        while (index >= 0 && index < code.size() && visited.size() < MAX_FORWARD_STEPS && visited.add(index)) {
            var stmt = code.get(index);
            if (stmt instanceof Stmt2RNode move && (stmt.op == Op.MOVE_OBJECT
                    || stmt.op == Op.MOVE_OBJECT_FROM16 || stmt.op == Op.MOVE_OBJECT_16)) {
                if (registers.contains(move.b)) {
                    registers.add(move.a);
                } else if (registers.remove(move.a) && registers.isEmpty()) {
                    return null;
                }
                index++;
            } else if (stmt instanceof JumpStmtNode jump
                    && (stmt.op == Op.GOTO || stmt.op == Op.GOTO_16 || stmt.op == Op.GOTO_32)) {
                index = labels.getOrDefault(jump.label, -1);
            } else {
                return stmt.op.canBranch() || stmt.op.canSwitch() || stmt.op == Op.MOVE_EXCEPTION
                        ? null : new Join(type, index, Set.copyOf(registers));
            }
        }
        return null;
    }

    // 只承认实际 JVM 异常表入口上的 ASTORE, 且同组只能有一个存活的 DEX 入口.
    static Map<Integer, List<Integer>> aliases(Map<Join, Set<Integer>> groups, MethodNode method,
                                               List<Integer> offsets, Map<Integer, Integer> positions) {
        if (groups.isEmpty()) {
            return Map.of();
        }
        var handlers = new HashMap<LabelNode, Set<String>>();
        for (var block : method.tryCatchBlocks) {
            handlers.computeIfAbsent(block.handler, _ -> new HashSet<>()).add(block.type);
        }
        var entries = new HashMap<Integer, Set<String>>();
        int index = 0;
        LabelNode label = null;
        for (var insn : method.instructions) {
            if (insn instanceof LabelNode start) {
                label = start;
            } else if (insn.getOpcode() >= 0) {
                var offset = positions.get(offsets.get(index++));
                if (insn.getOpcode() == Opcodes.ASTORE && offset != null && handlers.containsKey(label)) {
                    // 多个 JVM 入口指向同一来源时, 无法确定应复用哪一个处理器.
                    entries.merge(offset, handlers.get(label), (_, _) -> Set.of());
                }
                label = null;
            }
        }
        var known = new HashSet<>(positions.values());
        var result = new HashMap<Integer, List<Integer>>();
        groups.forEach((join, group) -> {
            var mapped = group.stream().filter(known::contains).toList();
            if (mapped.size() == 1) {
                int primary = mapped.getFirst();
                var types = entries.get(primary);
                if (types != null && types.size() == 1 && types.contains(join.type())) {
                    result.put(primary, group.stream().filter(offset -> offset != primary).toList());
                }
            }
        });
        return Map.copyOf(result);
    }
}
