package com.bingbaihanji.soka.plugins.resources;

import com.bingbaihanji.soka.api.android.AndroidResources;
import com.googlecode.d2j.Field;
import com.googlecode.d2j.Method;
import com.googlecode.d2j.node.DexCodeNode;
import com.googlecode.d2j.node.insn.ConstStmtNode;
import com.googlecode.d2j.node.insn.DexLabelStmtNode;
import com.googlecode.d2j.node.insn.DexStmtNode;
import com.googlecode.d2j.node.insn.FieldStmtNode;
import com.googlecode.d2j.node.insn.FillArrayDataStmtNode;
import com.googlecode.d2j.node.insn.MethodStmtNode;
import com.googlecode.d2j.node.insn.PackedSwitchStmtNode;
import com.googlecode.d2j.node.insn.SparseSwitchStmtNode;
import com.googlecode.d2j.reader.DexFileReader;
import com.googlecode.d2j.reader.Op;
import com.googlecode.d2j.visitors.DexClassVisitor;
import com.googlecode.d2j.visitors.DexCodeVisitor;
import com.googlecode.d2j.visitors.DexFileVisitor;
import com.googlecode.d2j.visitors.DexMethodVisitor;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;

/** 直接扫描单个 DEX 的资源引用, 不依赖反编译结果或转换后的类文件. */
final class DexResourceScanner extends DexFileVisitor {
    // 保留异常处理入口, 否则 d2j 会跳过仅异常路径可达的指令.
    private static final int FLAGS = DexFileReader.SKIP_ANNOTATION | DexFileReader.SKIP_FIELD_CONSTANT
            | DexFileReader.SKIP_DEBUG;

    // 当前工作区的资源快照.
    private final AndroidResources.Table table;
    // 本次调用允许返回的最大引用数.
    private final int limit;
    // 按原始类表和方法内的指令顺序收集.
    private final List<AndroidResources.Usage> usages = new ArrayList<>();

    // 每次扫描独享访问器状态.
    private DexResourceScanner(AndroidResources.Table table, int limit) {
        this.table = table;
        this.limit = limit;
    }

    /** 逐类读取原始 DEX, 达到上限后不再打开后续类. */
    static List<AndroidResources.Usage> scan(AndroidResources.Table table, byte[] dex, int limit) throws IOException {
        Objects.requireNonNull(table, "table");
        Objects.requireNonNull(dex, "dex");
        var scanner = new DexResourceScanner(table, limit);
        try {
            checkInterrupted();
            if (limit <= 0 || table.entries().isEmpty()) {
                return List.of();
            }
            var reader = new DexFileReader(dex);
            for (int i = 0; i < reader.getClassSize() && scanner.usages.size() < limit; i++) {
                checkInterrupted();
                reader.accept(scanner, i, FLAGS);
            }
            checkInterrupted();
        } catch (RuntimeException ex) {
            // d2j 会包装访问器异常, 取消不应被报告为 DEX 损坏.
            if (Thread.currentThread().isInterrupted()) {
                var interrupted = new InterruptedIOException("DEX 资源引用扫描已中断");
                interrupted.initCause(ex);
                throw interrupted;
            }
            throw new IOException("DEX 资源引用扫描失败", ex);
        }
        return List.copyOf(scanner.usages);
    }

    /** 跳过 R 类及其内部类, 避免把资源定义当成使用点. */
    @Override
    public DexClassVisitor visit(int access, String name, String parent, String[] interfaces) {
        String owner = name.substring(1, name.length() - 1);
        String simpleName = owner.substring(owner.lastIndexOf('/') + 1);
        if (simpleName.equals("R") || simpleName.startsWith("R$")) {
            return null;
        }
        String path = owner + ".class";
        return new DexClassVisitor() {
            /** 达到上限后不再解码后续方法体. */
            @Override
            public DexMethodVisitor visitMethod(int flags, Method method) {
                checkInterrupted();
                if (usages.size() >= limit) {
                    return null;
                }
                return new DexMethodVisitor() {
                    /** 重载方法按完整原始签名独立计数. */
                    @Override
                    public DexCodeVisitor visitCode() {
                        return new MethodCode(path, method.getName() + method.getDesc());
                    }
                };
            }
        };
    }

