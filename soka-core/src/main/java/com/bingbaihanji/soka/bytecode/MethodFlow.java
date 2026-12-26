package com.bingbaihanji.soka.bytecode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.IntUnaryOperator;

/** 方法内的原始指令与控制转移. 位置统一为可执行指令序号, 不使用源码行或字节偏移. */
public record MethodFlow(String descriptor, List<Instruction> instructions,
                         Map<Integer, List<Target>> transfers, List<Handler> handlers) {
    /** 未记录转移的指令顺序执行, 显式空后继表示返回或抛出. */
    public MethodFlow {
        instructions = List.copyOf(instructions);
        transfers = Map.copyOf(transfers);
        handlers = List.copyOf(handlers);
    }

    /** 原始助记符与带操作数的显示文本. */
    public record Instruction(String opcode, String text) { }

    /** 跳转的目标指令和分支说明. */
    public record Target(int index, String label) { }

    /** 异常保护范围为 [start,end), handler 指向处理器首条指令. */
    public record Handler(int start, int end, int handler, String type) { }

    /** 条件成立时跳转, 不成立时执行下一条. 无条件跳转无顺序后继. */
    public static List<Target> jump(int index, int target, boolean conditional) {
        return conditional ? List.of(new Target(target, "true"), new Target(index + 1, "false"))
                : List.of(new Target(target, ""));
    }

    /** 合并指向同一指令的分支, 保留每个键值和默认目标. */
    public static List<Target> cases(int count, IntUnaryOperator key, IntUnaryOperator target, int fallback) {
        var groups = new LinkedHashMap<Integer, StringJoiner>();
        for (int i = 0; i < count; i++) {
            groups.computeIfAbsent(target.applyAsInt(i), _ -> new StringJoiner(", ", "case ", ""))
                    .add(Integer.toString(key.applyAsInt(i)));
        }
        groups.computeIfAbsent(fallback, _ -> new StringJoiner(", ")).add("default");
        var result = new ArrayList<Target>(groups.size());
        groups.forEach((index, label) -> result.add(new Target(index, label.toString())));
        return List.copyOf(result);
    }
}
