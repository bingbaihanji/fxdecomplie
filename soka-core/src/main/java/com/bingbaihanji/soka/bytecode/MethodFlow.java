package com.bingbaihanji.soka.bytecode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntUnaryOperator;
import java.util.stream.Collectors;

/** 方法内的原始指令与控制转移. 位置统一为可执行指令序号, 不使用源码行或字节偏移. */
public record MethodFlow(String descriptor, List<Instruction> instructions,
                         Map<Integer, List<Target>> transfers, List<Handler> handlers) {
    /** 未记录转移的指令顺序执行, 显式空后继表示返回或抛出. */
    public MethodFlow {
        instructions = List.copyOf(instructions);
        transfers = Map.copyOf(transfers);
        handlers = List.copyOf(handlers);
    }

    /** 原始指令和显示文本. DEX 偏移以 16 位代码单元计, 原始调试行未知时为 -1. */
    public record Instruction(String opcode, String text, int dexOffset, int debugLine) {
        /** JVM 指令没有 DEX 代码单元地址. */
        public Instruction(String opcode, String text) {
            this(opcode, text, -1, -1);
        }
    }

    /** 跳转的目标指令和分支说明. */
    public record Target(int index, String label, List<Integer> cases, boolean fallback) {
        /** 保持分支键与图快照一致. */
        public Target {
            cases = List.copyOf(cases);
        }

        /** 普通跳转不含 switch 键. */
        public Target(int index, String label) {
            this(index, label, List.of(), false);
        }
    }

    /** 异常保护范围为 [start,end), handler 指向处理器首条指令. */
    public record Handler(int start, int end, int handler, String type) { }

    /** 条件成立时跳转, 不成立时执行下一条. 无条件跳转无顺序后继. */
    public static List<Target> jump(int index, int target, boolean conditional) {
        return conditional ? List.of(new Target(target, "true"), new Target(index + 1, "false"))
                : List.of(new Target(target, ""));
    }

    /** 合并指向同一指令的分支, 保留每个键值和默认目标. */
    public static List<Target> cases(int count, IntUnaryOperator key, IntUnaryOperator target, int fallback) {
        var groups = new LinkedHashMap<Integer, List<Integer>>();
        for (int i = 0; i < count; i++) {
            groups.computeIfAbsent(target.applyAsInt(i), _ -> new ArrayList<>()).add(key.applyAsInt(i));
        }
        groups.putIfAbsent(fallback, List.of());
        var result = new ArrayList<Target>(groups.size());
        groups.forEach((index, keys) -> {
            String text = keys.isEmpty() ? "default" : keys.stream().map(String::valueOf)
                    .collect(Collectors.joining(", ", "case ", index == fallback ? ", default" : ""));
            result.add(new Target(index, text, keys, index == fallback));
        });
        return List.copyOf(result);
    }
}
