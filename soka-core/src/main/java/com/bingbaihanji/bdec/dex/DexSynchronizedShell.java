package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import com.bingbaihanji.bdec.dex.DexExceptionGraph.Node;

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.HashSet;
import java.util.Set;

/** 在原始指令图上证明同步方法的正常出口和共享异常释放尾. */
final class DexSynchronizedShell {
    // 禁止实例化.
    private DexSynchronizedShell() {
        throw new AssertionError();
    }

    // 第一个解锁之后必须紧接唯一正常返回, 后面只允许有可证明的清理路径.
    static int verify(DexMethodAnalysis original, short[] words, int start, int lock) {
        var nodes = original.graph().nodes();
        var at = new Node[words.length];
        int end = -1;
        for (var node : nodes) {
            at[node.pc()] = node;
            if (end < 0 && (words[node.pc()] & 255) == 0x1e) {
                end = node.pc();
            }
        }
        require(end >= start && words[end] == (short) (lock << 8 | 0x1e));
        int ret = words[end + 1] & 255;
        require(ret >= 0x0e && ret <= 0x11 && nodes.getLast().pc() + nodes.getLast().width() == words.length);

        var covered = new BitSet();
        var entries = verifyBody(at, words, start, end, covered);
        int release = -1;
        for (int entry : entries) {
            require(entry > end + 1 && (words[entry] & 255) == 0x0d);
            int exit = verifyRethrow(at, words, entry, end, lock, covered);
            require(release < 0 || release == exit);
            release = exit;
        }
        // D8 可单独保护异常解锁本身, 但推进后的抛错地址和重抛均不能重新进入清理.
        for (var handler : original.code.handlers()) {
            require(handler.type() == null && entries.contains(handler.target())
                    && handler.start() >= start && handler.end() <= release + 1);
        }
        for (var node : nodes) {
            require(node.pc() < start || node.pc() == end + 1 || covered.get(node.pc()));
        }
        return end;
    }

    // 从锁内入口遍历所有正常边, 不准重入加锁点, 绕过解锁返回或跳进异常尾.
    private static Set<Integer> verifyBody(Node[] at, short[] words, int start, int end, BitSet covered) {
        var entries = new HashSet<Integer>();
        var pending = new ArrayDeque<Integer>();
        pending.add(start);
        while (!pending.isEmpty()) {
            int pc = pending.removeFirst();
            require(pc >= start && pc <= end);
            if (covered.get(pc)) {
                continue;
            }
            covered.set(pc);
            if (pc == end) {
                // 纯计算正文可能只有正常解锁的异常边. 按图中已推进的抛错地址核验其清理入口.
                for (var handler : at[pc].handlers()) {
                    entries.add(handler.target());
                }
                continue;
            }
            var node = at[pc];
            int op = words[pc] & 255;
            require(op != 0x1d && op != 0x0d && !node.next().isEmpty());
            if (DexExceptionGraph.canThrow(op)) {
                require(node.handlers().size() == 1);
                entries.add(node.handlers().getFirst().target());
            }
            pending.addAll(node.next());
        }
        require(covered.get(end));
        return entries;
    }

    // 每个入口独立跟踪异常槽, 即使路径已汇合也不能沿用其他入口的异常身份.
    private static int verifyRethrow(Node[] at, short[] words, int entry, int end, int lock, BitSet covered) {
        int exception = Short.toUnsignedInt(words[entry]) >>> 8;
        require(exception != lock);
        var path = new BitSet();
        path.set(entry);
        int pc = entry + 1;
        while (true) {
            require(pc > end + 1 && !path.get(pc));
            path.set(pc);
            int word = Short.toUnsignedInt(words[pc]);
            int op = word & 255;
            if (op == 0x1e) {
                require(words[pc] == words[end] && words[pc + 1] == (short) (exception << 8 | 0x27));
                path.set(pc + 1);
                covered.or(path);
                return pc;
            }
            if (op == 0x07) {
                // 允许复制锁到无用槽或转移异常, 不接受未知来源及覆盖锁或异常的写入.
                int from = word >>> 12;
                int to = (word >>> 8) & 15;
                require(to != lock && (from == exception || from == lock && to != exception));
                if (from == exception) {
                    exception = to;
                }
            } else {
                require(op >= 0x28 && op <= 0x2a);
            }
            pc = at[pc].next().getFirst();
        }
    }
}
