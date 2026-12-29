package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 将分配后的实例字段读取留在构造实参中. 每次读取独占一行, 不提升到分配前. */
record DexConstructorFields(int init, List<Read> fields, List<Integer> moves) {
    // 读出的临时值只能被当前构造调用消费一次.
    record Read(int pc, int slot, String type) {}

    // 构造器内仅依次读取 this 的已初始化单槽字段, 以及随后为连续参数区准备的独立复制.
    static DexConstructorFields read(DexCode code, DexTypedSsa ssa, String owner, DexTypedRegisters slots,
                                     int pc, int end, int receiver, Set<Integer> provenReads) {
        require(code.handlers().isEmpty());
        var words = code.units();
        var reads = new ArrayList<Read>();
        var moves = new ArrayList<Integer>();
        var occupied = new java.util.BitSet();
        occupied.set(receiver);
        slots.invalidate(receiver);
        while (pc + 2 <= end && ((words[pc] & 255) == 0x52 || (words[pc] & 255) == 0x54)) {
            int word = Short.toUnsignedInt(words[pc]);
            int dest = word >>> 8 & 15;
            require(!occupied.get(dest) && slots.read(word >>> 12, "L" + owner + ";").equals("this"));
            var field = code.fields().get(Short.toUnsignedInt(words[pc + 1]));
            // 使用已收敛的必写证明, 不能因为构造器正常返回时已写全就提前读取 final.
            require(field != null && !field.isStatic() && DexTypes.validName(field.name())
                    && field.sourceType().isEmpty() && DexCaptureLayout.iget(field.descriptor()) == (word & 255)
                    && (!field.isFinal() || provenReads.contains(pc)));
            slots.put(dest, field.descriptor(), "\n        this." + field.name());
            reads.add(new Read(pc, dest, field.descriptor()));
            occupied.set(dest);
            pc += 2;
        }
        while (pc < end && ((words[pc] & 255) == 1 || (words[pc] & 255) == 7)) {
            int word = Short.toUnsignedInt(words[pc]);
            require(!occupied.get(word >>> 12) && !occupied.get(word >>> 8 & 15));
            moves.add(pc);
            pc += slots.move(words, pc);
        }
        require(!reads.isEmpty() && pc + 3 <= end);
        int after = pc + 3;
        require(reads.stream().noneMatch(read -> ssa.liveness().isLive(after, read.slot())));
        return new DexConstructorFields(pc, List.copyOf(reads), List.copyOf(moves));
    }

    // 实参按 Java 的从左到右次序求值, 不允许重排, 遗失或重复读取.
    void locate(DexTypedCall call, Map<Integer, Integer> lines, Set<Integer> structural, int line) {
        int index = 0;
        for (var arg : call.arguments()) {
            for (var read : fields) {
                if (read.slot() == arg.slot()) {
                    require(index < fields.size() && fields.get(index).equals(read) && read.type().equals(arg.type()));
                    lines.put(read.pc(), line + ++index);
                }
            }
        }
        require(index == fields.size());
        for (int move : moves) {
            lines.put(move, line);
            structural.add(move);
        }
    }

    // 后续区域不继承延迟求值的源码表达式.
    void discard(DexTypedRegisters slots) {
        fields.forEach(read -> slots.invalidate(read.slot()));
    }
}
