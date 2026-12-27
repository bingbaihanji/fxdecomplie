package com.bingbaihanji.bdec.ir;

import com.bingbaihanji.bdec.bytecode.model.LocalVariableEntry;
import com.bingbaihanji.bdec.cfg.BasicBlock;
import com.bingbaihanji.bdec.cfg.ControlFlowGraph;
import com.bingbaihanji.bdec.cfg.EdgeKind;
import com.bingbaihanji.bdec.type.JavaType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按实际读取反向求活跃槽, 再沿定义使用链传播到不动点. 局部 PHI 不占用 JVM 操作数栈. */
final class LocalSsa {
    // 仅为活跃的块入口分配节点, 不构建 blocks * maxLocals 矩阵.
    private record Port(BasicBlock block, int slot, int width) {}

    // 同一入口可被多个 LOAD 或 IINC 引用. 用版本集合保留回边与异常路径的全部来源.
    private static final class LiveIn {
        final LinkedHashSet<Variable> definitions = new LinkedHashSet<>();
        final Set<LiveIn> users = new LinkedHashSet<>();
        final List<IrInstruction> reads = new ArrayList<>();
        int incoming;
        int lastUse = -1;
    }

    private final LinearIr ir;
    private final ControlFlowGraph graph;
    private final PhiTypes types;
    private final Map<Port, LiveIn> live = new LinkedHashMap<>();
    private final ArrayDeque<Port> pending = new ArrayDeque<>();
    private final Map<Port, List<IrInstruction>> writes = new HashMap<>();
    private final Map<Variable, IrInstruction> stores = new LinkedHashMap<>();
    private final Map<Variable, Integer> liveEnds = new HashMap<>();
    private final Map<Integer, Variable> parameters = new HashMap<>();
    private final Map<Variable, Set<JavaType>> expected = new LinkedHashMap<>();
    private final Map<Variable, Variable> parent = new HashMap<>();

    // 每个方法单独分析, 不向下一次反编译传递控制流和类型缓存.
    LocalSsa(LinearIr ir, PhiTypes types) {
        this.ir = ir;
        this.graph = ir.controlFlowGraph();
        this.types = types;
    }

    // 在语义重建及复制传播前绑定读取, 使小方法与禁用可选优化的内部类也有相同语义.
    List<SsaForm.LocalPhi> analyze() {
        index();
        while (!pending.isEmpty()) {
            var port = pending.remove();
            for (var edge : graph.incomingOf(port.block())) {
                connect(live.get(port), new Port(edge.source(), port.slot(), port.width()),
                        edge.kind() == EdgeKind.EXCEPTION);
            }
        }
        propagate();
        bindReads();
        Map<Variable, List<Variable>> webs = new LinkedHashMap<>();
        for (var v : ir.variables()) {
            webs.computeIfAbsent(root(v), ignored -> new ArrayList<>()).add(v);
        }
        var declarations = coalesce(webs);
        List<SsaForm.LocalPhi> phis = new ArrayList<>();
        live.forEach((port, input) -> {
            if (input.incoming > 1 && input.definitions.size() > 1) {
                var type = declarations.get(root(input.definitions.getFirst()));
                if (type != null) {
                    phis.add(new SsaForm.LocalPhi(port.block().id(), port.slot(),
                            List.copyOf(input.definitions), type));
                }
            }
        });
        if (!graph.exceptionRanges().isEmpty() && !phis.isEmpty()) {
            Map<Variable, List<Variable>> merged = new HashMap<>();
            webs.values().stream().filter(web -> web.size() > 1).forEach(web -> {
                for (var v : web) {
                    merged.put(v, web);
                }
            });
            ExceptionSpills.fold(ir, stores, phis, merged);
        }
        return List.copyOf(phis);
    }

    // STORE 只写, IINC 先读后写. 不把跨块传递的栈值重复算作局部槽读取.
    private void index() {
        Set<Integer> wide = new LinkedHashSet<>();
        for (var v : ir.variables()) {
            if (v.type().slotCount() == 2) {
                wide.add(v.slot());
            }
            if (v.version() == 0 && (v.isParameter() || "this".equals(v.name()))) {
                parameters.put(v.slot(), v);
            }
        }
        Map<Integer, BasicBlock> blocks = new HashMap<>();
        graph.blocks().forEach(b -> blocks.put(b.id(), b));
        for (var i : ir.instructions()) {
            var block = blocks.get(i.blockId());
            if (i.opcode() == IrOpcode.LOAD || i.opcode() == IrOpcode.INC) {
                if (i.operands().getFirst() instanceof Variable v && v.slot() >= 0) {
                    var key = new Port(block, v.slot(), v.type().slotCount());
                    if (!writes.containsKey(key)) {
                        demand(key).reads.add(i);
                    } else if (i.opcode() == IrOpcode.INC) {
                        union(v, destination(i));
                    }
                }
            }
            if (i.opcode() == IrOpcode.STORE || i.opcode() == IrOpcode.INC) {
                var target = destination(i);
                stores.put(target, i);
                // 写入 long/double 占用两槽, 覆盖任一半均终止旧宽值的活跃区间.
                int slot = target.slot();
                int end = slot + target.type().slotCount();
                for (int pos = slot; pos < end; pos++) {
                    writes.computeIfAbsent(new Port(block, pos, 1), k -> new ArrayList<>()).add(i);
                }
                for (int pos = slot - 1; pos < end; pos++) {
                    if (wide.contains(pos)) {
                        writes.computeIfAbsent(new Port(block, pos, 2), k -> new ArrayList<>()).add(i);
                    }
                }
            }
        }
    }

