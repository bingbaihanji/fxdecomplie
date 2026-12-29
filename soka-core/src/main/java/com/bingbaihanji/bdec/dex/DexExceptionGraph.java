package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/** 按代码单元地址排列的逐指令控制流图, 正常后继和异常分派相互独立. */
record DexExceptionGraph(List<Node> nodes) {
    // 最宽的 const-wide 占五个代码单元, 分配地址表前先限制总长度.
    private static final int MAX_UNITS = 5 * DexIntGraph.MAX_INSTRUCTIONS;
    // 与异常表读取器的展开上限一致.
    private static final int MAX_HANDLERS = 4_096;
    // 限制内部名验证和判重的开销.
    private static final int MAX_TYPE_LENGTH = 512;
    // 即使共享列表, 后续遍历也需要逐条访问异常边.
    private static final int MAX_EXCEPTION_EDGES = 65_536;

    // 固定指令顺序.
    DexExceptionGraph {
        nodes = List.copyOf(nodes);
    }

    /** next 保存绝对地址, 条件分支的顺序后继在前. handlers 保留原表的匹配顺序. */
    record Node(int pc, int width, List<Integer> next, List<DexCode.Handler> handlers) {
        // 隔离调用方的可变列表.
        Node {
            next = List.copyOf(next);
            handlers = List.copyOf(handlers);
        }
    }

    /** 先顺序解码所有指令, 再按真实边界连接两类边. 不支持或损坏的代码统一拒绝. */
    static DexExceptionGraph read(DexCode code) {
        return read(code, false);
    }

    // 整数路径的单个末尾分支表只开放给发布校验. 二路结构化器不能把多路跳转当成条件分支.
    static DexExceptionGraph readForPreview(DexCode code) {
        return read(code, true);
    }

    // 切除载荷后再按剩余指令建立边, 不允许分支或异常处理器指向填充单元.
    private static DexExceptionGraph read(DexCode code, boolean allowSwitch) {
        require(code != null && code.registers() >= 0 && code.registers() <= 512);
        require(code.inputs() >= 0 && code.inputs() <= code.registers() && code.outputs() >= 0
                && code.outputs() <= 0xffff && code.handlers().size() <= MAX_HANDLERS);
        short[] words = code.units();
        require(words.length > 0 && words.length <= MAX_UNITS);
        int[] widths = new int[words.length];
        int count = 0;
        int previous = -1;
        var fills = new ArrayList<Integer>();
        DexSwitchPayload table = null;
        for (int pc = 0; pc < words.length; pc += widths[pc]) {
            if (!fills.isEmpty() && previous >= 0x0e && previous <= 0x11) {
                DexArrayPayload.verifyTail(words, pc, fills, widths, code);
                words = java.util.Arrays.copyOf(words, pc);
                break;
            }
            require(count < DexIntGraph.MAX_INSTRUCTIONS);
            count++;
            int op = words[pc] & 0xff;
            int width;
            if (allowSwitch && (op == 0x2b || op == 0x2c)) {
                require(table == null && fills.isEmpty() && code.handlers().isEmpty());
                table = DexSwitchPayload.read(words, pc, code.registers()).orElseThrow(IllegalArgumentException::new);
                int end = table.payload();
                if (words[end - 1] == 0) {
                    end--;
                }
                require((words[end - 1] & 255) == 0x0f);
                words = java.util.Arrays.copyOf(words, end);
                width = 3;
            } else {
                width = width(op);
            }
            require(width <= words.length - pc);
            // 不从 pc - 3 猜测调用, 该地址也可能只是另一条指令的操作数.
            require(!isResult(op) || isInvoke(previous) || op == 0x0c && DexFilledArray.supports(previous));
            checkOperands(code, words, pc, op);
            if (op == 0x26) {
                require(table == null);
                fills.add(pc);
            }
            widths[pc] = width;
            previous = op;
        }

        require(fills.isEmpty() || words.length < widths.length);
        var entries = new BitSet(words.length);
        var coverage = indexHandlers(code.handlers(), words, widths, entries);
        var nodes = new ArrayList<Node>(count);
        int edges = 0;
        for (int pc = 0; pc < words.length; pc += widths[pc]) {
            int op = words[pc] & 0xff;
            require(op != 0x0d || pc != 0 && entries.get(pc));
            var next = successors(words, widths, pc, op, code.registers());
            if (op == 0x2b || op == 0x2c) {
                var targets = new java.util.LinkedHashSet<>(next);
                for (int target : table.targets().values()) {
                    require(target < words.length);
                    targets.add(branchTarget(words, widths, target));
                }
                next = List.copyOf(targets);
            }
            // monitor-exit 抛错时指令指针已经推进, 避免再次进入同一清理区.
            int throwPc = DexEffects.throwAddress(op, pc, widths[pc]);
            List<DexCode.Handler> handlers = canThrow(op) ? coverage.get(throwPc) : List.of();
            edges += handlers.size();
            require(edges <= MAX_EXCEPTION_EDGES);
            nodes.add(new Node(pc, widths[pc], next, handlers));
        }
        return new DexExceptionGraph(nodes);
    }

