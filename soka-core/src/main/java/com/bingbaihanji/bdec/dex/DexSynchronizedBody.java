package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_SYNCHRONIZED;
import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/** 将已核准的同步外壳折叠为方法修饰符, 在普通方法发射后恢复原始指令映射. */
record DexSynchronizedBody(DexMethodAnalysis analysis, DexMethodAnalysis original, int start, int end) {
    // 只接受实例的 this 或静态方法声明类的字面量, 不能从其他锁推断同步声明.
    static DexSynchronizedBody read(DexMethodAnalysis original, String owner, String descriptor,
                                    DexWorkspace workspace) {
        var code = original.code;
        var words = code.units();
        boolean statik = Modifier.isStatic(code.accessFlags());
        int enter = statik ? 2 : 0;
        int start = enter + 1;
        require(words.length >= start + 2 && (words[enter] & 255) == 0x1d);
        int lock = Short.toUnsignedInt(words[enter]) >>> 8;
        int first = code.registers() - code.inputs();
        if (statik) {
            require(lock < first && words[0] == (short) (lock << 8 | 0x1c)
                    && owner.equals(code.types().get(Short.toUnsignedInt(words[1]))));
        } else {
            require(code.inputs() > 0 && lock == first);
        }
        int end = DexSynchronizedShell.verify(original, words, start, lock);

        // 将唯一正常解锁原位换成其后的返回, 包括跳到解锁点的边在内都无需修改相对位移.
        var body = Arrays.copyOfRange(words, start, end + 1);
        body[body.length - 1] = words[end + 1];
        int flags = (code.accessFlags() & ~DexMemberFlags.ACC_DECLARED_SYNCHRONIZED) | ACC_SYNCHRONIZED;
        var inner = new DexCode(flags, code.registers(), code.inputs(), body, code.fields(), code.methods(),
                code.outputs(), List.of(), code.types(), code.parameterNames(), code.strings(), code.fieldRefs(),
                code.exceptions(), code.signature());
        var analysis = new DexMethodAnalysis(inner);
        // 根据实际定义检查锁槽, 宽写入的高位也不能覆盖它.
        var ssa = analysis.prepareTypedSsa(owner, MethodTypeDesc.ofDescriptor(descriptor), workspace);
        for (var node : analysis.graph().nodes()) {
            require(!ssa.writesSlot(node.pc(), lock));
        }
        return new DexSynchronizedBody(analysis, original, start, end);
    }

    // 外壳定位到方法头, 正常返回定位到原 monitor-exit 之后.
    DexFrontend.Preview restore(DexFrontend.Preview preview) {
        var indexes = new HashMap<Integer, Integer>();
        var lines = new HashMap<Integer, Integer>();
        var structural = new HashSet<Integer>();
        for (var node : original.graph().nodes()) {
            int pc = node.pc();
            indexes.put(pc, indexes.size());
            if (pc < start || pc == end || pc > end + 1) {
                lines.put(pc, 1);
                structural.add(pc);
            } else {
                int inner = pc == end + 1 ? end - start : pc - start;
                require(preview.lines().containsKey(inner));
                lines.put(pc, preview.lines().get(inner));
                if (preview.structural().contains(inner)) {
                    structural.add(pc);
                }
            }
        }
        var protections = original.code.handlers().stream().map(h -> new DexFrontend.Protection(
                indexes.get(h.start()), indexes.get(h.end()), indexes.get(h.target()), h.type())).toList();
        return new DexFrontend.Preview(preview.source(), lines, structural, protections);
    }
}
