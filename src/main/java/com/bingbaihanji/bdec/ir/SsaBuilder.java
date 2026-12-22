package com.bingbaihanji.bdec.ir;

import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.DominatorTree;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SSA(静态单赋值)形式构造器.
 * <p>
 * 将线性IR转换为SSA形式.采用Cytron等人的经典算法:
 * </p>
 * <ol>
 *   <li>收集每个基本块中的变量定义</li>
 *   <li>计算迭代支配边界,在适当位置插入phi函数节点</li>
 *   <li>通过支配树的DFS遍历重命名变量并赋版本号</li>
 * </ol>
 */
public final class SsaBuilder {

    /**
     * 从线性IR构建SSA形式.
     * 如果没有汇合点(变量定义数不超过1),则返回原始IR不变.
     *
     * @param ir 线性IR
     * @return 转换后的SSA形式
     */
    public SsaForm build(LinearIr ir) {
        // 说明:IrBuilder 已为每次 STORE 创建递增版本号变量(slot+version),
        // 并在多前驱汇合点为栈值插入 stack-PHI;局部变量的跨分支读取由
        // BlockReducer 的声明提升/按名引用处理. 早期在此处按 Cytron 算法
        // 再插入局部 PHI 时,重命名阶段只按槽位回退到 version 0 变量,
        // 会覆盖栈 PHI 的操作数(如三元表达式分支值被替换成参数初值).
        // 因此 SSA 构建阶段保留原始指令,仅计算版本元数据;
        // 后续 CopyPropagation 与 DeadCodeElimination 在原始 IR 上安全执行.
        ControlFlowGraph cfg = ir.controlFlowGraph();
        DominatorTree dom = DominatorTree.compute(cfg);
        List<IrInstruction> originalInsns = new ArrayList<>(ir.instructions());
        Map<Integer, Integer> varVersionCount = new HashMap<>();
        for (Variable v : ir.variables()) {
            varVersionCount.merge(v.slot(), v.version(), Math::max);
        }
        return new SsaForm(cfg, dom, originalInsns, varVersionCount);
    }

    /**
     * 查找在指定前驱基本块末尾处到达的给定槽位的变量版本.
     * 从基本块末尾反向扫描,找到该槽位的最后一次STORE操作.
     */
    private Variable findReachingVar(BasicBlock block, int slot, List<Variable> vars,
                                     List<IrInstruction> allInsns,
                                     Map<BasicBlock, List<IrInstruction>> perBlock) {
        Variable latest = null;
        List<IrInstruction> blockInsns = perBlock.getOrDefault(block, List.of());
        // 反向遍历指令,找到该槽位的最后一次STORE
        for (int i = blockInsns.size() - 1; i >= 0; i--) {
            IrInstruction insn = blockInsns.get(i);
            if (insn.opcode() == IrOpcode.STORE && !insn.operands().isEmpty()
                    && insn.operands().getFirst() instanceof Variable v
                    && v.slot() == slot) {
                return v;
            }
            if (insn.opcode() == IrOpcode.PHI) {
                // phi定义了一个新版本,检查是否与目标槽位匹配
                int phiSlot = findPhiSlot(insn, vars, Map.of());
                if (phiSlot == slot && insn.resultValue() instanceof InstructionRef ref
                        && ref.instruction().operands().stream().anyMatch(
                        op -> op instanceof Variable v2 && v2.slot() == slot)) {
                    for (Value op : insn.operands()) {
                        if (op instanceof Variable v2 && v2.slot() == slot) {
                            return v2;
                        }
                    }
                }
            }
        }
        // 回退:找到该槽位的原始变量
        for (Variable v : vars) {
            if (v.slot() == slot) {
                return v;
            }
        }
        return null;
    }

    /**
     * 计算一组定义基本块的迭代支配边界.
     * 从定义块集合出发,反复取支配边界直到不动点,
     * 最后移除定义块自身,得到需要插入phi的块集合.
     */
    private Set<BasicBlock> computePhiBlocks(Set<BasicBlock> defs,
                                             Map<BasicBlock, Set<BasicBlock>> df) {
        Set<BasicBlock> phis = new HashSet<>(defs);
        Set<BasicBlock> worklist = new HashSet<>(defs);

        while (!worklist.isEmpty()) {
            BasicBlock b = worklist.iterator().next();
            worklist.remove(b);
            Set<BasicBlock> frontier = df.getOrDefault(b, Set.of());
            for (BasicBlock f : frontier) {
                if (phis.add(f)) {
                    worklist.add(f);
                }
            }
        }

        phis.removeAll(defs); // phi插入位置不应在定义块本身
        return phis;
    }

    /**
     * 查找phi指令所代表的变量槽位.
     * 通过phi的结果类型匹配原始变量来确定槽位.
     */
    private int findPhiSlot(IrInstruction phi, List<Variable> vars,
                            Map<Integer, Set<BasicBlock>> varDefBlocks) {
        for (Map.Entry<Integer, Set<BasicBlock>> entry : varDefBlocks.entrySet()) {
            Variable v = findVarBySlot(vars, entry.getKey());
            if (v != null && v.type().equals(phi.resultType())) {
                return entry.getKey();
            }
        }
        return -1;
    }

    /**
     * 根据基本块ID在控制流图中查找对应的基本块.
     */
    private BasicBlock findBlock(ControlFlowGraph cfg, int blockId) {
        for (BasicBlock b : cfg.blocks()) {
            if (b.id() == blockId) {
                return b;
            }
        }
        return null;
    }

    /**
     * 在变量列表中按槽位查找版本号为0的原始变量.
     */
    private Variable findVarBySlot(List<Variable> vars, int slot) {
        for (Variable v : vars) {
            if (v.slot() == slot && v.version() == 0) {
                return v;
            }
        }
        return null;
    }

    /**
     * 使用DFS对控制流图的基本块进行拓扑排序.
     */
    private List<BasicBlock> orderBlocks(ControlFlowGraph cfg) {
        List<BasicBlock> result = new ArrayList<>();
        Deque<BasicBlock> stack = new ArrayDeque<>();
        Set<BasicBlock> visited = new HashSet<>();
        stack.push(cfg.entryBlock());
        while (!stack.isEmpty()) {
            BasicBlock b = stack.pop();
            if (!visited.add(b)) {
                continue;
            }
            if (b != cfg.entryBlock() && b != cfg.exitBlock()) {
                result.add(b);
            }
            for (BasicBlock succ : cfg.successorsOf(b)) {
                if (!visited.contains(succ)) {
                    stack.push(succ);
                }
            }
        }
        return result;
    }
}