    // 同区间的分支只分组一次. 不同区间有序且不相交, 填表总量不超过代码长度.
    private static List<List<DexCode.Handler>> indexHandlers(List<DexCode.Handler> handlers, short[] words,
                                                              int[] widths, BitSet entries) {
        var coverage = new ArrayList<>(Collections.nCopies(words.length, List.<DexCode.Handler>of()));
        int previousEnd = 0;
        for (int i = 0; i < handlers.size();) {
            var first = handlers.get(i);
            int start = first.start();
            int end = first.end();
            require(start >= previousEnd && start < end && end <= words.length);
            require(widths[start] != 0 && (end == words.length || widths[end] != 0));
            var types = new HashSet<String>();
            int from = i;
            while (i < handlers.size() && handlers.get(i).start() == start) {
                var handler = handlers.get(i++);
                require(handler.end() == end && !types.contains(null));
                String type = handler.type();
                require(type == null || type.length() <= MAX_TYPE_LENGTH && DexTypes.validOwner(type));
                require(types.add(type));
                int target = handler.target();
                require(target >= 0 && target < words.length && widths[target] != 0);
                require(!isResult(words[target] & 0xff));
                entries.set(target);
            }
            var group = List.copyOf(handlers.subList(from, i));
            Collections.fill(coverage.subList(start, end), group);
            previousEnd = end;
        }
        return coverage;
    }

    // 返回和抛出没有正常后继. 每条正常边都不能进入 move-exception.
    private static List<Integer> successors(short[] words, int[] widths, int pc, int op, int registers) {
        if (op >= 0x0e && op <= 0x11 || op == 0x27) {
            return List.of();
        }
        if (op >= 0x28 && op <= 0x2a) {
            int offset = switch (op) {
                case 0x28 -> words[pc] >> 8;
                case 0x29 -> words[pc + 1];
                case 0x2a -> Short.toUnsignedInt(words[pc + 1]) | words[pc + 2] << 16;
                default -> throw new AssertionError();
            };
            // 先检查偏移再相加, 防止 goto/32 溢出.
            require(offset >= -pc && offset < words.length - pc && (offset != 0 || op == 0x2a));
            return List.of(branchTarget(words, widths, pc + offset));
        }
        int fallthrough = pc + widths[pc];
        require(fallthrough < words.length && (words[fallthrough] & 0xff) != 0x0d);
        if (DexCondition.supports(op)) {
            int target = DexCondition.readSigned(words, pc, registers)
                    .orElseThrow(IllegalArgumentException::new).target();
            return List.of(fallthrough, branchTarget(words, widths, target));
        }
        return List.of(fallthrough);
    }

    // 分支地址已在偏移解码时检查范围, 此处排除操作数和特殊入口.
    private static int branchTarget(short[] words, int[] widths, int target) {
        int op = words[target] & 0xff;
        require(widths[target] != 0 && op != 0x0d && !isResult(op));
        return target;
    }

