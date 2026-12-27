package com.bingbaihanji.soka.ui.graph;

import com.bingbaihanji.soka.api.util.ClassNameUtil;
import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.bingbaihanji.soka.bytecode.MethodFlow.Handler;
import com.bingbaihanji.soka.bytecode.MethodFlow.Instruction;
import com.bingbaihanji.soka.bytecode.MethodFlow.Target;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.DexDisassembly;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.util.Printer;
import org.objectweb.asm.util.Textifier;
import org.objectweb.asm.util.TraceMethodVisitor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** 从真实 JVM 或 DEX 指令构建控制流图. 标签, 栈帧和调试信息不占用指令序号. */
public final class CfgAnalyzer {
    // 限制场景图规模, 超限时不返回缺边的局部图.
    private static final int MAX_BLOCKS = 200;
    private static final int MAX_EDGES = 1000;

    /** 指令范围为从零开始的半开区间. */
    public record Range(int start, int end) { }

    /** 图形与完整方法指令快照, 点击通过节点 ID 而不是显示文本定位. */
    public record Graph(String descriptor, String dot, List<String> instructions, Map<String, Range> blocks,
                        boolean dex) {
        /** 保留原 JVM 图构造入口. */
        public Graph(String descriptor, String dot, List<String> instructions, Map<String, Range> blocks) {
            this(descriptor, dot, instructions, blocks, false);
        }
    }

    /** 区分不适用的输入与真正的字节码解析错误. */
    public enum Problem { NOT_FOUND, NO_CODE, TOO_LARGE, LEGACY_SUBROUTINE }

    /** 预期的分析限制, 由 UI 翻译为用户提示. */
    public static final class UnavailableException extends IllegalArgumentException {
        private final Problem problem;

        // 记录无法构图的原因.
        private UnavailableException(Problem problem) {
            super(problem.name());
            this.problem = problem;
        }

        /** 获取具体原因. */
        public Problem problem() {
            return problem;
        }
    }

    // 禁止实例化.
    private CfgAnalyzer() {
        throw new AssertionError("utility class");
    }

    /** 兼容原 DOT 入口, 缺少描述符时只允许唯一同名方法. */
    public static String buildCfgDot(byte[] classBytes, String methodName, String methodDesc) {
        try {
            return analyze(classBytes, methodName, methodDesc).dot();
        } catch (RuntimeException e) {
            String reason = e instanceof UnavailableException ? e.getMessage() : "CFG error";
            return "digraph G {\n  label=\"" + reason + "\";\n}\n";
        }
    }

