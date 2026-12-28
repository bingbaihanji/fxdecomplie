package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ast.expr.BinExpr;
import com.bingbaihanji.bdec.ast.expr.LitExpr;
import com.bingbaihanji.bdec.ast.expr.VarExpr;
import com.bingbaihanji.bdec.emit.ExpressionEmitter;
import com.bingbaihanji.bdec.emit.IndentWriter;
import com.bingbaihanji.bdec.type.JavaType;

import java.lang.reflect.Modifier;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 在已验证的异常区间上输出前向分支. 每条原指令只能被消费一次, 禁止丢弃未识别的尾部. */
final class DexProtectedEmitter {
    // 表示后继为方法出口, 不与任何真实地址混用.
    private static final int EXIT = -1;
    // 当前请求私有的结构计划和输出状态.
    private final DexProtectedPlan plan;
    private final DexProtectedValues values;
    private final IndentWriter writer = new IndentWriter();
    private final ExpressionEmitter expressions = new ExpressionEmitter(writer);
    private final Map<Integer, Integer> lines = new HashMap<>();
    private final Set<Integer> structural = new HashSet<>();

    // 在任何输出前完成数据流和异常分派校验.
    private DexProtectedEmitter(DexProtectedPlan plan) {
        this.plan = plan;
        values = plan.values;
    }

    /** 只有完整且无歧义的代码单元覆盖才能成为公开预览. */
    static Optional<DexFrontend.Preview> emit(DexCode code, String owner, String name, String[] params) {
        return emit(new DexMethodAnalysis(code), owner, name, params);
    }

    // 复用本次解码已经核准的指令边界和异常边.
    static Optional<DexFrontend.Preview> emit(DexMethodAnalysis analysis, String owner, String name, String[] params) {
        var code = analysis.code;
        try {
            var plan = new DexProtectedPlan(analysis, owner);
            require(params.length == code.registers() - plan.values.firstParameter());
            var emitter = new DexProtectedEmitter(plan);
            return Optional.of(emitter.method(code, name, params));
        } catch (IllegalArgumentException | IndexOutOfBoundsException invalid) {
            return Optional.empty();
        }
    }

    // 参数保持只读, 当其物理槽需要参与可变 PHI 时建立独立的整数局部变量.
    private DexFrontend.Preview method(DexCode code, String name, String[] params) {
        String flags = Modifier.toString(code.accessFlags());
        if (!flags.isEmpty()) {
            writer.write(flags).space();
        }
        writer.write("int ").write(name).write('(');
        for (int i = 0; i < params.length; i++) {
            writer.write(i == 0 ? "int " : ", int ").write(params[i]);
        }
        writer.write(") {").newLine().indent();
        var locals = new BitSet();
        for (int pc : plan.nodes.keySet()) {
            if (values.writesInt(pc) && !values.unusedCopy(pc)) {
                locals.set(values.destination(pc));
            }
        }
        locals.stream().forEach(slot -> {
            writer.write("int v" + slot);
            if (values.needsInput(slot)) {
                writer.write(" = " + params[slot - values.firstParameter()]);
            }
            writer.write(';').newLine();
        });
        path(0, plan.start, 0, false);
        if (!plan.arms.isEmpty()) {
            writer.write("try {").newLine().indent();
        }
        if (plan.resources != null) {
            resources(plan.resources);
        } else if (plan.stack != null) {
            finallyStack();
        } else {
            path(plan.start, plan.sharedReturn, 0, false);
        }
        for (var arm : plan.arms) {
            writer.dedent();
            for (int pc : arm.prefix()) {
                mark(pc, true);
            }
            writer.write("} catch (").write(arm.type().replace('/', '.')).write(" ignored) {").newLine().indent();
            if (plan.sharedReturn < 0) {
                path(arm.body(), EXIT, 0, false);
            }
        }
        if (!plan.arms.isEmpty()) {
            writer.dedent().write('}').newLine();
        }
        if (plan.sharedReturn >= 0) {
            path(plan.sharedReturn, EXIT, 0, false);
        }
        writer.dedent().write('}').newLine();
        require(plan.nodes.keySet().equals(lines.keySet()));
        return new DexFrontend.Preview(writer.toString(), lines, structural, plan.protections);
    }

