package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ir.IrInstruction;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

/** 块入口只传递类型, 不共享可改名的变量. 空槽在下一次写入前不可读. */
final class DexFlowTypes {
    // 纯整数图共享一行占位类型, 实际定义由 SSA 在回边收敛后校验.
    private final boolean integerOnly;
    // 前向图中空行表示尚未收到第一条入边, 空元素表示缺失或冲突.
    private final JavaType[][] inputs;
    // 实例方法保留隐式接收者, 静态方法为 -1.
    private final int receiver;

    // 只检查图中真实指令的操作码, 不把操作数或配对的 move-result 当成独立指令.
    DexFlowTypes(DexIntGraph graph, short[] words, int registers, int parameters, int receiver) {
        this.receiver = receiver;
        integerOnly = graph.offsets().stream().mapToInt(pc -> words[pc] & 255)
                .noneMatch(op -> DexMemberDecoder.width(op) != 0 || DexInvokeDecoder.width(op) != 0);
        inputs = new JavaType[graph.blocks().size()][];
        inputs[0] = new JavaType[registers];
        Arrays.fill(inputs[0], integerOnly ? 0 : registers - parameters, registers, JavaType.INT);
    }

    // 每个块独立绑定 SSA 名称, 即使只有一个前驱也不复用其定义对象.
    Variable[] entry(int block) {
        var types = inputs[integerOnly ? 0 : block];
        // 建图允许先向前跳再回跳到本块. 没有已处理的入边就不是前向图.
        if (types == null) {
            return null;
        }
        var values = new Variable[types.length];
        for (int i = 0; i < types.length; i++) {
            if (types[i] != null) {
                values[i] = new Variable(i, 0, types[i], false, i);
            }
        }
        return values;
    }

    // 即使丢弃调用结果也不支持宽槽或浮点. 保留 this 的空槽只能供解码器隐式读取.
    boolean accepts(IrInstruction ir) {
        if (integerOnly) {
            return true;
        }
        if (ir.resultValue() instanceof Variable result && result.slot() == receiver) {
            return false;
        }
        return switch (ir.resultType().kind()) {
            case VOID, BOOLEAN, INT, CLASS, ARRAY -> true;
            default -> false;
        };
    }

    // 前向传播只给出候选类型. 裁剪 SSA 合并所有活跃的回边定义后, 每个组必须有唯一类型.
    // 即使首次迭代可解码, 后续迭代把整数换成引用或把数组换成不同类型也必须整体拒绝.
    boolean consistent(DexIntSsa ssa, List<DexFlowIr.Block> blocks, int registers, int parameters) {
        if (integerOnly) {
            return true;
        }
        var groups = new HashMap<Integer, JavaType>();
        for (int reg = registers - parameters; reg < registers; reg++) {
            groups.put(ssa.parameter(reg), JavaType.INT);
        }
        for (var block : blocks) {
            for (var step : block.steps()) {
                var ir = step.instruction();
                int pc = ir.sourceOffset();
                for (var operand : ir.operands()) {
                    if (operand instanceof Variable v && !"this".equals(v.name())) {
                        int group = ssa.read(pc, v.slot());
                        if (group < 0 || !v.type().equals(groups.computeIfAbsent(group, _ -> v.type()))) {
                            return false;
                        }
                    }
                }
                if (ir.resultValue() instanceof Variable v) {
                    int group = ssa.write(pc);
                    if (group < 0 || !v.type().equals(groups.computeIfAbsent(group, _ -> v.type()))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    // 按地址顺序推送出口类型. 所有前驱均同型才保留, 冲突后不能被后续入边恢复.
    boolean propagate(int block, List<Integer> successors, Variable[] values) {
        if (integerOnly) {
            return true;
        }
        for (int next : successors) {
            // 多块循环的回边待所有定义建立后统一验证. 不猜测无外部入口的自环.
            if (next == block) {
                return false;
            }
            if (next < block) {
                continue;
            }
            boolean first = inputs[next] == null;
            if (first) {
                inputs[next] = new JavaType[values.length];
            }
            var types = inputs[next];
            for (int i = 0; i < values.length; i++) {
                var type = values[i] == null ? null : values[i].type();
                if (first) {
                    types[i] = type;
                } else if (types[i] != null && !types[i].equals(type)) {
                    types[i] = null;
                }
            }
        }
        return true;
    }
}
