package com.bingbaihanji.bdec.ir;

import com.bingbaihanji.bdec.bytecode.model.LocalVariableEntry;
import com.bingbaihanji.bdec.bytecode.model.MethodModel;
import com.bingbaihanji.bdec.bytecode.model.TypeAnnotationEntry;
import com.bingbaihanji.bdec.bytecode.parser.SignatureParser;
import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.type.JavaType;
import com.bingbaihanji.bdec.type.TypeKind;
import com.bingbaihanji.bdec.type.TypeResolver;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 局部变量工厂——从 {@link IrBuilder} 中提取的变量版本化与 LVT/LVTT
 * 名称/泛型/类型注解应用逻辑(里程碑 Phase 3).
 *
 * <p>每次 STORE 创建新版本变量,防止槽位混淆;LOAD 查找最新版本.
 * 所有方法均为无状态静态方法,接收方法模型作为显式参数.</p>
 */
final class VariableFactory {

    private VariableFactory() {}

    /**
     * 为STORE操作创建一个新版本的变量(槽位正在被写入).
     * 这防止槽位0('this')与存储到槽位0的临时变量相混淆.
     * 同时将isParameter标志从版本0传播到所有新版本,防止BlockReducer
     * 为参数重赋值(如"int dest = 0"遮盖了参数"int[] dest")生成VariableDeclaration.
     */
    static Variable createWriteVar(List<Variable> variables, int slot, JavaType type,
                                   int offset, MethodModel method) {
        int maxVersion = 0;
        boolean isParam = false;
        for (Variable v : variables) {
            if (v.slot() == slot) {
                maxVersion = Math.max(maxVersion, v.version());
                // 将isParameter从版本0传播到所有新版本.
                // 这防止BlockReducer为参数重赋值生成VariableDeclaration.
                if (v.isParameter() && v.version() == 0) {
                    isParam = true;
                }
            }
        }
        // 解析 LVT 条目(作用域感知,与 lookupVarName 相同的选择规则),
        // 使变量名与声明类型来自作用域一致的条目,避免槽位复用时的跨作用域错配.
        // 名称允许回退到已结束作用域的最近条目(仅作为命名兜底),
        // 但声明类型只用"确切覆盖或窗口匹配"的条目——回退匹配可能命中
        // 已结束作用域的前一个变量(如 instanceof 模式变量 s 与 switch 判别式
        // 复用同一槽位),其类型会把 {@code Object s = o} 误收窄成 {@code String s = o}.
        LocalVariableEntry lvtEntry = lookupVarEntry(method, slot, offset);
        LocalVariableEntry typeEntry = lookupTypeEntry(method, slot, offset);
        JavaType declType = lookupDeclaredType(typeEntry, type);
        // 无调试表时参数名为 paramN, 覆写槽生成的是另一个 varN. 不能把新局部变量当作已声明的参数.
        Variable v = new Variable(slot, maxVersion + 1, declType, isParam && lvtEntry != null, slot);
        // 向前传播局部变量表名称以便新版本保留原始参数名.
        // 但是跳过实例方法中的槽位0:'this'仅版本0有效;
        // 对槽位0的写入是一个重用该槽位的不同变量.
        // 使用作用域感知查找.不退回 flat map,
        // 因为 last-wins 会在槽位复用时产生跨作用域的错误命名.
        String lvtName = lvtEntry != null ? lvtEntry.name() : null;
        if (lvtName != null
                && !(slot == 0 && maxVersion > 0 && !method.isStatic())) {
            // slot 0 的保护仅适用于实例方法的 this 槽——
            // 静态方法的 slot 0 是普通局部变量(如 CycleTest.main 的 k)
            v.setName(lvtName);
        } else if (lvtName == null && maxVersion > 0) {
            // 无 LVT 名称的槽位复用:若新写入类型与同槽前一版本不兼容,
            // 说明是源码中不同作用域的两个变量(如 for 迭代器临时变量后
            // 复用同槽位存返回值)。下游多处按 name 追踪声明/提升/赋值,
            // 同名不同型会被误合并——此处分配唯一合成名(varN_version),
            // 使 ExprTranslator 能分别声明两段作用域变量.
            Variable prev = null;
            for (Variable other : variables) {
                if (other.slot() == slot && (prev == null || other.version() > prev.version())) {
                    prev = other;
                }
            }
            if (prev != null && syntheticTypeConflict(prev.type(), declType)) {
                v.setName("var" + slot + "_" + v.version());
            }
        }
        // 泛型局部变量类型(LVTT):如 List<String> items
        // 按已解析的变量名对齐,防止槽位复用误取前一个变量的签名
        String lvttSig = method.lookupVarTypeSignature(slot, offset, lvtName);
        if (lvttSig != null) {
            try {
                JavaType gen = SignatureParser.parseGenericType(lvttSig);
                if (gen != null) {
                    v.setGenericType(gen);
                }
            } catch (Exception ignored) {
                // 签名解析失败——回退到擦除类型
            }
        }
        // 局部变量上的 JSR-308 类型注解(0x40/0x41):
        // 按 LVT 表索引 + (slot, pc 窗口, 名称) 对齐,防槽位复用误配
        List<TypeAnnotationEntry> varTypeAnns
                = method.lookupVarTypeAnnotations(slot, offset, v.name());
        if (!varTypeAnns.isEmpty()) {
            v.setTypeAnnotations(varTypeAnns);
        }
        variables.add(v);
        return v;
    }