    // 前向条件仅允许完整菱形或两臂独立返回. 不内联跨异常边的副作用.
    private void path(int pc, int stop, int depth, boolean inside) {
        require(depth <= 32);
        while (pc != stop) {
            require(pc >= 0 && (stop < 0 || pc < stop) && !lines.containsKey(pc));
            var node = plan.nodes.get(pc);
            if (!inside && plan.cleanup != null && pc == plan.cleanup.start()) {
                pc = cleanup(plan.cleanup, depth);
            } else if (plan.stack != null && plan.stack.releases().contains(pc)) {
                pc = node.next().getFirst();
            } else if (!plan.monitors.isEmpty() && plan.op(pc) == 0x1d) {
                int enter = pc;
                var region = plan.monitors.stream().filter(r -> r.start() == enter).findFirst();
                pc = cleanup(region.orElseThrow(IllegalArgumentException::new), depth);
            } else if (node.next().size() == 2) {
                int first = node.next().getFirst();
                int second = node.next().getLast();
                int join = plan.join(first, second);
                require(stop < 0 || join >= 0 && join <= stop);
                boolean invert = second == join;
                condition(pc, invert);
                path(invert ? first : second, join, depth + 1, inside);
                writer.dedent();
                if (!invert && plan.op(first) >= 0x28 && plan.op(first) <= 0x2a
                        && plan.nodes.get(first).next().getFirst() == join && first != join) {
                    // 空臂只有跳转时关联到 if 的闭括号, 不生成空 else.
                    mark(first, true);
                } else if (!invert && first != join) {
                    writer.write("} else {").newLine().indent();
                    path(first, join, depth + 1, inside);
                    writer.dedent();
                }
                writer.write('}').newLine();
                pc = join;
            } else {
                statement(pc);
                pc = node.next().isEmpty() ? EXIT : node.next().getFirst();
            }
        }
    }

    // 比较表达式和普通方法使用相同的运算符与括号规则.
    private void condition(int pc, boolean invert) {
        var test = DexCondition.read(plan.words, pc, 256).orElseThrow(IllegalArgumentException::new);
        var left = new VarExpr(values.integer(pc, test.left()));
        var right = test.right() < 0 ? new LitExpr(0, JavaType.INT) : new VarExpr(values.integer(pc, test.right()));
        mark(pc, false);
        writer.write(invert ? "if (!(" : "if (");
        expressions.emit(new BinExpr(test.operator(), left, right));
        writer.write(invert ? ")) {" : ") {").newLine().indent();
    }

    // 保留独立的正常和异常关闭动作. 内层异常处理本身也在外层保护范围中.
    private void resources(DexResourceStack stack) {
        for (var layer : stack.layers()) {
            statement(layer.init());
            writer.write("try {").newLine().indent();
        }
        statement(stack.body());
        statement(stack.result());
        for (var layer : stack.layers().reversed()) {
            writer.dedent();
            mark(layer.primary(), true);
            writer.write("} catch (java.lang.Throwable caught" + layer.primary() + ") {").newLine().indent();
            writer.write("try {").newLine().indent();
            statement(layer.failedClose());
            writer.dedent();
            mark(layer.secondary(), true);
            writer.write("} catch (java.lang.Throwable caught" + layer.secondary() + ") {").newLine().indent();
            statement(layer.suppress());
            writer.dedent();
            mark(layer.jump(), true);
            writer.write('}').newLine();
            mark(layer.rethrow(), false);
            writer.write("throw caught" + layer.primary() + ";").newLine();
            writer.dedent().write('}').newLine();
            statement(layer.close());
        }
        statement(stack.ret());
    }

