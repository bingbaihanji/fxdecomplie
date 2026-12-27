package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.googlecode.d2j.DexLabel;
import com.googlecode.d2j.dex.Dex2Asm;
import com.googlecode.d2j.node.DexDebugNode;
import com.googlecode.d2j.node.DexMethodNode;
import com.googlecode.d2j.node.insn.DexLabelStmtNode;
import com.googlecode.d2j.node.insn.DexStmtNode;
import com.googlecode.dex2jar.ir.IrMethod;
import com.googlecode.dex2jar.ir.expr.AbstractInvokeExpr;
import com.googlecode.dex2jar.ir.stmt.LabelStmt;
import com.googlecode.dex2jar.ir.stmt.Stmt;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** 仅在请求 CFG 时重放单个方法的转换, 将实际 class 的 JVM 字节偏移关联到原始 DEX 代码单元. */
public final class DexInstructionOrigins {
    // 限制额外 IR 和临时标签的规模, 超限不影响原始 DEX 构图.
    private static final int MAX_INSTRUCTIONS = 16_384;

    // 禁止实例化.
    private DexInstructionOrigins() {
        throw new AssertionError("utility class");
    }

    /** 只接受原始方法签名和实际转换结果都一致的指令, 不以调试行或相邻地址插值. */
    public static Map<Integer, Integer> trace(DexDecompiler.Input input, String owner, String key,
                                               MethodFlow flow, byte[] bytes) throws IOException {
        return traceWithHandlers(input, owner, key, flow, bytes).offsets();
    }

    /** JVM 指令的主来源保持唯一, 被合并的 DEX 入口只在取得实际源码行之后展开. */
    public record Trace(Map<Integer, Integer> offsets, Map<Integer, List<Integer>> aliases) {
        // 校验失败时不向调用方暴露部分映射.
        private static final Trace EMPTY = new Trace(Map.of(), Map.of());

        /** 固定当前方法的来源快照. */
        public Trace {
            offsets = Map.copyOf(offsets);
            aliases = Map.copyOf(aliases);
        }

        /** 只给唯一匹配到一行的处理器入口补充位置, 不复制处理器正文的行号. */
        public DexDecompiler.SourceMap expand(DexDecompiler.SourceMap source) {
            if (aliases.isEmpty()) {
                return source;
            }
            var positions = new ArrayList<>(source.positions());
            var counts = new HashMap<Integer, Integer>();
            for (var position : source.positions()) {
                counts.merge(position.offset(), 1, Integer::sum);
            }
            for (var position : source.positions()) {
                var entries = aliases.get(position.offset());
                if (entries != null && counts.get(position.offset()) == 1) {
                    for (int offset : entries) {
                        positions.add(new DexDecompiler.Position(position.owner(), position.method(), offset,
                                position.row()));
                    }
                }
            }
            return new DexDecompiler.SourceMap(source.source(), positions);
        }
    }

