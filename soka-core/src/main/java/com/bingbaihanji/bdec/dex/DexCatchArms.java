package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** 按异常表顺序合并同一类型的处理器入口, 只消除不影响正文读值的前缀. */
final class DexCatchArms {
    // 不根据 DEX 提供的名字加载类, 只在已知非受检类型间验证捕获顺序.
    private static final List<Class<? extends Throwable>> UNCHECKED = List.of(
            RuntimeException.class, ArithmeticException.class, ArrayStoreException.class, ClassCastException.class,
            IllegalArgumentException.class, NumberFormatException.class, IllegalStateException.class,
            IllegalMonitorStateException.class, IndexOutOfBoundsException.class, ArrayIndexOutOfBoundsException.class,
            StringIndexOutOfBoundsException.class, NegativeArraySizeException.class, NullPointerException.class,
            SecurityException.class, UnsupportedOperationException.class, Error.class, AssertionError.class,
            java.util.concurrent.RejectedExecutionException.class);

    // 复用已验证的普通边和 SSA, 指令与处理器入口均按代码单元地址索引.
    private final short[] words;
    private final DexExceptionGraph.Node[] nodes;
    private final DexProtectedValues values;
    private final int registers;

    /** type 为内部名, prefix 按首次遇到的顺序去重, 不含正文起点 body. */
    record Arm(String type, List<Integer> prefix, int body) {
        // 保留前缀快照, 供后续结构位置映射使用.
        Arm {
            prefix = List.copyOf(prefix);
        }
    }

    // 为所有捕获臂共用一份指令索引.
    private DexCatchArms(DexCode code, DexExceptionGraph graph, DexProtectedValues values) {
        this.values = values;
        registers = code.registers();
        words = code.units();
        nodes = new DexExceptionGraph.Node[words.length];
        for (var node : graph.nodes()) {
            require(node.pc() >= 0 && node.pc() < words.length);
            nodes[node.pc()] = node;
        }
    }

    /** 逐段比较完整的有序类型列表, 不把单独的 catch-all 清理区当作捕获臂. */
    static List<Arm> read(DexCode code, DexExceptionGraph graph, DexProtectedValues values) {
        require(code != null && graph != null && values != null);
        // 建图时已保证同一起点的记录具有相同终点, 且区间互不重叠.
        var groups = new LinkedHashMap<Integer, List<DexCode.Handler>>();
        for (var handler : code.handlers()) {
            if (handler.type() != null) {
                groups.computeIfAbsent(handler.start(), ignored -> new ArrayList<>()).add(handler);
            }
        }
        if (groups.isEmpty()) {
            return List.of();
        }
        var first = groups.firstEntry().getValue();
        checkTypes(first);
        var reader = new DexCatchArms(code, graph, values);
        var arms = new ArrayList<Arm>(first.size());
        for (int i = 0; i < first.size(); i++) {
            String type = first.get(i).type();
            var entries = new LinkedHashSet<Integer>();
            for (var group : groups.values()) {
                require(group.size() == first.size() && type.equals(group.get(i).type()));
                entries.add(group.get(i).target());
            }
            arms.add(reader.arm(type, entries));
        }
        return List.copyOf(arms);
    }

    // Java 不允许重复捕获, 也不允许更早的父类遮蔽当前类型.
    private static void checkTypes(List<DexCode.Handler> handlers) {
        require(handlers.stream().noneMatch(h -> h.type().contains("$") || h.type().equals("java/lang/Exception")));
        checkTyped(handlers);
    }

    // 类型化路径还可表达 Exception 和已验证的 SDK 成员异常.
    static void checkTyped(List<DexCode.Handler> handlers) {
        var previous = new ArrayList<Class<? extends Throwable>>();
        for (var handler : handlers) {
            if ("android/view/WindowManager$BadTokenException".equals(handler.type())) {
                require(previous.stream().noneMatch(parent -> parent.isAssignableFrom(RuntimeException.class)));
                continue;
            }
            Class<? extends Throwable> type = "java/lang/Exception".equals(handler.type()) ? Exception.class
                    : UNCHECKED.stream().filter(c -> c.getName().replace('.', '/').equals(handler.type()))
                    .findFirst().orElseThrow(IllegalArgumentException::new);
            require(previous.stream().noneMatch(parent -> parent.isAssignableFrom(type)));
            previous.add(type);
        }
    }

    // 同一类型的入口可以不同, 但不能仅因正文内容相似就合并不同地址.
    private Arm arm(String type, Set<Integer> entries) {
        var prefix = new LinkedHashSet<Integer>();
        var available = new BitSet(registers);
        available.set(0, registers);
        int body = -1;
        for (int entry : entries) {
            int pc = skipPrefix(entry, prefix, available);
            require(body < 0 || body == pc);
            body = pc;
        }
        verifyBody(body, available);
        return new Arm(type, List.copyOf(prefix), body);
    }

    // 只丢弃当前异常的搬运和可追溯到原始形参的整数复制. 局部值即使暂时未读也不猜测.
    private int skipPrefix(int entry, Set<Integer> prefix, BitSet available) {
        int pc = entry;
        while (true) {
            var node = nodeAt(pc);
            switch (words[pc] & 255) {
                case 0, 0x28, 0x29, 0x2a -> { /* nop 和 goto 不改变寄存器. */ }
                case 0x0d -> require(pc == entry);
                case 7, 8, 9 -> require(values.reference(pc, values.source(pc)).equals("caught" + entry));
                case 1, 2, 3 -> {
                    require(values.integer(pc, values.source(pc)).startsWith("p"));
                    available.clear(values.destination(pc));
                }
                default -> {
                    return pc;
                }
            }
            prefix.add(pc);
            pc = next(node);
        }
    }

    // SSA 仅在所有来源为同一原始输入时保留 p 名称. 其他合流会读 v 槽, 不能依赖已删除的写入.
    private void verifyBody(int pc, BitSet available) {
        while (true) {
            var node = nodeAt(pc);
            require(values.readsOnly(pc, available));
            int op = words[pc] & 255;
            if (op == 0x0f) {
                require(node.next().isEmpty());
                return;
            }
            if (op >= 0x12 && op <= 0x15) {
                // 常量定义保留在正文, 后续读取不再依赖同槽的前缀复制.
                available.set(values.destination(pc));
            } else {
                var call = values.call(pc);
                require(call != null && !call.constructor() && node.handlers().isEmpty());
            }
            pc = next(node);
        }
    }

    // 入口和后继必须指向指令起点.
    private DexExceptionGraph.Node nodeAt(int pc) {
        require(pc >= 0 && pc < nodes.length && nodes[pc] != null);
        return nodes[pc];
    }

    // 前缀和正文都只沿唯一的前向普通边前进.
    private static int next(DexExceptionGraph.Node node) {
        require(node.next().size() == 1 && node.next().getFirst() > node.pc());
        return node.next().getFirst();
    }

    // 无法证明等价时拒绝整个方法.
    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException();
        }
    }
}