    // 仅接收已知格式. 不把 switch 或数组载荷当作 nop.
    private static int width(int op) {
        if (DexNumeric.width(op) != 0) {
            return DexNumeric.width(op);
        }
        if (DexArrayOp.width(op) != 0) {
            return DexArrayOp.width(op);
        }
        if (DexIntDecoder.literalOp(op) || DexCondition.supports(op) || DexCompare.supports(op)
                || op >= 0x52 && op <= 0x6d) {
            return 2;
        }
        if (isInvoke(op) || DexFilledArray.supports(op)) {
            return 3;
        }
        return switch (op) {
            case 0, 1, 4, 7, 0x0a, 0x0b, 0x0c, 0x0d, 0x0e, 0x0f, 0x10, 0x11, 0x12,
                    0x1d, 0x1e, 0x27, 0x28 -> 1;
            case 2, 5, 8, 0x13, 0x15, 0x16, 0x19, 0x1a, 0x1c, 0x1f, 0x20, 0x22, 0x29 -> 2;
            case 3, 6, 9, 0x14, 0x17, 0x1b, 0x26, 0x2a -> 3;
            case 0x18 -> 5;
            default -> throw new IllegalArgumentException();
        };
    }

    // 校验保留位和寄存器范围, 不在建图时推断寄存器类型或解析成员.
    private static void checkOperands(DexCode code, short[] words, int pc, int op) {
        int a = Short.toUnsignedInt(words[pc]) >>> 8;
        int registers = code.registers();
        if (DexNumeric.width(op) != 0) {
            DexNumeric.read(words, pc, registers);
            return;
        }
        if (DexArrayOp.width(op) != 0) {
            DexArrayOp.read(words, pc, registers);
            return;
        }
        if (DexCompare.supports(op)) {
            DexCompare.read(words, pc, registers);
            return;
        }
        if (DexFilledArray.supports(op)) {
            DexFilledArray.read(code, words, pc);
            return;
        }
        if (DexIntDecoder.literalOp(op)) {
            var literal = DexIntDecoder.literal(words, pc);
            require(literal.source() < registers && literal.dest() < registers);
            return;
        }
        if (op >= 0x60 && op <= 0x6d) {
            require(a + (op == 0x61 || op == 0x68 ? 2 : 1) <= registers);
            return;
        }
        if (op >= 0x52 && op <= 0x5f) {
            int width = op == 0x53 || op == 0x5a ? 2 : 1;
            require((a & 15) + width <= registers && a >>> 4 < registers);
            return;
        }
        if (DexCondition.supports(op) || op == 0x28) {
            return;
        }
        if (isInvoke(op)) {
            DexTypedCall.checkRegisters(code, words, pc);
            return;
        }
        // 宽值起始寄存器之后必须还剩一槽.
        int limit = switch (op) {
            case 4, 5, 6, 0x0b, 0x10, 0x16, 0x17, 0x18, 0x19 -> registers - 1;
            default -> registers;
        };
        switch (op) {
            case 0, 0x0e, 0x29, 0x2a -> require(a == 0);
            case 1, 4, 7, 0x20 -> require((a & 15) < limit && a >>> 4 < limit);
            case 2, 5, 8 -> require(a < limit && Short.toUnsignedInt(words[pc + 1]) < limit);
            case 3, 6, 9 -> require(a == 0 && Short.toUnsignedInt(words[pc + 1]) < limit
                    && Short.toUnsignedInt(words[pc + 2]) < limit);
            case 0x12 -> require((a & 15) < limit);
            default -> require(a < limit);
        }
    }

    // 父类调用和普通调用采用相同的结果邻接规则.
    private static boolean isInvoke(int op) {
        return DexInvokeDecoder.typedWidth(op) != 0;
    }

    // 单槽, 双槽和对象结果均需紧邻调用.
    private static boolean isResult(int op) {
        return op >= 0x0a && op <= 0x0c;
    }

    // 构图和结构化共享同一套异常来源, 不用源码表达式的外形判断能否跨越保护边界.
    static boolean canThrow(int op) {
        return DexEffects.of(op).canThrow();
    }
}
