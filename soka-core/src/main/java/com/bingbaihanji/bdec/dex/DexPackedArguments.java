package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntUnaryOperator;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 按原始槽位重建数值实参和最后一次静态引用读取. 只允许共享不抛异常的整数表达式. */
record DexPackedArguments(int init, int field, DexStaticAccess access, List<Integer> folded, BitSet written) {
    // 只在连续的数值指令和单槽常量后寻找 sget-object, 不越过调用或把操作数当成指令.
    static int referenceAfterNumbers(short[] words, int pc, int end) {
        while (pc < end) {
            int op = words[pc] & 255;
            if (op == 0x62) {
                return pc;
            }
            int width = op >= 0x12 && op <= 0x15 ? DexIntDecoder.width(op) : DexNumeric.width(op);
            if (width == 0) {
                break;
            }
            pc += width;
        }
        return -1;
    }

    // 只有不会抛出且不含调用的整数运算才允许多个参数共享. 限制展开长度以防重复平方式增长.
    private static int pureInteger(short[] words, int pc, int registers, DexTypedRegisters slots) {
        int op = words[pc] & 255;
        require(DexEffects.of(op).discardable());
        var math = DexNumeric.read(words, pc, registers);
        require(math.input().equals("I") && math.result().equals("I"));
        String value = math.expression(slots);
        require(value.length() <= 1024);
        slots.put(math.dest(), "I", value);
        return math.width();
    }

    // 分配后的唯一可观察操作是末尾静态引用读取. 读取后仅允许无异常的常量和数值槽复制.
    static DexPackedArguments read(DexCode code, DexTypedSsa ssa, DexTypedRegisters slots, int start, int field,
                                   int end, int receiver, IntUnaryOperator constant) {
        var words = code.units();
        var folded = new ArrayList<Integer>();
        var access = ssa.staticAccess(field);
        require(access != null && !access.store() && !access.local() && access.field().isFinal()
                && !access.field().isVolatile() && access.field().sourceType().isEmpty());
        slots.invalidate(receiver);
        int at = start;
        while (at < end) {
            int op = words[at] & 255;
            if (op == 0x70 || op == 0x76) {
                break;
            }
            require(!ssa.writesSlot(at, receiver));
            if (at == field) {
                // 初始化类或读取引用都不能提前到 new 前面. 独占源码行且禁止后续复制或覆盖.
                slots.put(access.slot(), access.field().descriptor(), access.qualifier() + "." + access.field().name());
                at += 2;
                continue;
            }
            require(DexEffects.of(op).discardable() && (at < field || !ssa.writesSlot(at, access.slot())));
            folded.add(at);
            if (op >= 0x12 && op <= 0x15) {
                at += constant.applyAsInt(at);
            } else if (at < field) {
                at += pureInteger(words, at, code.registers(), slots);
            } else {
                require(op >= 1 && op <= 3);
                at += slots.move(words, at);
            }
        }
        require(at + 3 <= end);
        var written = ssa.overwritten(start, at);
        require(!ssa.liveness().intersects(at + 3, written));
        return new DexPackedArguments(at, field, access, List.copyOf(folded), written);
    }

    // 在构造器原型和单次消费均被证明后登记行号. 静态引用独占精确行.
    void locate(DexTypedCall call, Map<Integer, Integer> lines, Set<Integer> structural, int line) {
        require(!DexConstructorBridge.hasMarker(call.method().descriptor()) && !call.arguments().isEmpty());
        var last = call.arguments().getLast();
        require(last.slot() == access.slot() && last.type().equals(access.field().descriptor()));
        // 前面的实参只接受单槽数值, 不允许通过引用别名重复消费静态字段.
        for (int i = 0; i < call.arguments().size() - 1; i++) {
            var arg = call.arguments().get(i);
            require(arg.slot() != access.slot() && (arg.type().equals("I") || arg.type().equals("F")));
        }
        lines.put(field, line + 1);
        for (int pc : folded) {
            lines.put(pc, line);
            structural.add(pc);
        }
    }
}