    /** 精确匹配实际字节码方法, 禁止在重载歧义时取第一个候选. */
    public static Graph analyze(byte[] bytes, String name, String descriptor) {
        if (bytes == null || bytes.length == 0 || name == null) {
            throw new UnavailableException(Problem.NOT_FOUND);
        }
        ClassReader reader = new ClassReader(bytes);
        // 仅对命中的方法构建 ASM 指令树, 不把整个类的其他方法留在内存里.
        var selector = new ClassVisitor(Opcodes.ASM9) {
            private MethodNode selected;

            /** 检查同名候选是否唯一. */
            @Override
            public MethodVisitor visitMethod(int access, String candidate, String desc, String signature,
                                             String[] exceptions) {
                if (!name.equals(candidate) || !matches(descriptor, desc)) {
                    return null;
                }
                if (selected != null) {
                    throw new UnavailableException(Problem.NOT_FOUND);
                }
                selected = new MethodNode(access, candidate, desc, signature, exceptions);
                return selected;
            }
        };
        reader.accept(selector, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        MethodNode method = selector.selected;
        if (method == null) {
            throw new UnavailableException(Problem.NOT_FOUND);
        }
        return build(reader.getClassName(), method.name, jvmFlow(method), false);
    }

    /** 从工作区选中的原始 DEX 构图, 不依赖 JVM 转换结果. */
    public static Graph analyzeDex(Workspace workspace, String owner, String name, String descriptor)
            throws IOException {
        return analyzeDex(owner, name, dexMethod(workspace, owner, name, descriptor));
    }

    /** 同一份指令快照同时用于源码映射和构图, 避免再次解码 DEX. */
    public static MethodFlow dexMethod(Workspace workspace, String owner, String name, String descriptor)
            throws IOException {
        return DexDisassembly.method(workspace, owner, name, actual -> matches(descriptor, actual))
                .orElseThrow(() -> new UnavailableException(Problem.NOT_FOUND));
    }

    /** 预览与构图必须使用同一份 DEX 和同一重载. */
    public static MethodFlow dexMethod(byte[] dex, String owner, String name, String descriptor) throws IOException {
        return DexDisassembly.method(dex, owner, name, actual -> matches(descriptor, actual))
                .orElseThrow(() -> new UnavailableException(Problem.NOT_FOUND));
    }

    /** 使用已解码的原始指令生成控制流图. */
    public static Graph analyzeDex(String owner, String name, MethodFlow flow) {
        return build(ClassNameUtil.normalizeInternalName(owner), name, flow, true);
    }

    // 单 class 缺少依赖时, 仅对 javac 未绑定的引用类型按简单名核对, 仍要求候选唯一.
    private static boolean matches(String expected, String actual) {
        if (expected == null || expected.isEmpty() || expected.equals(actual)) {
            return true;
        }
        if (!expected.contains("L?")) {
            return false;
        }
        Type[] args = Type.getArgumentTypes(expected);
        Type[] types = Type.getArgumentTypes(actual);
        if (args.length != types.length || !matches(Type.getReturnType(expected), Type.getReturnType(actual))) {
            return false;
        }
        for (int i = 0; i < args.length; i++) {
            if (!matches(args[i], types[i])) {
                return false;
            }
        }
        return true;
    }

    // 保留数组维度, 不把未知类型当作通配符.
    private static boolean matches(Type expected, Type actual) {
        if (expected.equals(actual)) {
            return true;
        }
        if (expected.getSort() == Type.ARRAY && actual.getSort() == Type.ARRAY) {
            return expected.getDimensions() == actual.getDimensions()
                    && matches(expected.getElementType(), actual.getElementType());
        }
        if (expected.getSort() != Type.OBJECT || actual.getSort() != Type.OBJECT) {
            return false;
        }
        String name = actual.getInternalName();
        return expected.getInternalName().equals("?" + name.substring(Math.max(name.lastIndexOf('/'),
                name.lastIndexOf('$')) + 1));
    }

    // 标签统一映射到下一条可执行指令. 方法末尾的标签只作为区间上界.
    private static MethodFlow jvmFlow(MethodNode method) {
        var labels = new HashMap<LabelNode, Integer>();
        var code = new ArrayList<AbstractInsnNode>();
        for (var insn : method.instructions) {
            if (insn instanceof LabelNode label) {
                labels.put(label, code.size());
            } else if (insn.getOpcode() >= 0) {
                code.add(insn);
            }
        }
        var handlers = new ArrayList<Handler>();
        for (var handler : method.tryCatchBlocks) {
            handlers.add(new Handler(labels.get(handler.start), labels.get(handler.end),
                    labels.get(handler.handler), handler.type));
        }
        var transfers = new HashMap<Integer, List<Target>>();
        for (int i = 0; i < code.size(); i++) {
            var insn = code.get(i);
            if (insn.getOpcode() == Opcodes.JSR || insn.getOpcode() == Opcodes.RET) {
                throw new UnavailableException(Problem.LEGACY_SUBROUTINE);
            }
            if (insn instanceof JumpInsnNode jump) {
                transfers.put(i, MethodFlow.jump(i, labels.get(jump.label), jump.getOpcode() != Opcodes.GOTO));
            } else if (insn instanceof TableSwitchInsnNode table) {
                transfers.put(i, MethodFlow.cases(table.labels.size(), j -> table.min + j,
                        j -> labels.get(table.labels.get(j)), labels.get(table.dflt)));
            } else if (insn instanceof LookupSwitchInsnNode lookup) {
                transfers.put(i, MethodFlow.cases(lookup.labels.size(), lookup.keys::get,
                        j -> labels.get(lookup.labels.get(j)), labels.get(lookup.dflt)));
            } else if (terminal(insn)) {
                transfers.put(i, List.of());
            }
        }
        return new MethodFlow(method.desc, instructions(code, labels), transfers, handlers);
    }

    // 两种指令集共享基本块划分和边生成. 方法末尾只允许作为保护范围上界.
    private static Graph build(String owner, String name, MethodFlow flow, boolean dex) {
        var code = flow.instructions();
        if (code.isEmpty()) {
            throw new UnavailableException(Problem.NO_CODE);
        }
        var leaders = new BitSet();
        leaders.set(0);
        leaders.set(code.size());
        for (var handler : flow.handlers()) {
            if (handler.start() >= handler.end() || handler.end() > code.size()) {
                throw new IllegalArgumentException("Invalid exception range");
            }
            leaders.set(handler.start());
            leaders.set(handler.end());
            leaders.set(Objects.checkIndex(handler.handler(), code.size()));
        }
        flow.transfers().forEach((i, targets) -> {
            leaders.set(i + 1);
            for (var target : targets) {
                leaders.set(Objects.checkIndex(target.index(), code.size()));
            }
        });
        if (leaders.cardinality() > MAX_BLOCKS + 1) {
            throw new UnavailableException(Problem.TOO_LARGE);
        }
        var blocks = new LinkedHashMap<String, Range>();
        var ids = new HashMap<Integer, String>();
        for (int start = 0; start < code.size(); start = leaders.nextSetBit(start + 1)) {
            String id = "B" + blocks.size();
            ids.put(start, id);
            blocks.put(id, new Range(start, leaders.nextSetBit(start + 1)));
        }
        var dot = new StringBuilder("digraph \"").append(escape(owner + "." + name + flow.descriptor()))
                .append("\" {\n  rankdir=TB;\n  bgcolor=\"#1e1e1e\";\n")
                .append("  node [shape=box,style=filled,fontname=\"Consolas\"];\n");
        blocks.forEach((id, range) -> node(dot, id, range, flow));
        edges(dot, flow, blocks, ids);
        var lines = new ArrayList<String>(code.size());
        for (var instruction : code) {
            lines.add(lines.size() + ": " + instruction.text());
        }
        return new Graph(flow.descriptor(), dot.append("}\n").toString(), List.copyOf(lines), Map.copyOf(blocks), dex);
    }

    // 正常返回和显式抛出均无顺序后继, 抛出仍可由异常处理器捕获.
    private static boolean terminal(AbstractInsnNode insn) {
        int opcode = insn.getOpcode();
        return opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN || opcode == Opcodes.ATHROW;
    }

    // 图中仅预览首尾指令, 入口和出口可能属于同一个基本块.
    private static void node(StringBuilder dot, String id, Range range, MethodFlow flow) {
        var code = flow.instructions();
        boolean entry = range.start() == 0;
        var targets = flow.transfers().get(range.end() - 1);
        boolean exit = targets != null && targets.isEmpty();
        String fill = entry ? "#17543d" : exit ? "#702f3b" : "#24384d";
        dot.append("  ").append(id).append(" [fillcolor=\"").append(fill)
                .append("\",fontcolor=\"#f1f5f9\",label=\"").append(id);
        if (entry) {
            dot.append("  ENTRY");
        }
        if (exit) {
            String opcode = code.get(range.end() - 1).opcode();
            dot.append("athrow".equals(opcode) || "throw".equals(opcode) ? "  THROW" : "  RETURN");
        }
        for (int i = range.start(); i < range.end(); i++) {
            if (i == range.start() + 2 && range.end() - i > 2) {
                dot.append("\\n...");
                i = range.end() - 1;
            }
            dot.append("\\n").append(i).append(": ").append(code.get(i).opcode());
        }
        dot.append("\"];\n");
    }

    // 普通边按块末指令建立, 异常边严格遵循异常表的 [start,end) 范围.
    private static void edges(StringBuilder dot, MethodFlow flow, Map<String, Range> blocks, Map<Integer, String> ids) {
        int count = 0;
        for (var block : blocks.entrySet()) {
            Range range = block.getValue();
            String from = block.getKey();
            var targets = flow.transfers().get(range.end() - 1);
            if (targets != null) {
                for (var target : targets) {
                    edge(dot, from, ids.get(target.index()), target.label(), false);
                    count++;
                }
            } else if (ids.containsKey(range.end())) {
                edge(dot, from, ids.get(range.end()), "", false);
                count++;
            }
            for (var handler : flow.handlers()) {
                if (range.start() >= handler.start() && range.start() < handler.end()) {
                    String type = handler.type() == null ? "any"
                            : handler.type().substring(handler.type().lastIndexOf('/') + 1);
                    edge(dot, from, ids.get(handler.handler()), type, true);
                    if (++count > MAX_EDGES) {
                        throw new UnavailableException(Problem.TOO_LARGE);
                    }
                }
            }
            if (count > MAX_EDGES) {
                throw new UnavailableException(Problem.TOO_LARGE);
            }
        }
    }

    // DOT 导出和 JavaFX 视图共用边颜色.
    static String edgeColor(String label, boolean exception) {
        if (exception) {
            return "#f5b75b";
        }
        return switch (label) {
            case "true" -> "#4adea0";
            case "false" -> "#ff808d";
            default -> "#83b8ef";
        };
    }

    // 异常边以虚线区分.
    private static void edge(StringBuilder dot, String from, String to, String label, boolean exception) {
        String color = edgeColor(label, exception);
        dot.append("  ").append(from).append(" -> ").append(to).append(" [label=\"").append(escape(label))
                .append("\",color=\"").append(color).append("\",fontcolor=\"").append(color)
                .append(exception ? "\",style=dashed];\n" : "\"];\n");
    }

    // 保留 JVM 操作数, 跳转目标使用与图中一致的指令序号而非 ASM 标签序号.
    private static List<Instruction> instructions(List<AbstractInsnNode> code, Map<LabelNode, Integer> labels) {
        var result = new ArrayList<Instruction>(code.size());
        var printer = new Textifier();
        var trace = new TraceMethodVisitor(printer);
        for (var insn : code) {
            String text;
            if (insn instanceof JumpInsnNode jump) {
                text = Printer.OPCODES[insn.getOpcode()] + " #" + labels.get(jump.label);
            } else if (insn instanceof TableSwitchInsnNode || insn instanceof LookupSwitchInsnNode) {
                text = Printer.OPCODES[insn.getOpcode()];
            } else {
                insn.accept(trace);
                text = String.join("", printer.getText().stream().map(Object::toString).toList()).strip();
                printer.getText().clear();
            }
            String opcode = Printer.OPCODES[insn.getOpcode()].toLowerCase(Locale.ROOT);
            result.add(new Instruction(opcode, text.replace('\n', ' ').replace('\r', ' ')));
        }
        return List.copyOf(result);
    }

    // 转义来自类文件的标识符.
    private static String escape(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", " ");
    }
}
