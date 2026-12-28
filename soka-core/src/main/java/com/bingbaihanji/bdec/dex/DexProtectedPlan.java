package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 验证结构化边界. 不是按 try_item 数量生成 try, 而是逐条核对可抛指令的实际分派. */
final class DexProtectedPlan {
    // 已经通过边界验证的原图和到达定义.
    final short[] words;
    final Map<Integer, DexExceptionGraph.Node> nodes = new HashMap<>();
    final DexProtectedValues values;
    final List<DexCatchArms.Arm> arms;
    final DexCleanupRegion cleanup;
    final List<DexCleanupRegion> monitors;
    final DexFinallyStack stack;
    final DexResourceStack resources;
    final List<DexFrontend.Protection> protections;
    // 无外层 catch 时从入口直接生成正常路径.
    final int start;
    // D8 允许成功和失败共享同一返回语句.
    final int sharedReturn;

    // 结构推断仅用于前向无环子集, 不覆盖普通方法的循环实现.
    DexProtectedPlan(DexCode code, String owner) {
        this(new DexMethodAnalysis(code), owner);
    }

    // 结构化回退和发布校验使用同一张只读图.
    DexProtectedPlan(DexMethodAnalysis analysis, String owner) {
        var code = analysis.code;
        var graph = analysis.graph();
        words = code.units();
        var indexes = new HashMap<Integer, Integer>();
        for (var node : graph.nodes()) {
            indexes.put(node.pc(), indexes.size());
            nodes.put(node.pc(), node);
        }
        indexes.put(words.length, indexes.size());
        protections = code.handlers().stream().map(h -> new DexFrontend.Protection(indexes.get(h.start()),
                indexes.get(h.end()), indexes.get(h.target()), h.type())).toList();
        values = new DexProtectedValues(code, graph, owner);
        arms = DexCatchArms.read(code, graph, values);
        start = code.handlers().stream().filter(h -> h.type() != null).mapToInt(DexCode.Handler::start).min().orElse(0);
        var normal = reachable(0);
        boolean suppressed = nodes.keySet().stream().map(values::call).anyMatch(c -> c != null
                && c.method().owner().equals("java/lang/Throwable") && c.method().name().equals("addSuppressed"));
        resources = suppressed ? DexResourceStack.read(this, graph) : null;
        if (resources != null) {
            require(code.handlers().stream().allMatch(h -> h.type() == null));
            monitors = List.of();
            stack = null;
            cleanup = null;
            sharedReturn = -1;
            return;
        }
        long enters = graph.nodes().stream().filter(n -> op(n.pc()) == 0x1d).count();
        long targets = code.handlers().stream().filter(h -> h.type() == null).map(DexCode.Handler::target).distinct().count();
        long returns = normal.stream().filter(pc -> op(pc) == 0x0f).count();
        if (arms.isEmpty() && (enters > 1 || targets > 1 || enters == 0 && targets == 1 && returns > 1)) {
            require(code.handlers().stream().allMatch(h -> h.type() == null));
            monitors = enters > 0 ? DexNestedMonitors.read(code, graph, values) : List.of();
            stack = enters == 0 ? DexFinallyStack.read(this, graph, normal) : null;
            cleanup = null;
            sharedReturn = -1;
            return;
        }
        monitors = List.of();
        stack = null;
        cleanup = DexCleanupRegion.read(code, graph, values).orElse(null);
        if (cleanup != null) {
            require(cleanup.start() >= start);
        }
        sharedReturn = verifyArms(code, graph, normal);
        validateDispatch(graph, normal);
    }

