package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import com.bingbaihanji.bdec.ast.expr.BinExpr;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.emit.ExpressionEmitter;
import com.bingbaihanji.bdec.emit.IndentWriter;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 恢复每轮有一层或两层清理的整数循环. 只接受直线循环体和一对分别退出与回到循环头的清理臂. */
final class DexLoopFinally {
    // 每个请求独立建图, 指令序号只用于异常表.
    private final DexCode code;
    private final String owner;
    private final short[] words;
    private final Map<Integer, DexExceptionGraph.Node> nodes = new HashMap<>();
    private final Map<Integer, Integer> indexes = new HashMap<>();
    // 只有形参槽能跨迭代或进入 finally, 临时整数必须在本轮先定义再使用.
    private final Variable[] inputs;
    private final Set<String> names = new HashSet<>();
    // 每条指令恰好消费一次, 折叠指令不计入精确来源.
    private final IndentWriter writer = new IndentWriter();
    private final Map<Integer, Integer> lines = new HashMap<>();
    private final Set<Integer> structural = new HashSet<>();

    // 先由公共解码器验证操作数, 目标边界和异常分派.
    private DexLoopFinally(DexMethodAnalysis analysis, String owner) {
        var code = analysis.code;
        var graph = analysis.graph();
        require(graph.nodes().size() <= 256 && code.registers() <= 64);
        this.code = code;
        this.owner = owner;
        words = code.units();
        inputs = new Variable[code.registers()];
        for (var node : graph.nodes()) {
            nodes.put(node.pc(), node);
            indexes.put(node.pc(), indexes.size());
        }
        indexes.put(words.length, indexes.size());
    }

    /** 供整数原型分支调用. 双层时除了循环体, 三份内层清理各有一个外层 catch-all. */
    static Optional<DexFrontend.Preview> emit(DexCode code, String owner, String name, String[] params) {
        return emit(new DexMethodAnalysis(code), owner, name, params);
    }

    // 复用本次解码已经核准的指令边界和异常边.
    static Optional<DexFrontend.Preview> emit(DexMethodAnalysis analysis, String owner, String name, String[] params) {
        var code = analysis.code;
        try {
            require(code != null && params != null && DexTypes.validOwner(owner) && DexTypes.validName(name));
            int flags = code.accessFlags();
            require(Modifier.isStatic(flags)
                    && (flags & ~(Modifier.STATIC | Modifier.FINAL | 7)) == 0 && Integer.bitCount(flags & 7) <= 1);
            require(code.exceptions().isEmpty() && "".equals(code.signature()) && params.length == code.inputs());
            require((code.handlers().size() == 1 || code.handlers().size() == 4)
                    && code.handlers().stream().allMatch(handler -> handler.type() == null));
            return Optional.of(new DexLoopFinally(analysis, owner).method(name, params));
        } catch (IllegalArgumentException | IndexOutOfBoundsException invalid) {
            return Optional.empty();
        }
    }

    // 循环头的跳转必须直达最终返回, 只有顺序边进入保护区.
    private DexFrontend.Preview method(String name, String[] params) {
        writer.write(Modifier.toString(code.accessFlags())).write(" int ").write(name).write('(');
        for (int i = 0; i < params.length; i++) {
            require(DexTypes.validName(params[i]) && names.add(params[i]));
            writer.write(i == 0 ? "int " : ", int ").write(params[i]);
            int slot = inputs.length - params.length + i;
            inputs[slot] = variable(slot, params[i]);
        }
        writer.write(") {").newLine().indent();
        int head = 0;
        while (op(head) == 0) {
            mark(head, true);
            head = next(head);
        }
        condition(head, "while", true, inputs);
        var handler = code.handlers().getFirst();
        var edges = nodes.get(head).next();
        int exit = edges.getLast();
        require(op(exit) == 0x0f && edges.getFirst() == handler.start());
        String result = read(inputs, register(exit));
        boolean nested = code.handlers().size() == 4;
        if (nested) {
            writer.write("try {").newLine().indent();
        }
        writer.write("try {").newLine().indent();
        var slots = inputs.clone();
        int split = body(handler, slots);
        exits(split, head, exit, slots, nested);
        writer.dedent().write('}').newLine();
        mark(exit, false);
        writer.write("return ").write(result).write(';').newLine().dedent().write('}').newLine();
        require(lines.keySet().equals(nodes.keySet()));
        var protections = code.handlers().stream().map(h -> new DexFrontend.Protection(
                indexes.get(h.start()), indexes.get(h.end()), indexes.get(h.target()), null)).toList();
        return new DexFrontend.Preview(writer.toString(), lines, structural, protections);
    }

