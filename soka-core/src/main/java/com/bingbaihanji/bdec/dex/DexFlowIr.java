package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.dex.DexRegisterIr.Step;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** 整数基本块 IR. 各块先独立解码, 不把物理相邻的上一块当作唯一前驱. */
record DexFlowIr(List<Block> blocks, List<String> locals, DexIntGraph graph) implements DexRegisterIr.Program {
    @Override
    public List<Integer> offsets() {
        return graph.offsets();
    }

    /** goto 不算作表达式, 单独保留真实跳转地址. */
    record Block(List<Step> steps, List<Integer> successors, int jumpPc) { }

    static Optional<DexRegisterIr.Program> decode(short[] words, int registers, String[] parameters) {
        var graph = DexIntGraph.read(words, registers).orElse(null);
        if (graph == null) {
            return Optional.empty();
        }
        var blocks = new ArrayList<Block>();
        var accesses = new ArrayList<DexIntSsa.Block>();
        int id = 0;
        for (var block : graph.blocks()) {
            // 块入口只记录槽位引用, 定义是否存在由 SSA 在所有边上验证, 绝不补初值.
            var values = new Variable[registers];
            for (int i = 0; i < registers; i++) {
                values[i] = new Variable(i, 0, JavaType.INT, false, i);
            }
            var steps = new ArrayList<Step>();
            var uses = new ArrayList<DexIntSsa.Access>();
            int jump = -1;
            for (int pc : block.offsets()) {
                int op = words[pc] & 255;
                if (op >= 0x28 && op <= 0x2a) {
                    jump = pc;
                    uses.add(new DexIntSsa.Access(pc, List.of(), -1));
                    continue;
                }
                var step = decodeStep(words, pc, id++, blocks.size(), values);
                if (step == null) {
                    return Optional.empty();
                }
                var ir = step.instruction();
                var reads = ir.operands().stream().filter(Variable.class::isInstance)
                        .map(v -> ((Variable) v).slot()).toList();
                uses.add(new DexIntSsa.Access(pc, reads, ir.resultValue() instanceof Variable v ? v.slot() : -1));
                steps.add(step);
            }
            blocks.add(new Block(List.copyOf(steps), block.successors(), jump));
            accesses.add(new DexIntSsa.Block(List.copyOf(uses), block.successors()));
        }
        return DexIntSsa.analyze(registers, parameters.length, accesses).map(ssa ->
                bind(graph, blocks, ssa, registers, parameters));
    }

    private static Step decodeStep(short[] words, int pc, int id, int block, Variable[] values) {
        int op = words[pc] & 255;
        if (op == 0x0f) {
            int reg = Short.toUnsignedInt(words[pc]) >>> 8;
            return reg >= values.length ? null : new Step(IrInstruction.returnInsn(id, values[reg], pc, block), null, null);
        }
        if (DexCondition.supports(op)) {
            var test = DexCondition.readSigned(words, pc, values.length).orElseThrow();
            Value right = test.right() < 0 ? DexIntDecoder.constant(0) : values[test.right()];
            var ir = IrInstruction.binary(id, IrOpcode.CONDITION, values[test.left()], right, JavaType.BOOLEAN, pc, block);
            return new Step(ir, test.operator(), null);
        }
        return DexIntDecoder.decode(words, pc, id, block, values);
    }

    // 只合并确实在同一读取处相遇的定义. 参数所在组复用参数名, 独立寿命另起声明.
    private static DexFlowIr bind(DexIntGraph graph, List<Block> blocks, DexIntSsa ssa, int registers, String[] params) {
        var names = new HashMap<Integer, String>();
        for (int i = 0; i < params.length; i++) {
            names.put(ssa.parameter(registers - params.length + i), params[i]);
        }
        var parameterGroups = Set.copyOf(names.keySet());
        var locals = new LinkedHashSet<String>();
        for (var block : blocks) {
            for (var step : block.steps()) {
                var ir = step.instruction();
                int pc = ir.sourceOffset();
                for (var operand : ir.operands()) {
                    if (operand instanceof Variable v) {
                        v.setName(names.computeIfAbsent(ssa.read(pc, v.slot()), n -> "local" + n));
                    }
                }
                if (ir.resultValue() instanceof Variable v) {
                    int group = ssa.write(pc);
                    String name = names.computeIfAbsent(group, n -> "local" + n);
                    v.setName(name);
                    if (!parameterGroups.contains(group)) {
                        locals.add(name);
                    }
                }
            }
        }
        return new DexFlowIr(List.copyOf(blocks), List.copyOf(locals), graph);
    }
}
