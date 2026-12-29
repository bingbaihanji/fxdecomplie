package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.reflect.Modifier;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

/** 仅当构造首参的全部到达定义都能追溯到外围方法的入口 this 时才还原捕获. */
final class DexCaptureSite {
    // 无状态的创建点验证.
    private DexCaptureSite() {
        throw new AssertionError();
    }

    // 验证唯一且可达的分配和构造, 不要求整个外围方法可还原.
    static void verify(DexCode code, DexCode.Method constructor) {
        require(!Modifier.isStatic(code.accessFlags()) && code.inputs() > 0);
        var graph = DexExceptionGraph.read(code);
        var words = code.units();
        // 尾部数组载荷已由建图阶段验证, 不属于可跳入的指令区.
        var last = graph.nodes().getLast();
        var entries = DexConstructorPairs.alternateEntries(code, graph, last.pc() + last.width());
        var writes = new HashMap<Integer, Integer>();
        var wideWrites = new HashSet<Integer>();
        int receiver = -1;
        int site = -1;
        int argument = -1;
        for (var node : graph.nodes()) {
            int pc = node.pc();
            int op = words[pc] & 255;
            int dest = destination(words, pc, code.registers(), wideWrites);
            if (dest >= 0) {
                writes.put(pc, dest);
            }
            if (op == 0x22 && constructor.owner().equals(code.types().get(Short.toUnsignedInt(words[pc + 1])))) {
                require(receiver < 0);
                receiver = dest;
                continue;
            }
            if (op == 0x70 || op == 0x76) {
                var call = DexTypedCall.read(code, words, pc);
                if (constructor.owner().equals(call.method().owner())) {
                    require(site < 0 && receiver >= 0 && !entries.get(pc) && call.receiver() == receiver
                            && "<init>".equals(call.method().name()) && !call.arguments().isEmpty()
                            && constructor.descriptor().equals(call.method().descriptor()));
                    site = pc;
                    argument = call.arguments().getFirst().slot();
                }
            }
            if (receiver >= 0 && site < 0) {
                // 未初始化对象不能被复制或覆盖, 也不能从分支或异常处理器绕过分配.
                require(!entries.get(pc) && (op == 0 || op >= 7 && op <= 9
                        && dest != receiver && objectSource(words, pc) != receiver));
            }
        }
        require(site >= 0);
        var ssa = DexExceptionSsa.analyzeWide(graph, code.registers(), code.inputs(), writes, wideWrites, Set.of());
        verifyOrigin(words, ssa, site, argument, code.registers() - code.inputs());
    }

    // 在每个复制点读取写前定义. 回边只展开一次, 且必须找到真实的入口来源.
    private static void verifyOrigin(short[] words, DexExceptionSsa ssa, int site, int argument, int self) {
        var pending = new LinkedHashSet<>(ssa.sources(site, argument));
        var visited = new BitSet(words.length);
        boolean found = false;
        while (!pending.isEmpty()) {
            int source = pending.removeFirst();
            if (source < 0) {
                require(source == -1 - self);
                found = true;
            } else if (!visited.get(source)) {
                visited.set(source);
                pending.addAll(ssa.sources(source, objectSource(words, source)));
            }
        }
        require(found);
    }

    // 只有 move-object, move-object/from16 和 move-object/16 可以传递对象身份.
    private static int objectSource(short[] words, int pc) {
        return switch (words[pc] & 255) {
            case 7 -> Short.toUnsignedInt(words[pc]) >>> 12;
            case 8 -> Short.toUnsignedInt(words[pc + 1]);
            case 9 -> Short.toUnsignedInt(words[pc + 2]);
            default -> throw new IllegalArgumentException();
        };
    }

    // 图已校验操作数边界. 仅记录实际写入的首槽和宽写地址, 未建模格式一律拒绝.
    private static int destination(short[] words, int pc, int registers, Set<Integer> wideWrites) {
        int op = words[pc] & 255;
        int a = Short.toUnsignedInt(words[pc]) >>> 8;
        if (DexNumeric.width(op) != 0) {
            var numeric = DexNumeric.read(words, pc, registers);
            if (DexTypedRegisters.width(numeric.result()) == 2) {
                wideWrites.add(pc);
            }
            return numeric.dest();
        }
        if (DexIntDecoder.literalOp(op)) {
            return DexIntDecoder.literal(words, pc).dest();
        }
        // 数组和字段存储只读取值槽, 调用和 filled-new-array 的结果由后续指令接收.
        if (op == 0 || op >= 0x0e && op <= 0x11 || op == 0x1d || op == 0x1e || op >= 0x24 && op <= 0x2a
                || DexCondition.supports(op) || op >= 0x4b && op <= 0x51 || op >= 0x59 && op <= 0x5f
                || op >= 0x67 && op <= 0x6d || DexInvokeDecoder.typedWidth(op) != 0) {
            return -1;
        }
        if (op >= 4 && op <= 6 || op == 0x0b || op >= 0x16 && op <= 0x19 || op == 0x45 || op == 0x53 || op == 0x61) {
            wideWrites.add(pc);
        }
        if (DexFloatCompare.supports(op) || op >= 0x44 && op <= 0x4a || op >= 0x60 && op <= 0x66) {
            return a;
        }
        return switch (op) {
            case 1, 4, 7, 0x12, 0x20, 0x21, 0x23, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58 -> a & 15;
            case 2, 5, 8, 0x0a, 0x0b, 0x0c, 0x0d, 0x13, 0x14, 0x15, 0x16, 0x17, 0x18, 0x19,
                    0x1a, 0x1b, 0x1c, 0x1f, 0x22 -> a;
            case 3, 6, 9 -> Short.toUnsignedInt(words[pc + 1]);
            default -> throw new IllegalArgumentException();
        };
    }
}
