package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.emit.IndentWriter;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 从两个返回出口和逐层重抛链恢复带单个类型捕获的 finally 栈. */
final class DexCatchFinally {
    // 仅接受已知非受检类型, 不加载输入提供的类.
    private static final Set<String> UNCHECKED = Set.of("java/lang/IllegalArgumentException",
            "java/lang/IllegalStateException", "java/lang/ArithmeticException", "java/lang/NullPointerException",
            "java/lang/NumberFormatException", "java/lang/RuntimeException", "java/lang/Error");
    // 原始指令和调用前的到达定义.
    private final DexExceptionGraph graph;
    private final short[] words;
    private final DexProtectedValues values;
    // 代码单元地址到指令序号, 包括异常区间的尾边界.
    private final Map<Integer, Integer> indexes = new HashMap<>();
    // 将 SSA 的只读输入名还原为调用方提供的参数名.
    private final Map<String, String> parameters = new HashMap<>();
    // 每条指令只登记一次, 清理副本和隐式控制流不作精确来源.
    private final IndentWriter writer = new IndentWriter();
    private final Map<Integer, Integer> lines = new HashMap<>();
    private final Set<Integer> structural = new HashSet<>();

    /** 保存求值调用, 结果槽定义, 从内到外的清理副本和最终返回. */
    private record Exit(int call, int result, List<Integer> actions, int ret) {}

    /** 由整数原型入口调用, 不依赖旧保护区识别器已执行任何校验. */
    static Optional<DexFrontend.Preview> emit(DexCode code, String owner, String name, String[] params) {
        return emit(new DexMethodAnalysis(code), owner, name, params);
    }

    // 复用本次解码已经核准的指令边界和异常边.
    static Optional<DexFrontend.Preview> emit(DexMethodAnalysis analysis, String owner, String name, String[] params) {
        var code = analysis.code;
        try {
            require(code != null && DexTypes.validOwner(owner) && DexTypes.validName(name) && params != null);
            int flags = code.accessFlags();
            int allowed = Modifier.PUBLIC | Modifier.PRIVATE | Modifier.PROTECTED | Modifier.STATIC | Modifier.FINAL;
            require((flags & ~allowed) == 0 && Integer.bitCount(flags & 7) <= 1 && code.exceptions().isEmpty());
            require(params.length <= 64 && code.inputs() == params.length + (Modifier.isStatic(flags) ? 0 : 1));
            var typed = code.handlers().stream().filter(h -> h.type() != null).findFirst()
                    .orElseThrow(IllegalArgumentException::new);
            require(UNCHECKED.contains(typed.type()) && code.handlers().stream().anyMatch(h -> h.type() == null));
            var emitter = new DexCatchFinally(analysis, owner, params);
            return Optional.of(emitter.method(code, name, params, typed));
        } catch (IllegalArgumentException | IndexOutOfBoundsException invalid) {
            return Optional.empty();
        }
    }

    // 建图后排除没有覆盖任何可抛指令的区间, 只保留整数调用和清理所需的指令.
    private DexCatchFinally(DexMethodAnalysis analysis, String owner, String[] params) {
        var code = analysis.code;
        graph = analysis.graph();
        words = code.units();
        var used = new HashSet<DexCode.Handler>();
        for (var node : graph.nodes()) {
            int pc = node.pc();
            indexes.put(pc, indexes.size());
            used.addAll(node.handlers());
            int op = op(pc);
            if (DexInvokeDecoder.width(op) != 0) {
                var target = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
                require(target != null && target.owner() != null && target.descriptor() != null
                        && target.descriptor().matches("\\(I*\\)[IV]"));
            } else {
                require(op == 0 || op == 0x0a || op == 0x0d || op == 0x0f || op >= 0x27 && op <= 0x2a);
            }
        }
        require(used.size() == code.handlers().size());
        indexes.put(words.length, indexes.size());
        values = new DexProtectedValues(code, graph, owner);
        for (int i = 0; i < params.length; i++) {
            require(DexTypes.validName(params[i]) && !params[i].equals("ignored")
                    && !parameters.containsValue(params[i]));
            parameters.put("p" + i, params[i]);
        }
    }