    // 取本地写入定义, 区分普通赋值和自增的操作数布局.
    private static Variable destination(IrInstruction i) {
        return (Variable) i.operands().get(i.opcode() == IrOpcode.INC ? 1 : 0);
    }

    // 第一次需求入队, 循环回边只连接已有节点.
    private LiveIn demand(Port key) {
        return live.computeIfAbsent(key, p -> {
            pending.add(p);
            return new LiveIn();
        });
    }

    // 正常边取最后一次定义. 异常边只取可抛出指令之前已完成的写入, 不能直接使用块出口帧.
    private void connect(LiveIn target, Port source, boolean exceptional) {
        var defs = writes.getOrDefault(source, List.of());
        if (source.block() == graph.entryBlock()) {
            var parameter = parameters.get(source.slot());
            if (parameter != null) {
                link(target, source, parameter, -1);
            }
        } else if (!exceptional) {
            link(target, source, defs.isEmpty() ? null : destination(defs.getLast()),
                    2 * source.block().endOffset() + 1);
        } else {
            int cursor = 0;
            int previous = -1;
            for (var instruction : source.block().instructions()) {
                if (!mayThrow(instruction.opcode())) {
                    continue;
                }
                while (cursor < defs.size() && defs.get(cursor).sourceOffset() < instruction.offset()) {
                    cursor++;
                }
                var definition = cursor == 0 ? null : destination(defs.get(cursor - 1));
                if (previous != cursor) {
                    link(target, source, definition, 2 * instruction.offset());
                    previous = cursor;
                } else {
                    extend(source, definition, 2 * instruction.offset());
                }
            }
        }
    }

    // 包括常量解析, 数组访问, 整数除余, 字段和方法解析, 分配, 转型, 监视器及显式抛出.
    private static boolean mayThrow(int op) {
        return op >= 18 && op <= 20 || op >= 46 && op <= 53 || op >= 79 && op <= 86
                || op == 108 || op == 109 || op == 112 || op == 113
                || op >= 178 && op <= 195 || op == 197;
    }

    // 本块没有覆盖时继续向前寻找定义.
    private void link(LiveIn target, Port source, Variable definition, int end) {
        if (definition != null && (definition.slot() != source.slot()
                || definition.type().slotCount() != source.width())) {
            return;
        }
        extend(source, definition, end);
        target.incoming++;
        if (definition == null) {
            demand(source).users.add(target);
        } else {
            target.definitions.add(definition);
        }
    }

    // 异常边只延伸至最后一个实际抛出点的读半步, 不能跨过后续写入.
    private void extend(Port source, Variable definition, int end) {
        if (definition == null) {
            var input = demand(source);
            input.lastUse = Math.max(input.lastUse, end);
        } else if (stores.containsKey(definition)) {
            liveEnds.merge(definition, end, Math::max);
        }
    }

    // 补齐跨块读取和只透传值的无读写块.
    private LocalLifetimes lifetimes() {
        var result = new LocalLifetimes(ir, stores, this::root);
        liveEnds.forEach((v, end) -> result.include(v, stores.get(v).blockId(), end));
        live.forEach((key, node) -> {
            if (node.lastUse >= 0) {
                for (var v : node.definitions) {
                    result.include(v, key.block().id(), node.lastUse);
                }
            }
        });
        return result;
    }

    // 单调传播至稳定, 不依赖基本块遍历顺序或固定迭代次数.
    private void propagate() {
        var queue = new LinkedHashSet<LiveIn>();
        live.values().stream().filter(node -> !node.definitions.isEmpty()).forEach(queue::add);
        while (!queue.isEmpty()) {
            var node = queue.removeFirst();
            for (var user : node.users) {
                if (user != node && user.definitions.addAll(node.definitions)) {
                    queue.add(user);
                }
            }
        }
    }

