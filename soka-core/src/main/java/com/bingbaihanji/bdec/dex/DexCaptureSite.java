package com.bingbaihanji.bdec.dex;

import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 只追踪外围方法的 this 槽. 同类型参数, 重写后的输入和无法证明身份的别名都不能当作外围实例. */
final class DexCaptureSite {
    // 无状态的创建点验证.
    private DexCaptureSite() {
        throw new AssertionError();
    }

    // 仅接受唯一且可达的相邻分配和构造, 不要求整个外围方法可还原.
    static void verify(DexCode code, DexCode.Method constructor) {
        require(!Modifier.isStatic(code.accessFlags()) && code.inputs() > 0);
        var graph = DexExceptionGraph.read(code);
        var words = code.units();
        var entries = DexConstructorPairs.alternateEntries(code, graph, words.length);
        var writes = new HashMap<Integer, Integer>();
        int self = code.registers() - code.inputs();
        int allocation = -1;
        int site = -1;
        for (var node : graph.nodes()) {
            int pc = node.pc();
            int op = words[pc] & 255;
            if (op == 0x22 && constructor.owner().equals(code.types().get(Short.toUnsignedInt(words[pc + 1])))) {
                require(allocation < 0);
                allocation = pc;
            }
            if (op == 0x70 || op == 0x76) {
                var call = DexTypedCall.read(code, words, pc);
                if (constructor.owner().equals(call.method().owner())) {
                    require(site < 0 && allocation >= 0 && allocation + 2 == pc && !entries.get(pc)
                            && call.method().name().equals("<init>") && constructor.descriptor().equals(call.method().descriptor())
                            && call.receiver() == Short.toUnsignedInt(words[allocation]) >>> 8 && !call.arguments().isEmpty()
                            && call.arguments().getFirst().slot() == self);
                    site = pc;
                }
            }
            if (mayOverwrite(words, pc, self)) {
                // 将可能覆盖 this 的指令投影到单槽 SSA, 正常边取写后值, 异常边保留写前值.
                writes.put(pc, 0);
            }
        }
        require(site >= 0 && DexExceptionSsa.analyze(graph, 1, 1, writes).sources(site, 0).equals(Set.of(-1)));
    }

    // 只放行确定不写目标槽的指令. 未建模指令和宽写入按可能覆盖处理.
    private static boolean mayOverwrite(short[] words, int pc, int self) {
        int op = words[pc] & 255;
        int a = Short.toUnsignedInt(words[pc]) >>> 8;
        if (op == 0 || op >= 0x0e && op <= 0x11 || op >= 0x27 && op <= 0x2a || DexCondition.supports(op)
                || op >= 0x59 && op <= 0x5f || op >= 0x67 && op <= 0x6d || DexInvokeDecoder.typedWidth(op) != 0) {
            return false;
        }
        return switch (op) {
            case 1, 7, 0x12, 0x52, 0x54, 0x55, 0x56, 0x57, 0x58 -> (a & 15) == self;
            case 2, 8, 0xa, 0xc, 0xd, 0x13, 0x14, 0x15, 0x1a, 0x1c, 0x1f, 0x22, 0x60, 0x62,
                    0x63, 0x64, 0x65, 0x66 -> a == self;
            default -> true;
        };
    }
}