    /**
     * 获取指定槽位最新版本的变量(用于LOAD指令).
     * 如果尚无该槽位的变量,则创建版本0的新变量,并应用局部变量表名称.
     */
    static Variable lookupReadVar(List<Variable> variables, int slot, JavaType type,
                                  int offset, MethodModel method) {
        Variable latest = null;
        for (Variable v : variables) {
            if (v.slot() == slot && (latest == null || v.version() > latest.version())) {
                latest = v;
            }
        }
        if (latest != null) {
            return latest;
        }
        // 首次访问:创建版本0.
        // 使用作用域感知查找.不退回 flat map 以免槽位复用时的跨作用域错误命名.
        Variable v = new Variable(slot, 0, type, false, slot);
        String lvtName = method.lookupVarName(slot, offset);
        if (lvtName != null) {
            v.setName(lvtName);
        }
        variables.add(v);
        return v;
    }

    /**
     * 按 STORE 偏移量查找槽位对应的 LVT 条目(作用域感知).
     *
     * <p>选择规则与 {@link MethodModel#lookupVarName} 完全一致:
     * 先精确作用域覆盖,再 (pc, pc+4] 窗口(条目 startPc 指向 STORE 之后),
     * 最后回退到 startPc<=pc 的最近条目.返回的条目同时携带变量名与
     * 声明类型描述符,保证名称与类型来自同一条目,槽位复用时不串味.</p>
     */
    private static LocalVariableEntry lookupVarEntry(MethodModel method, int slot, int pc) {
        for (LocalVariableEntry entry : method.localVarEntries()) {
            if (entry.slot() == slot && entry.covers(pc)) {
                return entry;
            }
        }
        LocalVariableEntry windowBest = null;
        for (LocalVariableEntry entry : method.localVarEntries()) {
            if (entry.slot() == slot && entry.startPc() > pc && entry.startPc() <= pc + 4
                    && (windowBest == null || entry.startPc() < windowBest.startPc())) {
                windowBest = entry;
            }
        }
        if (windowBest != null) {
            return windowBest;
        }
        // 不再回退到已结束作用域的条目(槽位复用场景下会误用前一个变量的名字).
        return null;
    }

    /**
     * 按 STORE 偏移量查找槽位对应 LVT 条目中"可靠的声明类型"来源.
     *
     * <p>仅接受两种可靠匹配(与 {@link #lookupVarEntry} 的前两阶段相同):
     * <ul>
     *   <li>确切作用域覆盖:条目 {@code covers(pc)},变量当前就在作用域内;</li>
     *   <li>(pc, pc+4] 窗口:条目 startPc 指向 STORE 之后的首条指令
     *       (JVMS 规定),即本次 STORE 正是该变量的首次定义.</li>
     * </ul>
     * 不采用 {@code startPc <= pc} 的回退——槽位复用时回退可能命中
     * 已结束作用域的前一个变量,其声明类型不是本次写入变量的类型
     * (例如 instanceof 模式变量 s 与 switch 判别式共享槽位).</p>
     */
    private static LocalVariableEntry lookupTypeEntry(MethodModel method, int slot, int pc) {
        for (LocalVariableEntry entry : method.localVarEntries()) {
            if (entry.slot() == slot && entry.covers(pc)) {
                return entry;
            }
        }
        LocalVariableEntry windowBest = null;
        for (LocalVariableEntry entry : method.localVarEntries()) {
            if (entry.slot() == slot && entry.startPc() > pc && entry.startPc() <= pc + 4
                    && (windowBest == null || entry.startPc() < windowBest.startPc())) {
                windowBest = entry;
            }
        }
        return windowBest;
    }

