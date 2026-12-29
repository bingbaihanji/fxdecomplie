package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

/** 保留真实分派指令区间和键到入口的映射. 相同目标的多个键不能被 CFG 去重丢失. */
record DexSwitchDispatch(int start, int fall, int selector, Map<Integer, Integer> targets, DexEnumSwitch mapping) {
    // 固定原始标签顺序, 便于按同一目标合并多个标签.
    DexSwitchDispatch {
        targets = Collections.unmodifiableMap(new LinkedHashMap<>(targets));
    }

    // 只识别表分派或经映射证明的枚举判等链, 不把普通的连续 if 猜成 switch.
    static DexSwitchDispatch read(DexCode code, DexExceptionGraph graph, short[] words, String owner,
                                  DexWorkspace workspace) {
        var mapping = enumMapping(code, words, owner, workspace);
        // 图构建时已核对载荷范围和全部目标指令边界, 不再扫描指令或解码第二次.
        var table = graph.table();
        if (table != null) {
            int pc = table.pc();
            require(mapping == null || pc == mapping.arrayPc() + 2 && table.register() == mapping.result());
            return new DexSwitchDispatch(pc, pc + 3, table.register(), table.targets(), mapping);
        }
        return mapping == null ? null : comparisons(words, code.registers(), mapping);
    }

    // 普通静态数组仍须经 DexStaticAccess 核准, 仅识别成功时隐藏编译器合成的映射表.
    private static DexEnumSwitch enumMapping(DexCode code, short[] words, String owner, DexWorkspace workspace) {
        if ((words[0] & 255) != 0x62 || !code.handlers().isEmpty()) {
            return null;
        }
        var field = code.fieldRefs().get(Short.toUnsignedInt(words[1]));
        if (field == null || !field.descriptor().equals("[I")) {
            return null;
        }
        try {
            return DexEnumSwitch.read(code, owner, workspace);
        } catch (IllegalArgumentException notMapping) {
            return null;
        }
    }

    // 连续 const/4 + if-eq 各读一次同一选择槽, 目标只能落在完整分派之后.
    private static DexSwitchDispatch comparisons(short[] words, int registers, DexEnumSwitch mapping) {
        int start = mapping.arrayPc() + 2;
        int pc = start;
        int selector = mapping.result();
        var targets = new LinkedHashMap<Integer, Integer>();
        while (pc + 2 < words.length && (words[pc] & 255) == 0x12 && (words[pc + 1] & 255) == 0x32) {
            int slot = words[pc] >>> 8 & 15;
            var test = DexCondition.read(words, pc + 1, registers).orElseThrow(IllegalArgumentException::new);
            require(slot != selector && (test.left() == selector && test.right() == slot
                    || test.right() == selector && test.left() == slot));
            require(targets.put(words[pc] >> 12, test.target()) == null);
            pc += 3;
        }
        require(targets.size() >= 2);
        for (int target : targets.values()) {
            require(target >= pc);
        }
        return new DexSwitchDispatch(start, pc, selector, targets, mapping);
    }

    // 每个枚举键必须有唯一名称, 不用序号或数字兜底.
    void verifyLabels() {
        var names = new HashSet<String>();
        for (int key : targets.keySet()) {
            String label = mapping.labels().get(key);
            require(label != null && DexTypes.validName(label) && names.add(label));
        }
    }

    // 隐藏的写入仍会破坏旧槽值. 仅恢复该臂唯一到达的比较常量, 不恢复映射数组, 序号或数组读结果.
    void prepareArm(DexTypedSsa ssa, short[] words, int target, DexTypedRegisters slots) {
        var hidden = ssa.overwritten(mapping.ordinalPc(), fall);
        ssa.recordWrite(0, hidden);
        hidden.stream().forEach(slots::invalidate);
        hidden.and(ssa.liveness().snapshot(target));
        for (int slot = hidden.nextSetBit(0); slot >= 0; slot = hidden.nextSetBit(slot + 1)) {
            var sources = ssa.joins().origins(target, slot);
            require(sources.size() == 1);
            int pc = sources.iterator().next();
            require(pc >= start && pc < fall && (words[pc] & 255) == 0x12 && ssa.writesSlot(pc, slot));
            require(ssa.constantType(pc).equals("I"));
            slots.put(slot, "I", Integer.toString(words[pc] >> 12));
        }
    }
}
