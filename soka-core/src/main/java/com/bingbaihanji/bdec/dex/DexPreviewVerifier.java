package com.bingbaihanji.bdec.dex;

import java.lang.constant.MethodTypeDesc;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 发射器之外的发布校验. 只依赖原始指令图和最终片段, 不从源码文本猜测指令边界. */
final class DexPreviewVerifier {
    private DexPreviewVerifier() {
        throw new AssertionError();
    }

    // 地址集合必须与可执行指令一一对应, 排除操作数, 对齐填充和数组载荷.
    static void verify(DexMethodAnalysis analysis, DexFrontend.Preview preview) {
        var nodes = analysis.publicationGraph().nodes();
        var code = analysis.code;
        require(!Thread.currentThread().isInterrupted() && !nodes.isEmpty() && nodes.size() == preview.lines().size());
        require(preview.source().length() <= 1_048_576 && !preview.source().isBlank());
        int count = (int) preview.source().lines().count();
        short[] words = code.units();
        var exact = new HashMap<Integer, Integer>();
        int previous = -1;
        for (var node : nodes) {
            int pc = node.pc();
            int line = preview.lines().getOrDefault(pc, 0);
            require(line > 0 && line <= count);
            int op = words[pc] & 255;
            if (op >= 0x0a && op <= 0x0c) {
                // 唯一允许共用精确行的是同一求值单元的生产者和结果.
                require(previous >= 0 && previous + 3 == pc && !preview.structural().contains(pc)
                        && !preview.structural().contains(previous) && preview.lines().get(previous) == line);
                verifyResult(words, previous, op, code);
            } else if (!preview.structural().contains(pc)) {
                require(exact.putIfAbsent(line, pc) == null);
            }
            previous = pc;
        }
        verifyEffects(words, code, preview, exact);
        verifyHandlers(code.handlers(), nodes, preview, words.length);
    }

    // 数组构造只产生引用, 方法返回值按真实声明区分单槽, 双槽和对象.
    private static void verifyResult(short[] words, int pc, int result, DexCode code) {
        int op = words[pc] & 255;
        if (DexFilledArray.supports(op)) {
            require(result == 0x0c);
            return;
        }
        var method = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
        require(DexInvokeDecoder.typedWidth(op) == 3 && method != null);
        char type = MethodTypeDesc.ofDescriptor(method.descriptor()).returnType().descriptorString().charAt(0);
        int expected = switch (type) {
            case 'V' -> throw new IllegalArgumentException();
            case 'J', 'D' -> 0x0b;
            case 'L', '[' -> 0x0c;
            default -> 0x0a;
        };
        require(result == expected);
    }

    // 结构标记不能用来吞掉独立写入或调用. 共享清理副本须能追溯到同一目标的真实调用.
    private static void verifyEffects(short[] words, DexCode code, DexFrontend.Preview preview,
                                      Map<Integer, Integer> exact) {
        var copies = new HashSet<Short>();
        // 多个出口可能共同实现同一条 finally 语句, 此时不能指定其中一个副本为唯一精确来源.
        record Cleanup(short method, int line) {}
        var shared = new HashSet<Cleanup>();
        var repeated = new HashSet<Cleanup>();
        for (int pc : preview.structural()) {
            int op = words[pc] & 255;
            var effect = DexEffects.of(op);
            int line = preview.lines().get(pc);
            int anchor = exact.getOrDefault(line, -1);
            int source = anchor < 0 ? -1 : words[anchor] & 255;
            if (effect.fieldWrite()) {
                // 非静态成员构造器首条指令保存外围实例, 已由创建点及成员注解证明.
                require(pc == 0 && line == 1 && op == 0x5b && (code.accessFlags() & DexMemberFlags.ACC_CONSTRUCTOR) != 0);
            } else if (effect == DexEffects.ARRAY_WRITE) {
                require(op == 0x26 && source == 0x23);
            } else if (DexInvokeDecoder.typedWidth(op) != 0) {
                // 合并构造和抛出时保留 throw 的精确来源. 清理调用不能随意挂在返回或计算行上.
                if (source == 0x27 && pc < anchor
                        && DexThrowTail.foldedCall(code.methods().get(Short.toUnsignedInt(words[pc + 1])), op)) {
                    continue;
                }
                require(!code.handlers().isEmpty());
                var copy = new Cleanup(words[pc + 1], line);
                if (!shared.add(copy)) {
                    repeated.add(copy);
                }
            }
        }
        shared.removeAll(repeated);
        shared.forEach(copy -> copies.add(copy.method()));
        if (!copies.isEmpty()) {
            for (int pc : preview.lines().keySet()) {
                if (!preview.structural().contains(pc) && DexInvokeDecoder.typedWidth(words[pc] & 255) != 0) {
                    copies.remove(words[pc + 1]);
                }
            }
            require(copies.isEmpty());
        }
    }

    // 异常表保留声明顺序及半开区间, 由原始地址独立转换为宿主使用的指令序号.
    private static void verifyHandlers(List<DexCode.Handler> handlers, List<DexExceptionGraph.Node> nodes,
                                       DexFrontend.Preview preview, int length) {
        require(handlers.size() == preview.protections().size());
        if (handlers.isEmpty()) {
            return;
        }
        int[] indexes = new int[length + 1];
        for (int i = 0; i < nodes.size(); i++) {
            indexes[nodes.get(i).pc()] = i;
        }
        indexes[length] = nodes.size();
        for (int i = 0; i < handlers.size(); i++) {
            var h = handlers.get(i);
            var expected = new DexFrontend.Protection(indexes[h.start()], indexes[h.end()], indexes[h.target()], h.type());
            require(expected.equals(preview.protections().get(i)));
        }
    }
}