    // 两条返回路径共享的后缀从 catch 所在层开始, 更内层的清理失败也必须经过该 catch.
    private DexFrontend.Preview method(DexCode code, String name, String[] params, DexCode.Handler typed) {
        var normal = exit(0);
        int entry = typed.target();
        var recovery = exit(op(entry) == 0x0d ? next(entry) : entry);
        int depth = normal.actions.size();
        int catchLayer = depth - recovery.actions.size();
        require(depth <= 16 && catchLayer >= 0 && catchLayer < depth);
        String flags = Modifier.toString(code.accessFlags());
        if (!flags.isEmpty()) {
            writer.write(flags).space();
        }
        writer.write("int ").write(name).write('(');
        for (int i = 0; i < params.length; i++) {
            writer.write(i == 0 ? "int " : ", int ").write(params[i]);
        }
        writer.write(") {").newLine().indent();
        for (int i = 0; i < depth; i++) {
            writer.write("try {").newLine().indent();
        }
        emitReturn(normal);
        int body = normal.call;
        int recovered = recovery.call;
        for (int i = 0; i < depth; i++) {
            var handlers = handlers(body);
            require(handlers.size() == (i == catchLayer ? 2 : 1));
            var fallback = handlers.getLast();
            require(fallback.type() == null);
            if (i == catchLayer) {
                require(matches(handlers.getFirst(), typed));
                if (entry != recovery.call) {
                    mark(entry, true);
                }
                writer.dedent().write("} catch (").write(typed.type().replace('/', '.'))
                        .write(" ignored) {").newLine().indent();
                emitReturn(recovery);
            }
            int action = normal.actions.get(i);
            writer.dedent();
            int cleanup = verifyUnwind(fallback.target(), action);
            writer.write("} finally {").newLine().indent();
            // 异常副本与正常出口共享清理语句, 只有处理器入口和重抛定位到 finally 头.
            mark(cleanup, true);
            if (i >= catchLayer) {
                // 恢复调用出错不能再进入本层 catch, 但一定要进入同一个清理入口.
                require(handlers(recovered).size() == 1 && matches(handlers(recovered).getFirst(), fallback));
                recovered = recovery.actions.get(i - catchLayer);
                DexCleanupRegion.verifyCall(graph, words, values, 0, action, recovered);
                mark(recovered, true);
            }
            mark(action, true);
            writer.write(call(action)).write(';').newLine();
            writer.dedent().write('}').newLine();
            body = action;
        }
        require(handlers(body).isEmpty() && handlers(recovered).isEmpty());
        writer.dedent().write('}').newLine();
        require(lines.size() == graph.nodes().size());
        var protections = code.handlers().stream().map(h -> new DexFrontend.Protection(indexes.get(h.start()),
                indexes.get(h.end()), indexes.get(h.target()), h.type())).toList();
        return new DexFrontend.Preview(writer.toString(), lines, structural, protections);
    }

    // 返回值只能来自首个调用, 中间仅允许不写寄存器的清理调用.
    private Exit exit(int pc) {
        require(values.call(pc) != null);
        int result = next(pc);
        require(op(result) == 0x0a);
        var actions = new ArrayList<Integer>();
        int ret = next(result);
        while (values.call(ret) != null) {
            actions.add(ret);
            ret = next(ret);
        }
        require(op(ret) == 0x0f && Short.toUnsignedInt(words[ret]) >>> 8 == values.destination(result));
        return new Exit(pc, result, List.copyOf(actions), ret);
    }

    // 清理副本失败与原异常重抛必须具有和正常清理完全相同的外层分派.
    private int verifyUnwind(int entry, int action) {
        require(op(entry) == 0x0d);
        mark(entry, true);
        int pc = next(entry);
        int cleanup = -1;
        while (op(pc) != 0x27) {
            if (values.call(pc) != null) {
                require(cleanup < 0);
                DexCleanupRegion.verifyCall(graph, words, values, 0, action, pc);
                verifyOuter(action, pc);
                cleanup = pc;
            } else {
                mark(pc, true);
                require(op(pc) == 0 || op(pc) >= 0x28 && op(pc) <= 0x2a);
            }
            pc = next(pc);
        }
        require(cleanup >= 0 && values.reference(pc, Short.toUnsignedInt(words[pc]) >>> 8).equals("caught" + entry));
        verifyOuter(action, pc);
        mark(pc, true);
        return cleanup;
    }

    // 不同代码区间只比较有序分派, 不比较起止地址.
    private void verifyOuter(int action, int pc) {
        var expected = handlers(action);
        var actual = handlers(pc);
        require(expected.size() == actual.size());
        for (int i = 0; i < expected.size(); i++) {
            require(matches(expected.get(i), actual.get(i)));
        }
    }

    // 捕获类型和目标地址必须同时一致.
    private static boolean matches(DexCode.Handler a, DexCode.Handler b) {
        return a.target() == b.target() && java.util.Objects.equals(a.type(), b.type());
    }

    // 调用和结果保存共享精确行, 跨清理提前表达的返回只作结构锚点.
    private void emitReturn(Exit exit) {
        mark(exit.call, false);
        mark(exit.result, false);
        mark(exit.ret, true);
        writer.write("return ").write(call(exit.call)).write(';').newLine();
    }

    // 只内联原始整数参数, 禁止引用已折叠的结果槽或被局部变量遮蔽的静态类名.
    private String call(int pc) {
        var call = values.call(pc);
        String receiver = call.receiver();
        String root = receiver.split("\\.", 2)[0];
        require(!parameters.containsValue(root) && !root.equals("ignored"));
        var args = new ArrayList<String>();
        for (String argument : call.arguments()) {
            require(parameters.containsKey(argument));
            args.add(parameters.get(argument));
        }
        return receiver + "." + call.method().name() + "(" + String.join(", ", args) + ")";
    }

    // 禁止普通路径和异常路径重复消费同一指令.
    private void mark(int pc, boolean inferred) {
        require(lines.putIfAbsent(pc, writer.currentLine()) == null);
        if (inferred) {
            structural.add(pc);
        }
    }

    // 仅沿 SSA 已验证的严格前向单后继推进.
    private int next(int pc) {
        var next = graph.nodes().get(indexes.get(pc)).next();
        require(next.size() == 1);
        return next.getFirst();
    }

    // 获取真实可抛指令的有序处理器列表.
    private List<DexCode.Handler> handlers(int pc) {
        return graph.nodes().get(indexes.get(pc)).handlers();
    }

    // 提取操作码低字节.
    private int op(int pc) {
        return words[pc] & 255;
    }
}
