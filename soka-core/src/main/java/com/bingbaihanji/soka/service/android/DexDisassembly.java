package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.api.util.ClassNameUtil;
import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.bingbaihanji.soka.bytecode.MethodFlow.Handler;
import com.bingbaihanji.soka.bytecode.MethodFlow.Instruction;
import com.bingbaihanji.soka.bytecode.MethodFlow.Target;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.googlecode.d2j.DexLabel;
import com.googlecode.d2j.Method;
import com.googlecode.d2j.node.DexClassNode;
import com.googlecode.d2j.node.DexCodeNode;
import com.googlecode.d2j.node.DexDebugNode.DexDebugOpNode.LineNumber;
import com.googlecode.d2j.node.DexMethodNode;
import com.googlecode.d2j.node.insn.DexLabelStmtNode;
import com.googlecode.d2j.node.insn.DexStmtNode;
import com.googlecode.d2j.node.insn.JumpStmtNode;
import com.googlecode.d2j.node.insn.PackedSwitchStmtNode;
import com.googlecode.d2j.node.insn.SparseSwitchStmtNode;
import com.googlecode.d2j.reader.DexFileReader;
import com.googlecode.d2j.reader.Op;
import com.googlecode.d2j.smali.BaksmaliDumper;
import com.googlecode.d2j.util.Out;
import com.googlecode.d2j.visitors.DexClassVisitor;
import com.googlecode.d2j.visitors.DexCodeVisitor;
import com.googlecode.d2j.visitors.DexFileVisitor;
import com.googlecode.d2j.visitors.DexMethodVisitor;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.Predicate;

/** 原始 DEX 指令分析与 Smali 行映射. 不读取转换后的 class, 不缓存 DEX 节点. */
public final class DexDisassembly {
    /** Smali 显示快照. 方法签名使用原始 DEX 名称和描述符, 行号从零开始. */
    public record Listing(String text, Map<String, int[]> lines, List<MethodRange> methods) { }

    /** 反汇编输出中的方法区间, 包括声明, 标签, 调试指令和数据表. */
    public record MethodRange(String name, String descriptor, int start, int end) { }

    // 禁止实例化.
    private DexDisassembly() {
        throw new AssertionError("utility class");
    }

    /** 读取整个类的 Smali 和指令行表, 仅在打开指令视图时调用. */
    public static Listing listing(Workspace workspace, String path) throws IOException {
        var input = workspace.dexInput(path).orElseThrow(() -> new IOException("DEX 类不可用: " + path));
        return dump(readClass(input, path), null);
    }

    /** 只解码当前类, DEX 来源及摘要校验由工作区提供. */
    static DexClassNode readClass(DexDecompiler.Input input, String path) throws IOException {
        return readClass(input, path, _ -> true);
    }

    // 大类构图时只解码匹配的候选方法, 避免为无关方法构建指令树.
    static DexClassNode readClass(DexDecompiler.Input input, String path, Predicate<Method> filter)
            throws IOException {
        return readClass(input.source().read(), path, filter);
    }

    // 原生预览和 CFG 共享同一次读取的字节, 不保留整个 DEX.
    private static DexClassNode readClass(byte[] dex, String path, Predicate<Method> filter) throws IOException {
        String descriptor = "L" + ClassNameUtil.normalizeInternalName(path) + ";";
        try {
            var reader = new DexFileReader(dex);
            int index = reader.getClassNames().indexOf(descriptor);
            if (index < 0 || Thread.currentThread().isInterrupted()) {
                throw new IOException("DEX 类不可用: " + path);
            }
            var file = new DexFileVisitor() {
                // 仅当前类的匹配方法会进入指令树.
                private DexClassNode type;

                /** 保留类和方法元信息, 跳过未选中的方法体. */
                @Override
                public DexClassVisitor visit(int access, String name, String parent, String[] interfaces) {
                    type = new DexClassNode(access, name, parent, interfaces) {
                        /** 方法选择只使用 DEX 原始签名. */
                        @Override
                        public DexMethodVisitor visitMethod(int flags, Method method) {
                            return filter.test(method) ? super.visitMethod(flags, method) : null;
                        }
                    };
                    return type;
                }
            };
            reader.accept(file, index, 0);
            if (file.type == null || !descriptor.equals(file.type.className)) {
                throw new IOException("DEX 类名不匹配: " + path);
            }
            return file.type;
        } catch (RuntimeException e) {
            throw new IOException("DEX 解码失败: " + path, e);
        }
    }

    /** 只接受唯一签名, 缺少依赖时也不能从同名重载中猜测. */
    public static Optional<MethodFlow> method(Workspace workspace, String owner, String name,
                                               Predicate<String> matches) throws IOException {
        var input = workspace.dexInput(owner);
        if (input.isEmpty()) {
            return Optional.empty();
        }
        return method(input.get().source().read(), owner, name, matches);
    }

