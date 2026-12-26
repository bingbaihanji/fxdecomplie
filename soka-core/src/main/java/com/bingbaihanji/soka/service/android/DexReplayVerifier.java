package com.bingbaihanji.soka.service.android;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 校验 DEX 重放的方法. 只允许改变局部变量槽号, 每次读取的所有可达定义必须一致. */
final class DexReplayVerifier {
    // 限制槽号不一致时的额外数据流分析, 避免为大方法分配过多 ASM 帧.
    private static final int MAX_FRAME_CELLS = 1_000_000;

    // 禁止实例化.
    private DexReplayVerifier() {
        throw new AssertionError("utility class");
    }

    // 两个方法均为本次查询的临时节点. 偏移仍由原始 ClassReader 提供, 不使用重编码后的长度.
    static boolean matches(String owner, MethodNode actual, MethodNode replay) {
        if (!actual.name.equals(replay.name) || !actual.desc.equals(replay.desc)
                || ((actual.access ^ replay.access) & Opcodes.ACC_STATIC) != 0) {
            return false;
        }
        var original = new ArrayList<Integer>();
        var slots = new ArrayList<Integer>();
        if (!Arrays.equals(normalize(actual, original), normalize(replay, slots)) || original.size() != slots.size()) {
            return false;
        }
        // 完全相同的分配不需要构造数据流帧.
        if (original.equals(slots)) {
            return true;
        }
        int locals = Math.max(actual.maxLocals, slots.stream().mapToInt(Integer::intValue).max().orElse(0) + 2);
        int count = actual.instructions.size();
        int stack = stackLimit(count, locals);
        if (stack <= 0 || Thread.currentThread().isInterrupted()) {
            return false;
        }
        // 在同一指令树上比较两种槽分配, 使 SourceValue 中的写指令可按节点身份直接比较.
        var interpreter = new LocalSources();
        int oldLocals = actual.maxLocals;
        int oldStack = actual.maxStack;
        try {
            actual.maxLocals = locals;
            actual.maxStack = stack;
            var before = interpreter.reads(owner, actual);
            if (before == null || Thread.currentThread().isInterrupted()) {
                return false;
            }
            applySlots(actual, slots);
            return before.equals(interpreter.reads(owner, actual));
        } catch (AnalyzerException e) {
            // 缺少有效帧时不能证明等价, 调用方仍可使用 Smali.
            return false;
        } finally {
            applySlots(actual, original);
            actual.maxLocals = oldLocals;
            actual.maxStack = oldStack;
        }
    }

    // dex2jar 可能低估 maxStack. 每条指令最多新增两个栈槽, 同时限制所有分析帧的总容量.
    static int stackLimit(int count, int locals) {
        return count <= 0 ? 0 : Math.min(2 * count, MAX_FRAME_CELLS / count - locals);
    }

    // 只变更本次分析的临时槽号, 不影响真实 class 和重放行号标记.
    private static void applySlots(MethodNode method, List<Integer> slots) {
        int index = 0;
        for (var instruction : method.instructions) {
            if (instruction instanceof VarInsnNode variable) {
                variable.var = slots.get(index++);
            } else if (instruction instanceof IincInsnNode increment) {
                increment.var = slots.get(index++);
            }
        }
    }

    // 用相同空常量池重编码. 槽号单独验证, 其余操作数, 跳转目标及异常表仍须完全一致.
    private static byte[] normalize(MethodNode method, List<Integer> slots) {
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, 0, "Trace", null, "java/lang/Object", null);
        var visitor = new MethodVisitor(Opcodes.ASM9, writer.visitMethod(0, "trace", "()V", null, null)) {
            // 将每次读写的物理槽号与操作码分开记录.
            @Override
            public void visitVarInsn(int opcode, int slot) {
                slots.add(slot);
                super.visitVarInsn(opcode, 0);
            }

            // 自增同时读写变量, 增量仍属于必须匹配的操作数.
            @Override
            public void visitIincInsn(int slot, int increment) {
                slots.add(slot);
                super.visitIincInsn(0, increment);
            }
        };
        visitor.visitCode();
        method.tryCatchBlocks.forEach(block -> block.accept(visitor));
        for (var instruction : method.instructions) {
            if (!(instruction instanceof LineNumberNode)) {
                instruction.accept(visitor);
            }
        }
        visitor.visitMaxs(0, 0);
        visitor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    /** ASM 默认不给参数分配指令来源. 为 this 和每个形参保留独立身份, 防止误认参数交换. */
    private static final class LocalSources extends SourceInterpreter {
        // 身份标记只在同一次比较的两轮分析间共享, 不写入指令树.
        private final Map<Integer, SourceValue> parameters = new HashMap<>();
        // 合流时保留未初始化路径, 不允许它被其他路径上的合法写入掩盖.
        private final LabelNode undefined = new LabelNode();

        // 使用与读取方法相同的 ASM 版本.
        private LocalSources() {
            super(Opcodes.ASM9);
        }

        // 参数槽被覆盖之前只能读取对应的原始参数.
        @Override
        public SourceValue newParameterValue(boolean instance, int local, Type type) {
            return parameters.computeIfAbsent(local, _ -> new SourceValue(type.getSize(), new LabelNode()));
        }

        // 标记未定义的槽位, 包括宽类型的第二个槽.
        @Override
        public SourceValue newEmptyValue(int local) {
            return new SourceValue(1, undefined);
        }

        // 收集所有读取点的可达写入集合, 包括循环回边, 分支合流与异常处理路径.
        private List<SourceValue> reads(String owner, MethodNode method) throws AnalyzerException {
            var frames = new Analyzer<>(this).analyze(owner, method);
            var values = new ArrayList<SourceValue>();
            for (int i = 0; i < frames.length; i++) {
                var instruction = method.instructions.get(i);
                int slot;
                if (instruction.getOpcode() == Opcodes.RET || instruction.getOpcode() == Opcodes.JSR) {
                    return null;
                }
                if (instruction instanceof VarInsnNode variable
                        && variable.getOpcode() >= Opcodes.ILOAD && variable.getOpcode() <= Opcodes.ALOAD) {
                    slot = variable.var;
                } else if (instruction instanceof IincInsnNode increment) {
                    slot = increment.var;
                } else {
                    continue;
                }
                if (frames[i] == null) {
                    return null;
                }
                var value = frames[i].getLocal(slot);
                if (value.insns.isEmpty() || value.insns.contains(undefined)) {
                    return null;
                }
                values.add(value);
            }
            return values;
        }
    }
}