    // 验证外层捕获顺序, 不能把未保护的调用或清理失败纳入 catch.
    private void validateDispatch(DexExceptionGraph graph, BitSet normal) {
        var types = arms.stream().map(DexCatchArms.Arm::type).toList();
        boolean covered = false;
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if (!DexExceptionGraph.canThrow(op(pc))) {
                continue;
            }
            if (cleanup != null && pc >= cleanup.start() && pc < cleanup.release()
                    && !(pc == cleanup.start() && cleanup.lock() != null)) {
                require(node.handlers().size() == 1 && node.handlers().getFirst().type() == null
                        && node.handlers().getFirst().target() == cleanup.exceptional().getFirst());
                continue;
            }
            // 平衡的 monitor-exit 只负责解锁. 其自保护尾部由同步识别器验证.
            if (op(pc) == 0x1e && cleanup != null && cleanup.lock() != null) {
                continue;
            }
            boolean outer = pc >= start && (normal.get(pc)
                    || cleanup != null && cleanup.exceptional().contains(pc));
            List<String> actual = node.handlers().stream().map(DexCode.Handler::type).toList();
            require(actual.equals(outer ? types : List.of()));
            covered |= outer && !actual.isEmpty();
        }
        require(arms.isEmpty() || covered);
    }

    // catch 入口只能使用 try 前已赋值的整数和自身定义. 禁止读取折叠分配时跨过的可变槽.
    private int verifyArms(DexCode code, DexExceptionGraph graph, BitSet normal) {
        var available = new BitSet();
        for (int slot = values.firstParameter(); slot < code.registers(); slot++) {
            if (values.needsInput(slot)) {
                available.set(slot);
            }
        }
        for (var node : graph.nodes()) {
            int pc = node.pc();
            if (pc < start) {
                require(node.next().equals(List.of(pc + node.width())) && op(pc) != 0x1d);
                if (values.writesInt(pc)) {
                    available.set(values.destination(pc));
                }
            }
            if (cleanup != null && cleanup.exceptional().contains(pc) && values.writesInt(pc)) {
                available.clear(values.destination(pc));
            }
            var pair = values.pair(pc);
            if (pair != null) {
                require(pair.allocation() >= start || pair.init() < start);
                // 暂不把保护体内声明的引用提升到 finally 或其后续作用域.
                require(cleanup == null || pair.init() < cleanup.start() || pair.allocation() > cleanup.release());
                for (int offset = pair.allocation() + 2; offset < pc; offset += nodes.get(offset).width()) {
                    if (values.writesInt(offset)) {
                        available.clear(values.destination(offset));
                    }
                }
            }
        }
        int shared = -1;
        for (var arm : arms) {
            var allowed = (BitSet) available.clone();
            for (int pc : arm.prefix()) {
                require(!normal.get(pc));
                if (values.writesInt(pc)) {
                    allowed.clear(values.destination(pc));
                }
            }
            int pc = arm.body();
            if (normal.get(pc)) {
                require(arms.size() == 1 && arm.prefix().isEmpty() && op(pc) == 0x0f && pc > start);
                shared = pc;
            }
            while (true) {
                require(values.readsOnly(pc, allowed));
                var call = values.call(pc);
                if (call != null) {
                    // catch 内不引用仅在 try 内声明的局部对象.
                    require(!call.constructor() && !call.receiver().matches("object[0-9]+")
                            && call.arguments().stream().noneMatch(a -> a.startsWith("object")));
                }
                if (op(pc) == 0x0f) {
                    break;
                }
                if (values.writesInt(pc)) {
                    allowed.set(values.destination(pc));
                }
                require(nodes.get(pc).next().size() == 1);
                pc = nodes.get(pc).next().getFirst();
            }
        }
        return shared;
    }

    // 普通边严格前向, 按地址递增扫描一次即可求出全部可达节点.
    private BitSet reachable(int entry) {
        var seen = new BitSet();
        seen.set(entry);
        for (int pc = entry; pc >= 0; pc = seen.nextSetBit(pc + 1)) {
            nodes.get(pc).next().forEach(seen::set);
        }
        return seen;
    }

    // 首个公共后继是候选汇合点, 后续还必须验证两臂均完整到达该点.
    int join(int first, int second) {
        var both = reachable(first);
        both.and(reachable(second));
        return both.nextSetBit(0);
    }

    // 仅在已验证的节点起点取操作码.
    int op(int pc) {
        return words[pc] & 255;
    }
}
