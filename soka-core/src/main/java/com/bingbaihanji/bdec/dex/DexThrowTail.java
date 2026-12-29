package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 将直线异常尾块还原为嵌套构造表达式, 保留异常对象先于消息分配的顺序. */
final class DexThrowTail {
    // 只接受已知具有公开字符串构造器的非受检异常.
    private static final Set<String> UNCHECKED = Set.of("java/lang/IllegalArgumentException",
            "java/lang/IllegalStateException", "java/lang/UnsupportedOperationException",
            "java/lang/IndexOutOfBoundsException", "java/lang/NullPointerException", "java/lang/RuntimeException",
            "java/util/NoSuchElementException");
    // 仅识别可证明 append 返回自身的构造链.
    private static final String BUILDER = "java/lang/StringBuilder";
    // 两个对象都可能使用同一构造原型.
    private static final String STRING_INIT = "(Ljava/lang/String;)V";

    // 调用原型和实参来自同一份已验证的 SSA.
    private final DexTypedSsa ssa;
    // 解析已声明成员时使用真实调用方.
    private final String owner;
    private final DexWorkspace workspace;
    // 代码单元和尾块的排他上界.
    private final DexCode code;
    private final short[] words;
    private final int end;
    // 当前待消费的真实指令地址.
    private int pc;
    // 折叠指令默认归入首行, 结果对在消费时单独标记.
    private final Map<Integer, Integer> lines = new HashMap<>();
    private final Set<Integer> structural = new HashSet<>();
    // 每对调用和结果独占一行.
    private int row = 1;

    // 拒绝截断的区间, 受保护指令和跳入构造链内部的边.
    private DexThrowTail(DexCode code, DexTypedSsa ssa, DexWorkspace workspace, String owner, int start, int end) {
        this.ssa = ssa;
        this.workspace = workspace;
        this.owner = owner;
        this.code = code;
        words = code.units();
        this.end = end;
        pc = start;
        require(start >= 0 && start < end && end <= words.length && code.handlers().isEmpty());
        for (var node : ssa.graph().nodes()) {
            if (node.pc() >= start && node.pc() < end) {
                lines.put(node.pc(), 1);
            } else {
                for (int target : node.next()) {
                    require(target <= start || target >= end);
                }
            }
        }
        require(lines.containsKey(start) && lines.containsKey(end - 1));
        structural.addAll(lines.keySet());
    }

    // 仅在尾块私有快照上应用前导 move, 正常分支可能仍需读取原槽.
    static DexFrontend.Preview emit(DexCode code, DexTypedSsa ssa, DexWorkspace workspace, String owner,
                                    int start, int end, DexTypedRegisters slots) {
        return new DexThrowTail(code, ssa, workspace, owner, start, end).emit(code, slots.copy());
    }

    // 验证外层分配和最终抛出的对象一致, 内层表达式只能产生一条字符串消息.
    private DexFrontend.Preview emit(DexCode code, DexTypedRegisters slots) {
        while (op() >= 1 && op() <= 9) {
            pc += slots.move(words, pc);
        }
        int allocation = take(0x22, 2);
        int exception = register(allocation);
        String type = code.types().get(Short.toUnsignedInt(words[allocation + 1]));
        require(type != null && UNCHECKED.contains(type));
        var source = new StringBuilder("    throw new ").append(workspace.type("L" + type + ";")).append('(');
        if (op() != 0x22) {
            // 只有紧邻分配的字面量能直接折入构造器, 不能移动其他调用或复用被覆盖的异常槽.
            int message = -1;
            if (op() == 0x1a) {
                int constant = take(0x1a, 2);
                message = register(constant);
                require(message != exception);
                source.append(DexTypes.quote(code.strings().get(Short.toUnsignedInt(words[constant + 1]))));
            } else if ((op() == 0x70 || op() == 0x76) && STRING_INIT.equals(ssa.call(pc).method().descriptor())) {
                // 多个失败出口可共用校验前求值的消息. 只读取原有局部值, 不在抛出点重算表达式.
                var arguments = ssa.call(pc).arguments();
                require(arguments.size() == 1);
                message = arguments.getFirst().slot();
                require(message != exception);
                source.append(slots.read(message, "Ljava/lang/String;"));
            }
            return finish(source, type, exception, message);
        }
        int nested = take(0x22, 2);
        int builder = register(nested);
        require(builder != exception && BUILDER.equals(code.types().get(Short.toUnsignedInt(words[nested + 1]))));

        source.append("new java.lang.StringBuilder(");
        boolean initial = op() == 0x1a;
        if (!initial) {
            constructor(BUILDER, builder, -1);
            source.append(')');
        }
        int constant = take(0x1a, 2);
        int literal = register(constant);
        require(literal != exception && literal != builder);
        String prefix = DexTypes.quote(code.strings().get(Short.toUnsignedInt(words[constant + 1])));
        if (initial) {
            constructor(BUILDER, builder, literal);
            source.append(prefix).append(')');
        } else {
            append(source, builder, literal, "Ljava/lang/String;", prefix);
        }

        // 追加参数只能读取仍未被构造链覆盖的入口值. 每次字面量写入都废弃对应旧槽.
        var overwritten = new HashSet<>(Set.of(exception, builder, literal));
        while (true) {
            var call = ssa.call(pc);
            require(call.arguments().size() == 1);
            var input = call.arguments().getFirst();
            require(!overwritten.contains(input.slot()));
            String value = slots.read(input.slot(), input.type());
            // 共享出口只能使用各前驱已经求值的同一消息. 显式定型避免 null 重新选择 append 重载.
            if (input.type().equals("Ljava/lang/String;")) {
                value = "((java.lang.String) " + value + ")";
            } else {
                require(input.type().equals("I") || input.type().equals("F"));
            }
            append(source, builder, input.slot(), input.type(), value);
            if (op() != 0x1a) {
                break;
            }
            int separator = take(0x1a, 2);
            int slot = register(separator);
            require(slot != exception && slot != builder);
            overwritten.add(slot);
            String text = DexTypes.quote(code.strings().get(Short.toUnsignedInt(words[separator + 1])));
            append(source, builder, slot, "Ljava/lang/String;", text);
        }

        int invoke = pc;
        invoke(BUILDER, builder, "toString", "()Ljava/lang/String;", -1);
        int message = result(source, invoke);
        require(message != exception);
        return finish(source.append(".toString()"), type, exception, message);
    }

