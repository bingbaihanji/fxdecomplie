package com.bingbaihanji.bdec.structuring;

import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.EdgeKind;

import java.util.HashSet;
import java.util.Set;

/** 识别 DEX 的数组复用检查: 空值和长度不匹配汇入同一分配路径. */
record LoopArrayGuard(BasicBlock test, BasicBlock join) {
    // 非空臂先保存旧数组及异常槽. 分配臂必须有相同的保存序列, 并在读取临时槽前覆盖它.
    static LoopArrayGuard match(BasicBlock header, BasicBlock copy, BasicBlock allocate,
                                ControlFlowGraph graph, Set<BasicBlock> body) {
        var moves = copy.instructions();
        if (header.instructions().size() != 2 || !header.lastInstruction().mnemonic().equals("ifnull")
                || !header.firstInstruction().mnemonic().startsWith("aload") || moves.size() < 2
                || moves.size() % 2 != 0 || !moves.getFirst().mnemonic().startsWith("aload")
                || !moves.get(1).mnemonic().startsWith("astore")
                || moves.getFirst().varIndex() != header.firstInstruction().varIndex()
                || graph.incomingOf(copy).size() != 1 || graph.outgoingOf(copy).size() != 1
                || graph.incomingOf(allocate).size() != 2 || !body.contains(allocate)
                || allocate.instructions().size() != moves.size() - 2) {
            return null;
        }
        int temporary = moves.get(1).varIndex();
        if (temporary < 0 || temporary == moves.getFirst().varIndex()) {
            return null;
        }
        for (int i = 2; i < moves.size(); i++) {
            var move = moves.get(i);
            var other = allocate.instructions().get(i - 2);
            if (move.opcode() != other.opcode() || move.varIndex() != other.varIndex()
                    || move.varIndex() == temporary || move.varIndex() == moves.getFirst().varIndex() && i % 2 == 1
                    || (i % 2 == 0 ? move.opcode() < 21 || move.opcode() > 45
                    : move.opcode() < 54 || move.opcode() > 78)) {
                return null;
            }
        }
        var test = graph.outgoingOf(copy).getFirst().target();
        if (graph.incomingOf(test).size() != 1 || !body.contains(test) || test.instructions().size() < 3
                || test.firstInstruction().varIndex() != moves.getFirst().varIndex()
                || !test.instructions().get(1).mnemonic().equals("arraylength")
                || !test.lastInstruction().mnemonic().equals("if_icmpeq")
                || graph.outgoingOf(test).stream().noneMatch(e -> e.kind() == EdgeKind.FALSE_BRANCH
                && e.target() == allocate)) {
            return null;
        }
        var join = graph.outgoingOf(test).stream().filter(e -> e.kind() == EdgeKind.TRUE_BRANCH)
                .map(e -> e.target()).findFirst().orElse(null);
        if (join == null || !body.contains(join) || join.startOffset() <= allocate.startOffset()) {
            return null;
        }
        boolean stored = false;
        var seen = new HashSet<BasicBlock>();
        for (var block = allocate; block != join;) {
            if (!seen.add(block) || !body.contains(block)) {
                return null;
            }
            for (var insn : block.instructions()) {
                if (!stored && insn.varIndex() == temporary) {
                    if (!insn.mnemonic().startsWith("astore")) {
                        return null;
                    }
                    stored = true;
                }
            }
            var next = graph.outgoingOf(block).stream().filter(e -> e.kind() != EdgeKind.EXCEPTION).toList();
            if (next.size() != 1 || next.getFirst().target() != join
                    && graph.incomingOf(next.getFirst().target()).size() != 1) {
                return null;
            }
            block = next.getFirst().target();
        }
        return stored ? new LoopArrayGuard(test, join) : null;
    }
}