    /**
     * 从 LVT 条目解析变量的声明类型描述符(LocalVariableTable 的 typeDesc).
     *
     * <p>有 LVT 时优先采用 LVT 声明的类型——修复"变量声明类型收窄":
     * {@code Object o = new ArrayList()} 此前用被存值 {@code ArrayList} 作为
     * 变量类型,现改为 LVT 声明的 {@code Object}.无 LVT(无调试信息)或
     * 描述符解析失败时回退到被存值类型 {@code fallback}.</p>
     */
    private static JavaType lookupDeclaredType(LocalVariableEntry entry, JavaType fallback) {
        if (entry == null || entry.typeDesc() == null) {
            return fallback;
        }
        try {
            JavaType declared = TypeResolver.parseFieldType(entry.typeDesc());
            if (declared != null) {
                // 泛型擦除恢复:LVT 声明为 Object 但被存值携带类型变量
                // (如泛型接口 get 返回 V),Object 只是类型变量的擦除——
                // 采用被存值类型,还原 "V existing = this.get(key)" 的声明,
                // 否则三元返回结果 Object 无法赋给 V(编译失败).
                // 不误伤普通 "Object o = new ArrayList()"(值类型无类型变量,
                // 保持 LVT 的 Object,即 P0 收窄修复的行为).
                if (isObject(declared)
                        && GenericMethodResolver.containsTypeVariable(fallback)) {
                    return fallback;
                }
                return declared;
            }
            return fallback;
        } catch (Exception ignored) {
            return fallback;
        }
    }

    /** 是否为裸 {@code java.lang.Object}(类型擦除的记号). */
    private static boolean isObject(JavaType t) {
        return t.kind() == TypeKind.CLASS
                && "java/lang/Object".equals(t.internalName());
    }

    /** 无 LVT 合成变量复用同槽位时,新旧类型是否明显不兼容(视为不同变量). */
    private static boolean syntheticTypeConflict(JavaType a, JavaType b) {
        if (a == null || b == null) {
            return false;
        }
        if (a.kind() != b.kind()) {
            return true;
        }
        if (a.kind() == TypeKind.ARRAY) {
            return !java.util.Objects.equals(a.descriptor(), b.descriptor());
        }
        if (a.kind() == TypeKind.CLASS) {
            String ai = a.internalName();
            String bi = b.internalName();
            if (ai == null || bi == null || ai.equals(bi)) {
                return false;
            }
            // Object/接口等宽化赋值常见于同一源码变量重新赋值,保守不拆名
            if ("java/lang/Object".equals(ai) || "java/lang/Object".equals(bi)) {
                return false;
            }
            return true;
        }
        return false;
    }

    // 无调试表时, 显式 null 在局部 PHI 或异常保存槽中没有具体类型. 不让它连接两段无关生命周期.
    static void resolveNullableLocals(LinearIr ir) {
        if (ir.instructions().stream().noneMatch(VariableFactory::nullStore)) {
            return;
        }
        var graph = ir.controlFlowGraph();
        Map<Integer, BasicBlock> blocks = new HashMap<>();
        graph.blocks().forEach(block -> blocks.put(block.id(), block));
        Map<Integer, List<IrInstruction>> stores = new HashMap<>();
        for (var insn : ir.instructions()) {
            if (insn.opcode() == IrOpcode.STORE && insn.operands().getFirst() instanceof Variable v) {
                stores.computeIfAbsent(v.slot(), ignored -> new ArrayList<>()).add(insn);
            }
        }
        for (var writes : stores.values()) {
            for (int i = 0; i < writes.size(); i++) {
                if (!nullStore(writes.get(i))) {
                    continue;
                }
                // 遍历顺序不决定 PHI 两臂的角色, 必须核对同一正常汇合点的两条入边.
                var empty = blocks.get(writes.get(i).blockId());
                int other = -1;
                if (i > 0 && siblings(graph, empty, blocks.get(writes.get(i - 1).blockId()))) {
                    other = i - 1;
                } else if (i + 1 < writes.size() && siblings(graph, empty, blocks.get(writes.get(i + 1).blockId()))) {
                    other = i + 1;
                }
                if (other >= 0) {
                    bindNullable(writes, i, other, Math.max(i, other));
                } else if (i > 0 && i + 1 < writes.size() && isSpill(graph, empty, writes.get(i + 1))) {
                    // 异常保存槽的后续同型副本沿用新名, 遇到下一次复用立即停止.
                    int end = i + 1;
                    var type = writes.get(end).resultType();
                    while (end + 1 < writes.size() && type.equals(writes.get(end + 1).resultType())
                            && writes.get(end + 1).operands().getLast() instanceof Variable source
                            && source.slot() >= 0) {
                        end++;
                    }
                    bindNullable(writes, i, i + 1, end);
                }
            }
        }
    }