    private DexFrontend.Preview finish(StringBuilder source, String type, int exception, int message) {
        constructor(type, exception, message);
        int terminal = take(0x27, 1);
        require(register(terminal) == exception && pc == end);
        structural.remove(terminal);
        return new DexFrontend.Preview(source.append(");\n").toString(), lines, structural, List.of());
    }

    // 空构造和字符串构造只允许直接调用对应分配类型的实例构造器.
    private void constructor(String type, int receiver, int argument) {
        var method = invoke(type, receiver, "<init>", argument < 0 ? "()V" : STRING_INIT, argument);
        require(method.accessFlags() == -1 || DexConstructorPairs.validFlags(method.accessFlags()));
        workspace.verifyConstructor(method, owner);
    }

    // release 可丢弃 append 的返回值, debug 则将其写回原构造器槽.
    private void append(StringBuilder source, int builder, int slot, String type, String value) {
        int invoke = pc;
        invoke(BUILDER, builder, "append", "(" + type + ")Ljava/lang/StringBuilder;", slot);
        if (op() == 0x0c) {
            require(result(source, invoke) == builder);
        }
        source.append(".append(").append(value).append(')');
    }

    // 只有异常构造和构造消息所用的 append 可以折叠到 throw 行. toString 必须与结果共用精确行.
    static boolean foldedCall(DexCode.Method target, int op) {
        if (target == null) {
            return false;
        }
        if (op == 0x70 || op == 0x76) {
            return target.name().equals("<init>") && (BUILDER.equals(target.owner()) || UNCHECKED.contains(target.owner()))
                    && (target.descriptor().equals("()V") || target.descriptor().equals(STRING_INIT));
        }
        return (op == 0x6e || op == 0x74) && BUILDER.equals(target.owner()) && target.name().equals("append")
                && switch (target.descriptor()) {
                    case "(I)Ljava/lang/StringBuilder;", "(F)Ljava/lang/StringBuilder;",
                            "(Ljava/lang/String;)Ljava/lang/StringBuilder;" -> true;
                    default -> false;
                };
    }

    // 同时核对分派方式, 完整原型, 接收者和实参来源.
    private DexCode.Method invoke(String type, int receiver, String name, String descriptor, int argument) {
        boolean init = name.equals("<init>");
        int opcode = op();
        require(init ? opcode == 0x70 || opcode == 0x76 : opcode == 0x6e || opcode == 0x74);
        int address = take(opcode, 3);
        var call = ssa.call(address);
        var method = call.method();
        require(type.equals(method.owner()) && name.equals(method.name()) && descriptor.equals(method.descriptor()));
        require(call.receiver() == receiver && call.arguments().size() == (argument < 0 ? 0 : 1));
        require(argument < 0 || call.arguments().getFirst().slot() == argument);
        if (!init) {
            require(DexInvokeDecoder.validTarget(method, owner, false, false));
            workspace.verifyCall(method, owner, words[address] & 255, code, address);
        }
        return method;
    }

    // 宿主要求调用和紧邻的 move-result-object 都是精确位置且同一行.
    private int result(StringBuilder source, int invoke) {
        int move = take(0x0c, 1);
        source.append("\n        ");
        lines.put(invoke, ++row);
        lines.put(move, row);
        structural.remove(invoke);
        structural.remove(move);
        return register(move);
    }

    // 只在完整指令边界上读取操作码.
    private int op() {
        require(pc < end && lines.containsKey(pc));
        return words[pc] & 255;
    }

    // 返回本条指令的起点, 不允许跨越给定区间.
    private int take(int opcode, int width) {
        require(op() == opcode && width <= end - pc);
        int address = pc;
        pc += width;
        return address;
    }

    // 读取单寄存器指令的无符号高字节.
    private int register(int address) {
        return Short.toUnsignedInt(words[address]) >>> 8;
    }
}