    /** 从本次请求已读取的原始 DEX 中定位唯一的方法. */
    public static Optional<MethodFlow> method(byte[] dex, String owner, String name,
                                               Predicate<String> matches) throws IOException {
        var type = readClass(dex, owner, method -> method.getName().equals(name)
                && matches.test(method.getDesc()));
        if (type.methods == null || type.methods.size() != 1) {
            return Optional.empty();
        }
        var selected = type.methods.getFirst();
        String descriptor = selected.method.getDesc();
        if (selected.codeNode == null) {
            return Optional.of(new MethodFlow(descriptor, List.of(), Map.of(), List.of()));
        }
        // 仅输出所选方法的操作数, 控制转移始终来自指令节点, 不解析 Smali 文本.
        return Optional.of(flow(type, selected, true));
    }

    /** 独立解码整类, 每个方法使用自己的代码单元地址空间. */
    public static Map<String, MethodFlow> methods(byte[] dex, String owner) throws IOException {
        var type = readClass(dex, owner, _ -> true);
        var result = new HashMap<String, MethodFlow>();
        if (type.methods != null) {
            for (var method : type.methods) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new CancellationException();
                }
                String descriptor = method.method.getDesc();
                String key = method.method.getName() + descriptor;
                var body = method.codeNode == null ? new MethodFlow(descriptor, List.of(), Map.of(), List.of())
                        : flow(type, method, false);
                if (result.putIfAbsent(key, body) != null) {
                    throw new IOException("重复的 DEX 方法: " + key);
                }
            }
        }
        return result;
    }

    // 保留原始调试行所在的标签, 不向后续标签传播行号.
    static Map<DexLabel, Integer> debugLines(DexCodeNode code) {
        var debugLines = new HashMap<DexLabel, Integer>();
        if (code.debugNode != null && code.debugNode.debugNodes != null) {
            for (var debug : code.debugNode.debugNodes) {
                if (debug instanceof LineNumber line) {
                    debugLines.put(line.label, line.line);
                }
            }
        }
        return debugLines;
    }

    // 标签指向下一条真实指令. packed/sparse 数据表和数组数据不是可执行的节点.
    private static MethodFlow flow(DexClassNode type, DexMethodNode method, boolean display) throws IOException {
        var code = method.codeNode;
        String descriptor = method.method.getDesc();
        var offsets = new HashMap<Integer, Integer>();
        var debugLines = debugLines(code);
        var lineStarts = new HashMap<Integer, Integer>();
        var labels = new HashMap<DexLabel, Integer>();
        var statements = new ArrayList<DexStmtNode>();
        for (var stmt : code.stmts) {
            if (stmt instanceof DexLabelStmtNode label) {
                int index = statements.size();
                labels.put(label.label, index);
                if (debugLines.containsKey(label.label)) {
                    lineStarts.put(index, debugLines.get(label.label));
                }
                // d2j 在反汇编前以 L<十六进制代码单元偏移> 表示原始标签. 用它校正跳过的数据段和死代码.
                String raw = label.label.toString();
                if (label.label.displayName == null && raw.startsWith("L") && raw.length() > 1 && raw.length() <= 9
                        && raw.chars().skip(1).allMatch(c -> Character.digit(c, 16) >= 0)) {
                    offsets.put(index, Integer.parseUnsignedInt(raw, 1, raw.length(), 16));
                }
            } else {
                statements.add(stmt);
            }
        }
        // 整类核验只需地址和异常表, 不为每个方法分配整份 Smali 文本.
        var listing = display ? dump(type, method) : null;
        var rows = display ? listing.lines().get(method.method.getName() + descriptor) : null;
        var text = display ? listing.text().lines().toList() : List.<String>of();
        if (display && (rows == null || rows.length != statements.size())) {
            throw new IOException("Smali 指令行数不匹配");
        }
        var instructions = new ArrayList<Instruction>(statements.size());
        var transfers = new HashMap<Integer, List<Target>>();
        int offset = 0;
        int debugLine = -1;
        for (int i = 0; i < statements.size(); i++) {
            var stmt = statements.get(i);
            if (stmt.op == Op.BAD_OP || display && (rows[i] < 0 || rows[i] >= text.size())) {
                throw new IOException("无效 DEX 指令: " + i);
            }
            offset = offsets.getOrDefault(i, offset);
            debugLine = lineStarts.getOrDefault(i, debugLine);
            String label = display ? text.get(rows[i]).strip() : stmt.op.displayName;
            instructions.add(new Instruction(stmt.op.displayName, label, offset, debugLine));
            offset += stmt.op.format.size;
            if (stmt instanceof JumpStmtNode jump) {
                transfers.put(i, MethodFlow.jump(i, target(labels, jump.label), jump.op.canContinue()));
            } else if (stmt instanceof PackedSwitchStmtNode table) {
                transfers.put(i, MethodFlow.cases(table.labels.length, j -> table.firstCase + j,
                        j -> target(labels, table.labels[j]), i + 1));
            } else if (stmt instanceof SparseSwitchStmtNode table) {
                transfers.put(i, MethodFlow.cases(table.labels.length, j -> table.cases[j],
                        j -> target(labels, table.labels[j]), i + 1));
            } else if (stmt.op.canReturn() || stmt.op == Op.THROW) {
                transfers.put(i, List.of());
            }
        }
        return new MethodFlow(descriptor, instructions, transfers, handlers(code, labels));
    }

    // 构图和来源校验共用相同的保护区边界和异常类型表示.
    static List<Handler> handlers(DexCodeNode code, Map<DexLabel, Integer> labels) {
        var handlers = new ArrayList<Handler>();
        if (code.tryStmts != null) {
            for (var region : code.tryStmts) {
                for (int i = 0; i < region.handler.length; i++) {
                    String exception = region.type[i] == null ? null : DexClassProvider.internalName(region.type[i]);
                    handlers.add(new Handler(target(labels, region.start), target(labels, region.end),
                            target(labels, region.handler[i]), exception));
                }
            }
        }
        return handlers;
    }

    // 缺失的跳转标签不能退化为顺序执行或指向方法入口.
    private static int target(Map<DexLabel, Integer> labels, DexLabel label) {
        Integer index = labels.get(label);
        if (index == null) {
            throw new IllegalArgumentException("DEX 跳转目标不存在");
        }
        return index;
    }

    // 方法预览和完整类使用同一输出器, 无需按字符串反查指令或依赖调试行号.
    private static Listing dump(DexClassNode type, DexMethodNode method) throws IOException {
        var text = new StringWriter();
        var lines = new HashMap<String, int[]>();
        var methods = new ArrayList<MethodRange>();
        try (var writer = new LineWriter(text)) {
            var dumper = new BaksmaliDumper() {
                /** 使用真实方法边界记录右键位置, 不按显示名称反解析. */
                @Override
                public void baksmaliMethod(DexMethodNode node, Out out) {
                    // Baksmali 在每个 .method 之前输出一个空行, 不计入方法范围.
                    int start = writer.line + 1;
                    super.baksmaliMethod(node, out);
                    methods.add(new MethodRange(node.method.getName(), node.method.getDesc(), start, writer.line));
                }

                /** 包装当前方法的指令访问事件, 保留标签对象和异常表的原始身份. */
                @Override
                public void baksmaliCode(DexMethodNode node, DexCodeNode code, Out out) {
                    var traced = new DexCodeNode();
                    traced.totalRegister = code.totalRegister;
                    traced.tryStmts = code.tryStmts;
                    traced.debugNode = code.debugNode;
                    var rows = new ArrayList<Integer>();
                    int count = 0;
                    for (var stmt : code.stmts) {
                        if (stmt instanceof DexLabelStmtNode) {
                            traced.stmts.add(stmt);
                            continue;
                        }
                        count++;
                        traced.stmts.add(new DexStmtNode(stmt.op) {
                            /** 预扫描只收集标签, 仅实际写入文本时才记录行号. */
                            @Override
                            public void accept(DexCodeVisitor visitor) {
                                int start = writer.line;
                                stmt.accept(visitor);
                                if (writer.line > start) {
                                    rows.add(start);
                                }
                            }
                        });
                    }
                    super.baksmaliCode(node, traced, out);
                    String key = node.method.getName() + node.method.getDesc();
                    // 反汇编器若省略了指令, 保留可读文本但不发布错误的行号映射.
                    if (rows.size() == count) {
                        lines.put(key, rows.stream().mapToInt(Integer::intValue).toArray());
                    }
                }
            };
            if (method == null) {
                dumper.baksmaliClass(type, writer);
            } else {
                dumper.baksmaliMethod(method, writer);
            }
        } catch (RuntimeException ex) {
            throw new IOException("DEX 反汇编失败: " + type.className, ex);
        }
        return new Listing(text.toString(), Map.copyOf(lines), List.copyOf(methods));
    }

    /** 记录 Baksmali 输出行号, 包含指令之间的标签和调试信息. */
    private static final class LineWriter extends BufferedWriter {
        // 下一条输出的零基行号.
        private int line;

        // 使用标准反汇编换行规则.
        private LineWriter(StringWriter text) {
            super(text);
        }

        /** 每个逻辑换行仅计数一次, 不受 CRLF 影响. */
        @Override
        public void newLine() throws IOException {
            super.newLine();
            line++;
        }
    }
}