    // 只修正声明类型和逻辑名, 保留每个 STORE 的独立 SSA 身份和来源.
    private static void bindNullable(List<IrInstruction> writes, int nil, int typed, int end) {
        int start = Math.min(nil, typed);
        var type = writes.get(typed).resultType();
        if ((type.kind() != TypeKind.CLASS && type.kind() != TypeKind.ARRAY)
                || "java/lang/Object".equals(type.internalName())) {
            return;
        }
        var first = (Variable) writes.get(start).operands().getFirst();
        String name = first.name();
        if (start > 0 && syntheticTypeConflict(writes.get(start - 1).resultType(), type)) {
            name = "var" + first.slot() + "_" + first.version();
        }
        for (int j = start; j <= end; j++) {
            var target = (Variable) writes.get(j).operands().getFirst();
            target.setName(name);
            if (j == nil) {
                target.setGenericType(type);
            }
        }
    }

    // 只有真实的 null 常量才能参与空值类型推断, 普通 Object 不能窄化.
    private static boolean nullStore(IrInstruction store) {
        return store.opcode() == IrOpcode.STORE && store.operands().getLast() instanceof InstructionRef ref
                && ref.instruction().opcode() == IrOpcode.CONST
                && ref.instruction().operands().getFirst() instanceof ConstantValue cv && cv.value() == null;
    }

    // 排除异常汇合、回边和方法出口, 以免把互不相干的同槽写入当作条件赋值.
    private static boolean siblings(ControlFlowGraph graph, BasicBlock left, BasicBlock right) {
        if (left == null || right == null || left == right
                || graph.outgoingOf(left).size() != 1 || graph.outgoingOf(right).size() != 1) {
            return false;
        }
        var join = graph.outgoingOf(left).getFirst().target();
        return join != graph.exitBlock() && graph.outgoingOf(right).getFirst().target() == join
                && join.startOffset() > Math.max(left.startOffset(), right.startOffset())
                && graph.incomingOf(join).size() == 2
                && graph.incomingOf(join).stream().noneMatch(e -> e.kind() == EdgeKind.EXCEPTION);
    }

    // 清零块直接进入保护区, 仅在正常出口保存新引用. 不凭相邻版本猜测两个槽的生命周期.
    private static boolean isSpill(ControlFlowGraph graph, BasicBlock init, IrInstruction copy) {
        if (init == null || !(copy.operands().getLast() instanceof Variable source) || source.slot() < 0
                || graph.outgoingOf(init).size() != 1
                || graph.outgoingOf(init).getFirst().kind() != EdgeKind.FALL_THROUGH) {
            return false;
        }
        var protectedBlock = graph.outgoingOf(init).getFirst().target();
        var edges = graph.outgoingOf(protectedBlock);
        return edges.stream().anyMatch(e -> e.kind() == EdgeKind.EXCEPTION)
                && edges.stream().anyMatch(e -> e.kind() == EdgeKind.FALL_THROUGH && e.target().id() == copy.blockId());
    }

    /**
     * 供 {@link IrBuilder#handleStore} 使用:按偏移量解析槽位在 LVT 中声明的类型,
     * 无可靠匹配条目时回退 {@code fallback}.与 {@code createWriteVar} 内部使用的
     * 类型选择规则一致(同一 {@code lookupTypeEntry} 选择逻辑).
     */
    static JavaType lookupDeclaredType(MethodModel method, int slot, int pc, JavaType fallback) {
        return lookupDeclaredType(lookupTypeEntry(method, slot, pc), fallback);
    }
}
