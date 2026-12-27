package com.bingbaihanji.bdec.ir;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/** 以基本块内的读写半步为单位记录稀疏活跃区间. 不把分支之间的字节码空洞视为干涉. */
final class LocalLifetimes {
    private final Map<Variable, Map<Integer, Range>> ranges = new HashMap<>();
    private final Map<Variable, IrInstruction> stores;
    private final UnaryOperator<Variable> root;

    // 同一 PHI 变量在同一块上的多次定义取保守包络, 只允许证明不重叠的赋值共用声明.
    private static final class Range {
        int start = Integer.MAX_VALUE;
        int end = Integer.MIN_VALUE;

        // 区间端点均包含在内, STORE 的写发生在源操作数读取之后.
        boolean overlaps(Range other) {
            return other != null && start <= other.end && other.start <= end;
        }
    }

    // 读点延伸至实际消费指令, 包括 LOAD 后跨越另一条 STORE 的栈值.
    LocalLifetimes(LinearIr ir, Map<Variable, IrInstruction> stores, UnaryOperator<Variable> root) {
        this.stores = stores;
        this.root = root;
        for (var i : ir.instructions()) {
            for (int n = 0; n < i.operands().size(); n++) {
                if (i.operands().get(n) instanceof Variable v && v.slot() >= 0) {
                    boolean write = i.opcode() == IrOpcode.STORE && n == 0 || i.opcode() == IrOpcode.INC && n == 1;
                    include(v, i.blockId(), 2 * i.sourceOffset() + (write ? 1 : 0));
                }
            }
        }
    }

    // 活跃出口来自 SSA 反向需求. 无本地定义时区间从块入口开始.
    void include(Variable variable, int block, int point) {
        var def = stores.get(variable);
        int start = def != null && def.blockId() == block ? 2 * def.sourceOffset() + 1 : -1;
        var range = ranges.computeIfAbsent(root.apply(variable), k -> new HashMap<>())
                .computeIfAbsent(block, k -> new Range());
        range.start = Math.min(range.start, Math.min(start, point));
        range.end = Math.max(range.end, point);
    }

    // 仅比较竞争同一 Java 名称的变量, 不为整个方法创建平方大小的干涉矩阵.
    boolean interferes(Variable a, Variable b) {
        var left = ranges.getOrDefault(a, Map.of());
        var right = ranges.getOrDefault(b, Map.of());
        var smaller = left.size() <= right.size() ? left : right;
        var larger = smaller == left ? right : left;
        for (var entry : smaller.entrySet()) {
            if (entry.getValue().overlaps(larger.get(entry.getKey()))) {
                return true;
            }
        }
        return false;
    }

    // 区分 x = f(x) 式连续更新与同槽独立初始化. 使用访问集截断共享子表达式及回边.
    boolean updates(Variable next, Variable previous) {
        var store = stores.get(next);
        if (store == null || store.opcode() != IrOpcode.STORE || next.slot() != previous.slot()) {
            return false;
        }
        var queue = new ArrayDeque<Value>();
        Set<Integer> visited = new HashSet<>();
        queue.add(store.operands().getLast());
        while (!queue.isEmpty()) {
            var value = queue.remove();
            if (value instanceof Variable v && previous.equals(root.apply(v))) {
                return true;
            }
            if (value instanceof InstructionRef ref && visited.add(ref.instruction().id())) {
                queue.addAll(ref.instruction().operands());
            }
        }
        return false;
    }
}
