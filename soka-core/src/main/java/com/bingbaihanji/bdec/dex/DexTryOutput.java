package com.bingbaihanji.bdec.dex;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 异常区与同步区的公共源码片段和位置表. 不选择处理器, 不改变保护范围. */
final class DexTryOutput {
    private final DexTypedMethod method;
    private final String result;
    private final int limit;
    private final Map<Integer, Integer> lines = new HashMap<>();
    private final Set<Integer> structural = new HashSet<>();
    private final StringBuilder source;
    private int line = 2;

    // 绑定当前方法的原型与代码长度, 不跨解码尝试共享状态.
    DexTryOutput(DexTypedMethod method, String result, String header, int limit) {
        this.method = method;
        this.result = result;
        this.limit = limit;
        source = new StringBuilder(header);
    }

    // 构造器的委托调用已有行号, 不参与保护区内分支的重新定位.
    void prelude(DexFrontend.Preview prelude) {
        lines.putAll(prelude.lines());
        structural.addAll(prelude.structural());
        line = (int) prelude.source().lines().count() + 1;
    }

    // 共享对齐指令在到达汇合语句前仅登记结构属性.
    void infer(int pc) {
        structural.add(pc);
    }

    // 只有结构性来源才能延后定位.
    boolean inferred(int pc) {
        return structural.contains(pc);
    }

    // 所有原始指令都必须定位, 包括被合并的清理副本.
    DexFrontend.Preview finish(Set<Integer> instructions, List<DexFrontend.Protection> protections) {
        require(instructions.equals(lines.keySet()));
        return new DexFrontend.Preview(source.append("}\n").toString(), lines, structural, protections);
    }

    // 两臂独立求值, 只在各自末尾转存, 公共字段写入及其异常边仍留在汇合点.
    void forwardChoice(DexTypedSsa ssa, int pc, DexCondition test, int jump, int merge,
                       DexTypedRegisters slots, int depth) {
        String predicate = DexPureChoice.predicate(slots, test, true);
        var choice = DexMonitorChoice.decode(method, ssa, slots, result, pc, jump, test.target(), merge);
        String indent = "    ".repeat(depth + 1);
        for (var item : choice.values()) {
            write(indent + item.type() + " " + item.name() + ";");
        }
        mark(pc, false);
        write(indent + "if (" + predicate + ") {");
        append(choice.first(), depth + 1);
        for (var item : choice.values()) {
            write(indent + "    " + item.name() + " = " + item.first() + ";");
        }
        mark(jump, true);
        write(indent + "} else {");
        append(choice.second(), depth + 1);
        for (var item : choice.values()) {
            write(indent + "    " + item.name() + " = " + item.second() + ";");
        }
        write(indent + "}");
    }

    // 复用直线寄存器解码器, 仅平移片段行号, 不重新猜测原型或定义.
    void append(int start, int end, DexTypedRegisters slots, boolean returning, int depth) {
        require(start <= end && end <= limit && (!returning || start < end));
        append(method.segment(start, end, result, slots, returning), depth);
    }

    // 平移已验证片段的行表, 调用和结果的精确来源保持在同一行.
    void append(DexFrontend.Preview part, int depth) {
        var body = part.source().lines().toList();
        part.lines().forEach((pc, row) -> {
            require((row <= body.size() || row == body.size() + 1 && part.structural().contains(pc))
                    && lines.putIfAbsent(pc, line + row - 1) == null);
        });
        structural.addAll(part.structural());
        for (String statement : body) {
            write("    ".repeat(depth) + statement);
        }
    }

    // 折叠的跳板和处理器入口不算精确来源.
    void mark(int pc, boolean inferred) {
        require(lines.putIfAbsent(pc, line) == null);
        if (inferred) {
            structural.add(pc);
        }
    }

    // 行号从方法签名开始, 每次写入一个完整行.
    void write(String statement) {
        require(source.length() + statement.length() < 65536);
        source.append(statement).append('\n');
        line++;
    }
}