    /** 同一次重放中保留原始异常入口的汇合关系. */
    public static Trace traceWithHandlers(DexDecompiler.Input input, String owner, String key,
                                          MethodFlow flow, byte[] bytes) throws IOException {
        if (bytes == null || flow.instructions().isEmpty() || flow.instructions().size() > MAX_INSTRUCTIONS
                || !key.endsWith(flow.descriptor()) || Thread.currentThread().isInterrupted()) {
            return Trace.EMPTY;
        }
        var offsets = new ArrayList<Integer>();
        // 直接读取原始字节位置, 不按 ASM 展开后的宽指令, 常量池索引或 switch 对齐估算长度.
        var reader = new ClassReader(bytes) {
            // 只回调已选方法中可执行指令的偏移.
            @Override
            protected void readBytecodeInstructionOffset(int offset) {
                offsets.add(offset);
            }
        };
        if (!owner.equals(reader.getClassName())) {
            return Trace.EMPTY;
        }
        var selector = new ClassVisitor(Opcodes.ASM9) {
            // 参数注解解析依赖原始描述符, 不能使用无描述符的空方法节点.
            private MethodNode selected;

            // 跳过其他方法, 保证偏移表只属于目标重载.
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] errors) {
                if (!key.equals(name + desc)) {
                    return null;
                }
                if (selected != null) {
                    throw new IllegalArgumentException("重复的 JVM 方法: " + key);
                }
                selected = new MethodNode(access, name, desc, signature, errors);
                return selected;
            }
        };
        reader.accept(selector, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        if (offsets.isEmpty()) {
            return Trace.EMPTY;
        }
        var type = DexDisassembly.readClass(input, owner, m -> key.equals(m.getName() + m.getDesc()));
        if (type.methods == null || type.methods.size() != 1 || type.methods.getFirst().codeNode == null) {
            return Trace.EMPTY;
        }
        var groups = DexHandlerOrigins.groups(type.methods.getFirst().codeNode, flow);
        var expressions = new DexExpressionOrigins();
        var replay = replay(type.methods.getFirst(), flow, expressions);
        if (Thread.currentThread().isInterrupted()
                || !DexReplayVerifier.matches(owner, selector.selected, replay)) {
            return Trace.EMPTY;
        }
        var positions = new HashMap<Integer, Integer>();
        if (!match(replay, flow, offsets, positions)) {
            return Trace.EMPTY;
        }
        expressions.addPositions(owner, selector.selected, offsets, positions);
        var aliases = DexHandlerOrigins.aliases(groups, selector.selected, offsets, positions);
        return new Trace(positions, aliases);
    }

    // 临时行号只作为转换内部的一基指令序号, 不写入工作区的 class 或 DEX.
    private static MethodNode replay(DexMethodNode method, MethodFlow flow, DexExpressionOrigins expressions)
            throws IOException {
        var converter = new Dex2Asm();
        var ir = markOrigins(converter, method, flow, expressions);
        var result = new MethodNode(method.access, method.method.getName(), method.method.getDesc(), null, null);
        var context = new Dex2Asm.ClzCtx();
        context.classDescriptor = method.method.getOwner();
        converter.ir2j(ir, result, context);
        return result;
    }

    // 标记每条真实指令, 转入 IR 后只保留跨过优化的语句身份.
    private static IrMethod markOrigins(Dex2Asm converter, DexMethodNode method, MethodFlow flow,
                                        DexExpressionOrigins expressions) throws IOException {
        var code = method.codeNode;
        // 调试标签会影响 dex2jar 内联策略. 优化前还原它们, 绝不用于计算编辑器行号.
        var debug = DexDisassembly.debugLines(code);
        var original = new int[flow.instructions().size() + 1];
        var marked = new ArrayList<DexStmtNode>();
        var synthetic = new BitSet();
        code.debugNode = new DexDebugNode();
        int index = 0;
        for (var stmt : code.stmts) {
            if (!(stmt instanceof DexLabelStmtNode)) {
                if (index >= flow.instructions().size()
                        || !stmt.op.displayName.equals(flow.instructions().get(index).opcode())) {
                    throw new IOException("DEX 指令序列不匹配");
                }
                if (marked.isEmpty() || !(marked.getLast() instanceof DexLabelStmtNode)) {
                    marked.add(new DexLabelStmtNode(new DexLabel()));
                    synthetic.set(index + 1);
                }
                var label = ((DexLabelStmtNode) marked.getLast()).label;
                code.debugNode.visitLineNumber(++index, label);
                original[index] = debug.getOrDefault(label, -1);
            }
            marked.add(stmt);
        }
        if (index != flow.instructions().size()) {
            throw new IOException("DEX 指令数量不匹配");
        }
        code.stmts = marked;
        var ir = converter.dex2ir(method);

        var markers = new IdentityHashMap<Stmt, Integer>();
        var calls = new IdentityHashMap<AbstractInvokeExpr, Integer>();
        var extra = new ArrayList<LabelStmt>();
        int marker = 0;
        for (var stmt : ir.stmts) {
            if (stmt instanceof LabelStmt label) {
                marker = label.lineNumber > 0 && label.lineNumber < original.length ? label.lineNumber : 0;
                if (synthetic.get(marker)) {
                    extra.add(label);
                }
                label.lineNumber = marker > 0 ? original[marker] : -1;
            } else {
                markers.put(stmt, marker);
                expressions.capture(stmt, marker, flow);
                if (stmt.st == Stmt.ST.ASSIGN && stmt.getOp2() instanceof AbstractInvokeExpr call) {
                    calls.put(call, marker);
                }
            }
        }
        // 必须先撤掉人工标签, 否则优化器可能改变分支合并和临时变量分配.
        extra.forEach(ir.stmts::remove);
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException("DEX 指令追踪被中断");
        }
        converter.optimize(ir);
        for (var stmt : ir.stmts) {
            if (stmt instanceof LabelStmt existing) {
                existing.lineNumber = -1;
            } else {
                var label = new LabelStmt();
                // 合成语句显式截断上一条的来源, 不按优化后的顺序猜测.
                label.lineNumber = markers.getOrDefault(stmt, 0);
                // 未使用的返回值被优化成独立调用时, 语句被替换但调用表达式本身仍可追溯.
                if (stmt.st == Stmt.ST.VOID_INVOKE && stmt.getOp() instanceof AbstractInvokeExpr call) {
                    label.lineNumber = calls.getOrDefault(call, label.lineNumber);
                }
                ir.stmts.insertBefore(stmt, label);
            }
        }
        return ir;
    }

    // 第一轮只认每个存活 IR 语句的末指令. 返回 false 表示指令计数不符, 禁止继续匹配表达式.
    private static boolean match(MethodNode replay, MethodFlow flow, List<Integer> offsets,
                                 Map<Integer, Integer> result) {
        int index = offsets.size();
        int last = -1;
        for (var instruction = replay.instructions.getLast(); instruction != null;
             instruction = instruction.getPrevious()) {
            if (instruction instanceof LineNumberNode marker) {
                if (last >= 0 && marker.line > 0 && marker.line <= flow.instructions().size()) {
                    result.put(last, flow.instructions().get(marker.line - 1).dexOffset());
                }
                last = -1;
            } else if (instruction.getOpcode() >= 0) {
                if (--index < 0) {
                    return false;
                }
                // bdec 以调用本身为语句来源, 跳过紧随其后用于丢弃返回值的 POP 或 POP2.
                int opcode = instruction.getOpcode();
                if ((opcode == Opcodes.POP || opcode == Opcodes.POP2)
                        && instruction.getPrevious() instanceof MethodInsnNode) {
                    continue;
                }
                if (last < 0) {
                    last = offsets.get(index);
                }
            }
        }
        return index == 0;
    }
}
