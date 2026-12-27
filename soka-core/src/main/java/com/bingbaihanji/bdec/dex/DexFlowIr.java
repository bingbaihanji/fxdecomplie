package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;
import com.bingbaihanji.bdec.dex.DexRegisterIr.Step;
import com.bingbaihanji.bdec.ir.ConstantValue;
import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.IrOpcode;
import com.bingbaihanji.bdec.ir.Value;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.type.TypeKind;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/** 基本块 IR. 前向传播候选类型, 再按 SSA 定义组校验所有使用点及回边. */
record DexFlowIr(List<Block> blocks, Map<String, JavaType> locals, DexIntGraph graph)
        implements DexRegisterIr.Program {
    /** 在图的真实偏移中恢复与调用配对的结果指令. */
    @Override
    public List<Integer> offsets() {
        return DexRegisterIr.offsetsWithResults(graph.offsets(), steps());
    }

    /** 按代码单元顺序遍历各块的求值步骤. */
    Stream<Step> steps() {
        return blocks.stream().flatMap(b -> b.steps().stream());
    }

    /** goto 不算作表达式, 单独保留真实跳转地址. */
    record Block(List<Step> steps, List<Integer> successors, int jumpPc, List<Integer> noOps) { }

    // 从图中收集真实读写, 无结果的调用和字段写入只贡献读取.
    static Optional<DexRegisterIr.Program> decode(short[] words, DexCode code, String[] parameters, String owner) {
        int registers = code.registers();
        var graph = DexIntGraph.read(words, registers).orElse(null);
        boolean instance = (code.accessFlags() & AccessFlags.ACC_STATIC) == 0;
        if (graph == null || code.inputs() > registers || code.inputs() != parameters.length + (instance ? 1 : 0)) {
            return Optional.empty();
        }
        int receiver = instance ? registers - code.inputs() : -1;
        var types = new DexFlowTypes(graph, words, registers, parameters.length, receiver);
        var blocks = new ArrayList<Block>();
        var accesses = new ArrayList<DexIntSsa.Block>();
        int id = 0;
        for (var block : graph.blocks()) {
            int index = blocks.size();
            var values = types.entry(index);
            if (values == null) {
                return Optional.empty();
            }
            var steps = new ArrayList<Step>();
            var uses = new ArrayList<DexIntSsa.Access>();
            var noOps = new ArrayList<Integer>();
            int jump = -1;
            for (int pc : block.offsets()) {
                int op = words[pc] & 255;
                if (words[pc] == 0) {
                    noOps.add(pc);
                    uses.add(new DexIntSsa.Access(pc, List.of(), -1));
                    continue;
                }
                if (op >= 0x28 && op <= 0x2a) {
                    jump = pc;
                    uses.add(new DexIntSsa.Access(pc, List.of(), -1));
                    continue;
                }
                var step = decodeStep(code, owner, words, pc, id++, index, values);
                if (step == null || !types.accepts(step.instruction())) {
                    return Optional.empty();
                }
                var ir = step.instruction();
                var reads = ir.operands().stream().filter(Variable.class::isInstance).map(Variable.class::cast)
                        .filter(v -> !"this".equals(v.name())).map(Variable::slot).toList();
                uses.add(new DexIntSsa.Access(pc, reads, ir.resultValue() instanceof Variable v ? v.slot() : -1));
                steps.add(step);
            }
            if (!types.propagate(index, block.successors(), values)) {
                return Optional.empty();
            }
            blocks.add(new Block(List.copyOf(steps), block.successors(), jump, List.copyOf(noOps)));
            accesses.add(new DexIntSsa.Block(List.copyOf(uses), block.successors()));
        }
        return DexIntSsa.analyze(registers, parameters.length, accesses)
                .filter(ssa -> types.consistent(ssa, blocks, registers, parameters.length))
                .map(ssa -> bind(graph, blocks, ssa, registers, parameters));
    }

    // 图已校验指令边界, 调用及其结果写回共用一个步骤.
    private static Step decodeStep(DexCode code, String owner, short[] words, int pc, int id, int block,
                                   Variable[] values) {
        int op = words[pc] & 255;
        if (op == 0x0f) {
            var value = DexIntDecoder.read(values, Short.toUnsignedInt(words[pc]) >>> 8);
            return value == null ? null : new Step(IrInstruction.returnInsn(id, value, pc, block), null, null);
        }
        if (DexCondition.supports(op)) {
            var test = DexCondition.readSigned(words, pc, values.length).orElseThrow();
            var left = values[test.left()];
            if (left == null) {
                return null;
            }
            // 引用只支持 if-eqz 和 if-nez, 不把整数零或另一寄存器解释成 null.
            Value right;
            if (JavaType.INT.equals(left.type())) {
                right = test.right() < 0 ? DexIntDecoder.constant(0) : DexIntDecoder.read(values, test.right());
            } else if ((op == 0x38 || op == 0x39)
                    && (left.type().kind() == TypeKind.CLASS || left.type().kind() == TypeKind.ARRAY)) {
                right = ConstantValue.NULL;
            } else {
                return null;
            }
            if (right == null) {
                return null;
            }
            var ir = IrInstruction.binary(id, IrOpcode.CONDITION, left, right, JavaType.BOOLEAN, pc, block);
            return new Step(ir, test.operator(), null);
        }
        if (DexInvokeDecoder.width(op) != 0) {
            return DexRegisterIr.invoke(code, owner, words, pc, id, block, values);
        }
        if (DexMemberDecoder.width(op) != 0) {
            return DexMemberDecoder.decode(code, owner, words, pc, id, block, values);
        }
        return DexIntDecoder.decode(words, pc, id, block, values);
    }

    // 只合并确实在同一读取处相遇的定义. 参数所在组复用参数名, 独立寿命另起声明.
    private static DexFlowIr bind(DexIntGraph graph, List<Block> blocks, DexIntSsa ssa,
                                  int registers, String[] params) {
        var names = new HashMap<Integer, String>();
        for (int i = 0; i < params.length; i++) {
            names.put(ssa.parameter(registers - params.length + i), params[i]);
        }
        var parameterGroups = Set.copyOf(names.keySet());
        var locals = new LinkedHashMap<String, JavaType>();
        for (var block : blocks) {
            for (var step : block.steps()) {
                var ir = step.instruction();
                int pc = ir.sourceOffset();
                for (var operand : ir.operands()) {
                    if (operand instanceof Variable v && !"this".equals(v.name())) {
                        v.setName(names.computeIfAbsent(ssa.read(pc, v.slot()), n -> "local" + n));
                    }
                }
                if (ir.resultValue() instanceof Variable v) {
                    int group = ssa.write(pc);
                    String name = names.computeIfAbsent(group, n -> "local" + n);
                    v.setName(name);
                    if (!parameterGroups.contains(group)) {
                        locals.putIfAbsent(name, v.type());
                    }
                }
            }
        }
        return new DexFlowIr(List.copyOf(blocks), Collections.unmodifiableMap(locals), graph);
    }
}