    // 调用失败时尚未写回结果. 保持每次求值独立成句, 后继调用和清理自然读取当时的参数值.
    private int body(DexCode.Handler handler, Variable[] slots) {
        int pc = handler.start();
        boolean protectedAction = false;
        while (!DexCondition.supports(op(pc))) {
            int opcode = op(pc);
            if (DexExceptionGraph.canThrow(opcode)) {
                require(nodes.get(pc).handlers().equals(List.of(handler)));
                protectedAction = true;
            }
            mark(pc, false);
            if (DexIntDecoder.width(opcode) > 0) {
                var step = DexIntDecoder.decode(words, pc, pc, 0, slots.clone());
                require(step != null);
                int dest = ((Variable) step.instruction().resultValue()).slot();
                assign(slots, dest);
                new ExpressionEmitter(writer).emit(DexMethodAst.value(step));
            } else {
                var call = call(pc, slots);
                if (call.dest() >= 0) {
                    pc = next(pc);
                    mark(pc, false);
                    assign(slots, call.dest());
                }
                invoke(call);
            }
            writer.write(';').newLine();
            pc = next(pc);
        }
        require(protectedAction && handler.end() <= pc);
        return pc;
    }

    // 从两条正常边的尾指令判定方向, 不依赖清理副本在文件中的排列顺序.
    private void exits(int split, int head, int exit, Variable[] slots, boolean nested) {
        var edges = nodes.get(split).next();
        int first = edges.getFirst();
        int second = edges.getLast();
        int leftCleanup = nested ? afterInner(first) : first;
        int rightCleanup = nested ? afterInner(second) : second;
        int left = next(leftCleanup);
        int right = next(rightCleanup);
        boolean firstLoops = jump(left, head);
        require(firstLoops != jump(right, head));
        int stop = firstLoops ? right : left;
        // release 可能把跳到共享返回的 goto 替换为同槽 return.
        require(jump(stop, exit) || op(stop) == 0x0f && register(stop) == register(exit));
        condition(split, "if", !firstLoops, slots);
        mark(stop, true);
        writer.write("break;").newLine().dedent().write('}').newLine();
        mark(firstLoops ? left : right, true);
        writer.write("continue;").newLine().dedent();

        int caught = code.handlers().getFirst().target();
        if (nested) {
            int outer = code.handlers().get(1).target();
            cleanup(first, second, caught, outer);
            writer.dedent();
            caught = outer;
        }
        cleanup(leftCleanup, rightCleanup, caught, -1);
    }

    // 同一层的三份清理必须调用同一方法并读取相同的形参槽. 最外层失败直接离开方法.
    private void cleanup(int first, int second, int caught, int outer) {
        require(op(caught) == 0x0d);
        int exceptional = next(caught);
        int rethrow = outer < 0 ? next(exceptional) : afterInner(exceptional);
        require(op(rethrow) == 0x27 && register(rethrow) == register(caught));
        if (outer >= 0) {
            // 内层清理抛出的新异常和清理成功后重抛的旧异常必须走同一外层分派.
            require(outer != caught);
            requireOuter(first, next(first), outer);
            requireOuter(second, next(second), outer);
            requireOuter(exceptional, rethrow + nodes.get(rethrow).width(), outer);
            require(nodes.get(rethrow).handlers().equals(nodes.get(exceptional).handlers()));
        } else {
            require(nodes.get(first).handlers().isEmpty() && nodes.get(second).handlers().isEmpty()
                    && nodes.get(exceptional).handlers().isEmpty() && nodes.get(rethrow).handlers().isEmpty());
        }
        var action = call(exceptional, inputs);
        require(action.resultType().equals(JavaType.VOID) && action.equals(call(first, inputs))
                && action.equals(call(second, inputs)));
        // 内层保存的异常在外层入口仍可能占用整数槽, 不能只排除当前层的保存槽.
        int innerSlot = register(code.handlers().getFirst().target());
        require(action.arguments().stream().noneMatch(arg -> arg.slot() == register(caught)
                || arg.slot() == innerSlot));
        mark(caught, true);
        mark(rethrow, true);
        writer.write("} finally {").newLine().indent();
        for (int pc : List.of(first, second, exceptional)) {
            mark(pc, true);
            if (outer >= 0 && op(next(pc)) == 0) {
                mark(next(pc), true);
            }
        }
        invoke(action);
        writer.write(';').newLine().dedent().write('}').newLine();
    }