    // 把所有退出臂包入相同的清理栈, 即使内层清理抛错也会执行外层清理.
    private void finallyStack() {
        for (var ignored : plan.stack.layers()) {
            writer.write("try {").newLine().indent();
        }
        path(0, EXIT, 0, false);
        for (var layer : plan.stack.layers()) {
            writer.dedent();
            layer.structural().forEach(pc -> mark(pc, true));
            writer.write("} finally {").newLine().indent();
            for (var action : layer.actions()) {
                // 异常副本与其他出口的同一动作指向本行, 不与相邻清理动作混用.
                mark(action.exceptional(), true);
                action.copies().stream().skip(1).forEach(pc -> mark(pc, true));
                int first = action.copies().getFirst();
                statement(first);
                if (action.copies().size() > 1) {
                    structural.add(first);
                }
            }
            writer.dedent().write('}').newLine();
        }
    }

    // 在正常出口之前关闭保护区. 清理成功才执行后续返回, 清理失败由外层 catch 接收.
    private int cleanup(DexCleanupRegion region, int depth) {
        int entry = region.start();
        if (region.lock() == null) {
            writer.write("try {").newLine().indent();
        } else {
            mark(entry, false);
            writer.write("synchronized (").write(region.lock()).write(") {").newLine().indent();
            entry = plan.nodes.get(entry).next().getFirst();
        }
        path(entry, region.release(), depth + 1, true);
        writer.dedent();
        for (int pc : region.exceptional()) {
            mark(pc, true);
        }
        if (region.lock() == null) {
            writer.write("} finally {").newLine().indent();
            statement(region.release());
            writer.dedent();
        } else {
            mark(region.release(), true);
        }
        writer.write('}').newLine();
        return region.resume();
    }

    // 合并后没有独立求值的 nop, goto 和复制只关联到结构, 不虚构 Java 语句.
    private void statement(int pc) {
        int op = plan.op(pc);
        var call = values.call(pc);
        if (call != null) {
            mark(pc, false);
            if (call.constructor()) {
                var pair = values.pair(pc);
                mark(pair.allocation(), true);
                writer.write(call.receiver()).write(" object" + pc + " = new ").write(call.receiver());
            } else {
                if (pc + 3 < plan.words.length && plan.op(pc + 3) == 0x0a) {
                    writer.write("v" + values.destination(pc + 3) + " = ");
                }
                writer.write(call.receiver()).write('.').write(call.method().name());
            }
            writer.write('(').write(String.join(", ", call.arguments())).write(");").newLine();
        } else if (values.unusedCopy(pc)) {
            mark(pc, true);
        } else if (values.expression(pc) != null) {
            mark(pc, false);
            writer.write("v" + values.destination(pc) + " = ");
            expressions.emit(DexMethodAst.value(values.expression(pc)));
            writer.write(';').newLine();
        } else if (op == 0x0f) {
            mark(pc, false);
            writer.write("return ").write(values.integer(pc, Short.toUnsignedInt(plan.words[pc]) >>> 8));
            writer.write(';').newLine();
        } else if (op == 0x0a) {
            require(lines.containsKey(pc - 3));
            lines.put(pc, lines.get(pc - 3));
        } else if (op == 0x22) {
            // 分配由经过验证的唯一构造调用登记, 不能把跨越的 move 当作构造来源.
            require(plan.nodes.get(pc).next().size() == 1);
        } else {
            require(op == 0 || op >= 7 && op <= 9 || op >= 0x28 && op <= 0x2a);
            mark(pc, true);
        }
    }

    // 禁止重复消费. 清理副本, 处理器前缀和合并的分配点不标记为精确行.
    private void mark(int pc, boolean inferred) {
        require(lines.putIfAbsent(pc, writer.currentLine()) == null);
        if (inferred) {
            structural.add(pc);
        }
    }
}