    // 保留中断标志供宿主任务调度器判断.
    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException();
        }
    }

    /** 复用 DexDisassembly 的节点顺序, 在入队前消费指令, 不保留方法树. */
    private final class MethodCode extends DexCodeNode {
        // 宿主使用的类路径.
        private final String path;
        // 方法名和描述符.
        private final String method;
        // 下一条非标签指令的零基序号.
        private int instruction;
        // 仅跟踪当前基本块中紧邻调用的常量, 遇到标签即失效.
        private int pendingRegister = -1;

        // 绑定当前方法的导航位置.
        private MethodCode(String path, String method) {
            this.path = path;
            this.method = method;
        }

        /** 标签不计数, 数组和分支数据共用其所属指令的位置. */
        @Override
        protected void add(DexStmtNode stmt) {
            checkInterrupted();
            int register = pendingRegister;
            pendingRegister = -1;
            if (stmt instanceof DexLabelStmtNode || usages.size() >= limit) {
                return;
            }
            switch (stmt) {
                case FieldStmtNode read when read.op == Op.SGET -> readField(read.field);
                case ConstStmtNode literal when literal.value instanceof Integer id -> {
                    int before = usages.size();
                    candidate(id, "dex-const");
                    if (before < usages.size()) {
                        pendingRegister = literal.a;
                    }
                }
                case MethodStmtNode call when register >= 0 -> checkArgument(call, register);
                case FillArrayDataStmtNode fill when fill.array instanceof int[] ids -> readArray(ids);
                case SparseSwitchStmtNode sparse -> {
                    for (int i = 0; i < sparse.cases.length && usages.size() < limit; i++) {
                        candidate(sparse.cases[i], "dex-switch");
                    }
                }
                case PackedSwitchStmtNode packed -> {
                    for (int i = 0; i < packed.labels.length && usages.size() < limit; i++) {
                        candidate(packed.firstCase + i, "dex-switch");
                    }
                }
                default -> { }
            }
            instruction++;
        }

        // 只接受平台声明的精确签名及同一实参寄存器, 不根据自定义方法名猜测资源语义.
        private void checkArgument(MethodStmtNode call, int register) {
            if ((call.op != Op.INVOKE_VIRTUAL && call.op != Op.INVOKE_VIRTUAL_RANGE)
                    || call.args.length != 2 || call.args[1] != register || call.args[0] == register) {
                return;
            }
            String type = switch (call.method.toString()) {
                case "Landroid/content/Context;->getString(I)Ljava/lang/String;",
                     "Landroid/content/res/Resources;->getString(I)Ljava/lang/String;",
                     "Landroid/content/Context;->getText(I)Ljava/lang/CharSequence;",
                     "Landroid/content/res/Resources;->getText(I)Ljava/lang/CharSequence;",
                     "Landroid/widget/TextView;->setText(I)V" -> "string";
                case "Landroid/app/Activity;->setContentView(I)V" -> "layout";
                case "Landroid/app/Activity;->findViewById(I)Landroid/view/View;",
                     "Landroid/view/View;->findViewById(I)Landroid/view/View;" -> "id";
                case "Landroid/widget/ImageView;->setImageResource(I)V" -> "drawable";
                default -> "";
            };
            var hit = usages.getLast();
            if (!type.isEmpty() && table.find(hit.id()).filter(e -> e.type().equals(type)).isPresent()) {
                usages.set(usages.size() - 1, new AndroidResources.Usage(hit.id(), path, method,
                        hit.instruction(), 0, "dex-argument", false));
            }
        }

        // 只认静态整型 R 字段, 不将其他包或框架中的同名字段归给应用.
        private void readField(Field field) {
            if (!"I".equals(field.getType()) || !field.getOwner().contains("/R$")) {
                return;
            }
            // d2j 的完整字段格式为 L包名/R$类型;->名称:I, 由资源表统一处理别名和冲突.
            table.resolve(field.toString()).ifPresent(entry -> usages.add(new AndroidResources.Usage(
                    entry.id(), path, method, instruction, 0, "dex-field", false)));
        }

        // 同一数组指令中重复的编号只有一个可导航位置, 只对命中项去重.
        private void readArray(int[] ids) {
            var seen = new HashSet<Integer>();
            for (int id : ids) {
                checkInterrupted();
                if (usages.size() >= limit) {
                    break;
                }
                if (table.find(id).isPresent() && seen.add(id)) {
                    usages.add(new AndroidResources.Usage(id, path, method, instruction, 0, "dex-array", true));
                }
            }
        }

        // 仅数值相等不能证明资源语义, 不把普通整数或浮点位模式标为已确认.
        private void candidate(int id, String kind) {
            checkInterrupted();
            if (table.find(id).isPresent()) {
                usages.add(new AndroidResources.Usage(id, path, method, instruction, 0, kind, true));
            }
        }
    }
}