    // 只替换读快照, 不修改 STORE 目标或其他分支已压栈的旧值.
    private void bindReads() {
        Map<Variable, Variable> replacements = new IdentityHashMap<>();
        Map<Variable, Variable> originals = new HashMap<>();
        ir.variables().forEach(v -> originals.put(v, v));
        for (var i : ir.instructions()) {
            if ((i.opcode() == IrOpcode.LOAD || i.opcode() == IrOpcode.INC)
                    && i.operands().getFirst() instanceof Variable read && originals.containsKey(read)) {
                replacements.put(read, originals.get(read));
            }
        }
        for (var node : live.values()) {
            if (node.definitions.isEmpty() || node.reads.isEmpty()) {
                continue;
            }
            var first = node.definitions.getFirst();
            for (var def : node.definitions) {
                union(first, def);
            }
            for (var read : node.reads) {
                var old = (Variable) read.operands().getFirst();
                if (!node.definitions.contains(old)) {
                    replacements.put(old, first);
                }
                if (read.opcode() == IrOpcode.INC) {
                    union(first, destination(read));
                }
            }
        }
        for (var use : types.uses()) {
            var definition = replacements.getOrDefault(use.read(), use.read());
            expected.computeIfAbsent(root(definition), k -> new LinkedHashSet<>()).add(use.expected());
        }
        if (!replacements.isEmpty()) {
            ir.instructions().forEach(i -> i.bindReads(replacements));
        }
    }

    // 并查集代表同一个必须在源码中合流的变量, 而不是同一物理槽上的所有写入.
    private Variable root(Variable v) {
        while (parent.containsKey(v)) {
            var next = parent.get(v);
            parent.put(v, parent.getOrDefault(next, next));
            v = next;
        }
        return v;
    }

    // 优先保留最早版本, 保证参数名与初始声明稳定.
    private void union(Variable a, Variable b) {
        var left = root(a);
        var right = root(b);
        if (!left.equals(right)) {
            if (left.version() < right.version()) {
                parent.put(right, left);
            } else {
                parent.put(left, right);
            }
        }
    }

    // 跨槽复制保留赋值时刻的值, 只传递来源类型, 不能把两个槽的生命周期合并.
    private Map<Variable, Set<JavaType>> inputTypes(Set<Variable> named) {
        Map<Variable, Set<JavaType>> inputs = new LinkedHashMap<>();
        Map<Variable, Set<Variable>> copies = new HashMap<>();
        Map<Variable, Set<Variable>> origins = new HashMap<>();
        for (var v : ir.variables()) {
            var key = root(v);
            var values = inputs.computeIfAbsent(key, ignored -> new LinkedHashSet<>());
            var store = stores.get(v);
            if (store != null && store.opcode() == IrOpcode.STORE && !named.contains(key)) {
                var rhs = store.operands().getLast();
                if (PhiTypes.isNull(rhs)) {
                    continue;
                }
                // 栈 PHI 早于消费点生成, 擦除为 Object 后仍须用原始各臂参与局部约束求解.
                if (rhs instanceof InstructionRef ref && ref.instruction().opcode() == IrOpcode.PHI
                        && PhiTypes.reference(v.type())) {
                    for (var arm : ref.instruction().operands()) {
                        if (!PhiTypes.isNull(arm)) {
                            values.add(arm.type());
                        }
                    }
                    continue;
                }
                if (rhs instanceof Variable source && source.slot() >= 0 && PhiTypes.reference(source.type())) {
                    var from = root(source);
                    if (!from.equals(key)) {
                        copies.computeIfAbsent(from, ignored -> new LinkedHashSet<>()).add(key);
                        origins.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(from);
                    }
                    continue;
                }
            }
            values.add(v.genericType() != null ? v.genericType() : v.type());
        }
        var queue = new LinkedHashSet<>(copies.keySet());
        while (!queue.isEmpty()) {
            var from = queue.removeFirst();
            for (var to : copies.getOrDefault(from, Set.of())) {
                if (inputs.get(to).addAll(inputs.getOrDefault(from, Set.of()))) {
                    queue.add(to);
                }
            }
        }
        // 声明上界沿复制链反向传播. 仅提示选择已证明的公共类型, 不能凭消费端强行收窄.
        queue.addAll(expected.keySet());
        while (!queue.isEmpty()) {
            var to = queue.removeFirst();
            for (var from : origins.getOrDefault(to, Set.of())) {
                if (expected.computeIfAbsent(from, k -> new LinkedHashSet<>()).addAll(expected.get(to))) {
                    queue.add(from);
                }
            }
        }
        return inputs;
    }

