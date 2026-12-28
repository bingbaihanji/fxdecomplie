package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

import com.bingbaihanji.bdec.dex.DexExceptionGraph.Node;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** 识别仅包围一次取值调用的多层同步, 按加锁次序保留每次重入. */
final class DexNestedMonitors {
    // 同步块的入口和两个出口.
    private static final int MONITOR_ENTER = 0x1d;
    private static final int MONITOR_EXIT = 0x1e;

    // 禁止实例化.
    private DexNestedMonitors() {
        throw new AssertionError();
    }

    /** 仅在整个方法的正常路径和所有异常臂都匹配时返回外到内的清理区. */
    static List<DexCleanupRegion> read(DexCode code, DexExceptionGraph graph, DexProtectedValues values) {
        require(code != null && graph != null && values != null);
        short[] words = code.units();
        var nodes = graph.nodes();
        int depth = 0;
        while (depth < nodes.size() && (words[nodes.get(depth).pc()] & 255) == MONITOR_ENTER) {
            depth++;
        }
        // 每层占一条加锁, 一条正常解锁和三条异常指令. 其余为调用, 取值和返回.
        int returnIndex = 2 * depth + 2;
        require(depth >= 2 && nodes.size() == returnIndex + 1 + 3 * depth);
        int invoke = nodes.get(depth).pc();
        int result = nodes.get(depth + 1).pc();
        int ret = nodes.get(returnIndex).pc();
        verifyBody(words, values, invoke, result, ret);

        // 用分派入口定位异常臂, 不假设各臂在文件中的排列顺序.
        var arms = new HashMap<Integer, Integer>();
        for (int i = returnIndex + 1; i < nodes.size(); i += 3) {
            arms.put(nodes.get(i).pc(), i);
        }
        var regions = new ArrayList<DexCleanupRegion>(depth);
        int[] owner = new int[words.length];
        int parent = -1;
        for (int i = 0; i < depth; i++) {
            int enter = nodes.get(i).pc();
            int exit = nodes.get(returnIndex - 1 - i).pc();
            // 下一次加锁或最内层调用失败时, 首先释放本层锁.
            int target = dispatch(nodes.get(i + 1));
            Integer arm = arms.remove(target);
            require(arm != null);
            int unlock = nodes.get(arm + 1).pc();
            int rethrow = nodes.get(arm + 2).pc();
            require((words[target] & 255) == 0x0d && (words[rethrow] & 255) == 0x27);
            require((words[exit] & 255) == MONITOR_EXIT && (words[unlock] & 255) == MONITOR_EXIT);
            String lock = values.reference(enter, register(words, enter));
            require(lock.equals(values.reference(exit, register(words, exit))));
            require(lock.equals(values.reference(unlock, register(words, unlock))));
            require(values.reference(rethrow, register(words, rethrow)).equals("caught" + target));

            // 加锁尚未成功时和完成解锁后都只剩父层, 重抛必须继续向父层传播.
            owner[enter] = owner[rethrow] = parent;
            owner[exit] = owner[target] = owner[unlock] = target;
            regions.add(new DexCleanupRegion(enter, exit, exit + 1, List.of(target, unlock, rethrow), lock));
            parent = target;
        }
        owner[invoke] = owner[result] = parent;
        owner[ret] = -1;
        verifyEdges(code, nodes, words, owner);
        return List.copyOf(regions);
    }

    // 调用结果必须直接留在返回槽中, 不接受改用其他整数输入的返回路径.
    private static void verifyBody(short[] words, DexProtectedValues values, int invoke, int result, int ret) {
        require(DexInvokeDecoder.width(words[invoke] & 255) != 0);
        var call = values.call(invoke);
        require(call != null && !call.constructor() && call.method().descriptor().endsWith(")I"));
        require((words[result] & 255) == 0x0a && (words[ret] & 255) == 0x0f);
        require(values.destination(result) == register(words, ret));
    }

    // 原表按当前 pc 描述保护范围, 图中的解锁异常则按推进后的 pc 分派.
    private static void verifyEdges(DexCode code, List<Node> nodes, short[] words, int[] owner) {
        for (var node : nodes) {
            int pc = node.pc();
            int op = words[pc] & 255;
            int next = pc + node.width();
            boolean terminal = op == 0x0f || op == 0x27;
            require(node.next().equals(terminal ? List.of() : List.of(next)));
            int expected = DexExceptionGraph.canThrow(op) ? owner[DexEffects.throwAddress(op, pc, node.width())] : -1;
            require(dispatch(node) == expected);
        }
        // 原表还可能含不产生图边的解锁自保护段. 逐段验明归属, 拒绝无关的 try.
        int index = 0;
        for (var handler : code.handlers()) {
            require(handler.type() == null);
            while (index < nodes.size() && nodes.get(index).pc() < handler.start()) {
                index++;
            }
            boolean throwing = false;
            while (index < nodes.size() && nodes.get(index).pc() < handler.end()) {
                int pc = nodes.get(index++).pc();
                require(owner[pc] == handler.target());
                throwing |= DexExceptionGraph.canThrow(words[pc] & 255);
            }
            require(throwing);
        }
    }

    // 最外层以外只允许唯一的 catch-all, 不合并类型分支或共享清理臂.
    private static int dispatch(Node node) {
        if (node.handlers().isEmpty()) {
            return -1;
        }
        require(node.handlers().size() == 1 && node.handlers().getFirst().type() == null);
        return node.handlers().getFirst().target();
    }

    // monitor, return 和 throw 的单字寄存器均在高字节.
    private static int register(short[] words, int pc) {
        return Short.toUnsignedInt(words[pc]) >>> 8;
    }
}