    // debug 可能在内层清理后插入一条 nop, 不能跨过其他操作寻找外层调用或重抛.
    private int afterInner(int pc) {
        int following = next(pc);
        return op(following) == 0 ? next(following) : following;
    }

    // 按实际指令边界验证保护范围, 不按副本在文件中的排列顺序推断异常边.
    private void requireOuter(int start, int end, int outer) {
        require(nodes.get(start).handlers().equals(List.of(new DexCode.Handler(start, end, outer, null))));
    }

    // 仅解码静态整数调用, 排除限定名被局部变量遮蔽的情况.
    private DexInvokeDecoder.Call call(int pc, Variable[] slots) {
        require(op(pc) == 0x71 || op(pc) == 0x77);
        var method = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
        require(method != null && method.descriptor() != null && method.descriptor().matches("\\(I{0,64}\\)[IV]"));
        var call = DexInvokeDecoder.decode(code, owner, words, pc, slots);
        require(call != null);
        String type = method.owner();
        int slash = type.indexOf('/');
        require(!names.contains(slash < 0 ? type : type.substring(0, slash)));
        return call;
    }

    // 所有调用使用完整类名和已验证的整数槽, 不移动实参求值.
    private void invoke(DexInvokeDecoder.Call call) {
        writer.write(call.method().owner().replace('/', '.')).write('.').write(call.method().name()).write('(');
        writer.write(String.join(", ", call.arguments().stream().map(Variable::name).toList())).write(')');
    }

    // 为本轮新出现的临时槽声明局部变量, 参数槽则始终原地更新.
    private void assign(Variable[] slots, int dest) {
        if (slots[dest] == null) {
            String name = "v" + dest;
            require(names.add(name));
            slots[dest] = variable(dest, name);
            writer.write("int ");
        }
        writer.write(slots[dest].name()).write(" = ");
    }

    // 变量身份对应可变的整数槽, 不把参数当作循环不变量.
    private static Variable variable(int slot, String name) {
        var value = new Variable(slot, 0, JavaType.INT, false, slot);
        value.setName(name);
        return value;
    }

    // 只引用已定义的整数槽.
    private static String read(Variable[] slots, int slot) {
        require(slots[slot] != null);
        return slots[slot].name();
    }

    // 保留原比较操作, 顺序边作为真臂时对整个表达式取反.
    private void condition(int pc, String keyword, boolean inverse, Variable[] slots) {
        var test = DexCondition.readSigned(words, pc, slots.length).orElseThrow(IllegalArgumentException::new);
        var left = new VarExpr(read(slots, test.left()));
        var right = test.right() < 0 ? new LitExpr(0, JavaType.INT) : new VarExpr(read(slots, test.right()));
        mark(pc, false);
        writer.write(keyword).write(inverse ? " (!(" : " (");
        new ExpressionEmitter(writer).emit(new BinExpr(test.operator(), left, right));
        writer.write(inverse ? ")) {" : ") {").newLine().indent();
    }

    // 跳转只能回到原循环头或到达相同的返回点.
    private boolean jump(int pc, int target) {
        return op(pc) >= 0x28 && op(pc) <= 0x2a && next(pc) == target;
    }

    // 读取直线指令的唯一正常后继.
    private int next(int pc) {
        var edges = nodes.get(pc).next();
        require(edges.size() == 1);
        return edges.getFirst();
    }

    // 图中的地址已通过指令边界验证.
    private int op(int pc) {
        return words[pc] & 255;
    }

    // 读取单寄存器指令的 AA 字段.
    private int register(int pc) {
        return Short.toUnsignedInt(words[pc]) >>> 8;
    }

    // 拒绝共用非预期尾部或重复经过同一条指令.
    private void mark(int pc, boolean folded) {
        require(lines.putIfAbsent(pc, writer.currentLine()) == null);
        if (folded) {
            structural.add(pc);
        }
    }
}