    // 只有整条定义链都能作为布尔量时才将 JVM 的 0/1 还原为 Java boolean.
    private boolean booleanDefinition(Variable value) {
        if (value.type().equals(JavaType.BOOLEAN)) {
            return true;
        }
        var store = stores.get(value);
        if (store == null || store.opcode() != IrOpcode.STORE || !value.type().equals(JavaType.INT)) {
            return false;
        }
        var rhs = store.operands().getLast();
        if (rhs instanceof InstructionRef ref && ref.instruction().opcode() == IrOpcode.CONST) {
            rhs = ref.instruction().operands().getFirst();
        }
        return rhs instanceof ConstantValue c && (Integer.valueOf(0).equals(c.value())
                || Integer.valueOf(1).equals(c.value()));
    }

    // 合流时统一 Java 声明名和类型, 保留原始 SSA 版本及每个具体赋值的类型.
    private Map<Variable, JavaType> coalesce(Map<Variable, List<Variable>> webs) {
        Map<Variable, JavaType> result = new HashMap<>();
        Map<Variable, Set<LocalVariableEntry>> scopes = new HashMap<>();
        if (!ir.method().localVarEntries().isEmpty()) {
            stores.forEach((v, store) -> {
                var entry = VariableFactory.lookupVarEntry(ir.method(), v.slot(), store.sourceOffset());
                if (entry != null) {
                    scopes.computeIfAbsent(root(v), k -> new LinkedHashSet<>()).add(entry);
                }
            });
        }
        var named = scopes.keySet();
        LocalLifetimes intervals = null;
        Map<String, Variable> previousByName = new HashMap<>();
        Set<String> reserved = new LinkedHashSet<>();
        webs.keySet().forEach(v -> reserved.add(v.name()));
        var sources = inputTypes(named);
        for (var first : webs.keySet()) {
            var inputs = sources.get(first);
            var type = inputs.isEmpty() ? first.type() : types.solve(inputs, expected.getOrDefault(first, Set.of()));
            if (!named.contains(first) && expected.getOrDefault(first, Set.of()).equals(Set.of(JavaType.BOOLEAN))
                    && webs.get(first).stream().allMatch(this::booleanDefinition)) {
                type = JavaType.BOOLEAN;
            }
            if (type != null) {
                result.put(first, type);
            }
        }
        // 复制到布尔目标的 0/1 临时量也需满足布尔约束, 但不改变参数和有调试声明的局部量.
        for (var entry : stores.entrySet()) {
            var store = entry.getValue();
            if (store.opcode() == IrOpcode.STORE && store.operands().getLast() instanceof Variable from
                    && JavaType.BOOLEAN.equals(result.get(root(entry.getKey()))) && !named.contains(root(from))
                    && !expected.containsKey(root(from)) && webs.containsKey(root(from))
                    && webs.get(root(from)).stream().allMatch(this::booleanDefinition)) {
                result.put(root(from), JavaType.BOOLEAN);
            }
        }
        CollectionTypes.refine(ir, webs, stores, named, result, this::root);
        for (var web : webs.values()) {
            var first = root(web.getFirst());
            var type = result.get(first);
            if (type == null) {
                continue;
            }
            if ("this".equals(first.name())) {
                continue;
            }
            if (first.isParameter() && first.version() == 0) {
                if (type.descriptor().equals(first.type().descriptor())) {
                    web.forEach(v -> v.bindParameter(first));
                }
                continue;
            }
            String name = first.name();
            boolean debug = named.contains(first);
            var previous = previousByName.put(name, first);
            if (previous != null) {
                if (intervals == null) {
                    intervals = lifetimes();
                }
                boolean conflict = !type.equals(result.get(previous)) || intervals.interferes(previous, first);
                // 同名同槽也可能属于不同词法作用域, 如两段独立 try (R r = ...).
                var priorScopes = scopes.getOrDefault(previous, Set.of());
                // 不同槽上的同名模式绑定可位于互斥 case 中, 不应重命名为合成变量.
                boolean reuse = debug || !priorScopes.isEmpty()
                        ? debug && !priorScopes.isEmpty() && (first.slot() != previous.slot()
                        || scopes.get(first).stream().anyMatch(priorScopes::contains))
                        : intervals.updates(first, previous);
                if (conflict || !reuse) {
                    int suffix = first.version();
                    do {
                        name = first.name() + "_" + suffix++;
                    } while (!reserved.add(name));
                } else {
                    name = previous.name();
                }
            }
            if (debug && name.equals(first.name())) {
                continue;
            }
            for (var v : web) {
                v.setName(name);
                if (!debug && !type.equals(v.type()) && (web.size() > 1 || PhiTypes.reference(type) || type.equals(JavaType.BOOLEAN))) {
                    v.setGenericType(type);
                }
            }
        }
        return result;
    }
}
