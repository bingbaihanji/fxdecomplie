package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.List;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 分配和初始化之间单次消费的数值表达式或无参引用工厂. 只改变当前直线段的槽快照, 不提前执行调用. */
record DexConstructorArgument(int init, int slot, int callPc, List<Integer> arithmetic) {
    // 同一个槽在参数表重复出现也会重复求值.
    boolean consumedOnceBy(DexTypedCall call) {
        return call.arguments().stream().filter(arg -> arg.slot() == slot).count() == 1;
    }

    // 逐条读取旧槽再撤销临时定义, 防止不同槽的中间结果被再次引用.
    static DexConstructorArgument read(DexCode code, DexTypedSsa ssa, DexWorkspace workspace, String owner,
                                       DexTypedRegisters slots, int pc, int end, int receiver) {
        require(code.handlers().isEmpty() && !workspace.inCallback());
        var words = code.units();
        var arithmetic = new ArrayList<Integer>();
        slots.invalidate(receiver);
        int previous = -1;
        int callPc = -1;
        while (pc < end) {
            int op = words[pc] & 255;
            int dest;
            String type;
            String expression;
            if (DexNumeric.width(op) != 0) {
                require(DexEffects.of(op).discardable());
                var math = DexNumeric.read(words, pc, code.registers());
                require(previous < 0 || (math.left() == previous) != (math.right() == previous));
                expression = math.expression(slots);
                type = math.result();
                dest = math.dest();
                arithmetic.add(pc);
                pc += math.width();
            } else if (DexEffects.of(op) == DexEffects.INVOKE_STATIC) {
                require(callPc < 0 && pc + 4 <= end);
                var call = ssa.call(pc);
                type = call.result();
                int result = Short.toUnsignedInt(words[pc + 3]);
                if (type.startsWith("L")) {
                    // 引用工厂必须独占整个实参表达式, 原型与唯一形参精确相同, 不推断泛型或重载.
                    require(previous < 0 && call.arguments().isEmpty() && pc + 7 <= end && (result & 255) == 0x0c);
                    var init = ssa.call(pc + 4);
                    require(init.method().descriptor().equals("(" + type + ")V"));
                    workspace.verifyReferenceFactory(call.method(), owner);
                } else {
                    require("IJFD".contains(type));
                    require((result & 255) == (DexTypedRegisters.width(type) == 2 ? 0x0b : 0x0a));
                }
                dest = result >>> 8;
                expression = argumentCall(code, ssa, workspace, owner, slots, pc, op, call, previous);
                callPc = pc;
                pc += 4;
            } else {
                break;
            }
            require(dest > receiver || dest + DexTypedRegisters.width(type) <= receiver);
            if (previous >= 0) {
                slots.invalidate(previous);
            }
            slots.put(dest, type, expression);
            previous = dest;
        }
        require(previous >= 0 && pc + 3 <= end && ((words[pc] & 255) == 0x70 || (words[pc] & 255) == 0x76));
        require(!ssa.liveness().isLive(pc + 3, previous));
        return new DexConstructorArgument(pc, previous, callPc, List.copyOf(arithmetic));
    }

    // 只接受原型明确的静态调用, 不展开访问器也不推断调用无副作用.
    private static String argumentCall(DexCode code, DexTypedSsa ssa, DexWorkspace workspace, String owner,
                                       DexTypedRegisters slots, int pc, int op, DexTypedCall call, int previous) {
        var method = call.method();
        require(DexInvokeDecoder.validTarget(method, owner, true, false)
                && !DexNestAccessor.matches(method.name()) && ssa.sourceType(pc) == null);
        String root = method.owner().split("/", 2)[0];
        require(!root.matches("(?:p|value)[0-9]+") && (!owner.contains("$") || call.result().startsWith("L"))
                && code.fields().values().stream().noneMatch(field -> root.equals(field.name())));
        workspace.verifyPackageRoot(method.owner(), owner);
        workspace.verifyCall(method, owner, op, code, pc);
        var args = new ArrayList<String>();
        int reads = 0;
        for (var arg : call.arguments()) {
            require("IJFD".contains(arg.type()));
            if (arg.slot() == previous) {
                reads++;
            }
            args.add(workspace.argument(slots, arg.slot(), arg.type(), owner));
        }
        require(previous < 0 || reads == 1);
        String callSource = workspace.type("L" + method.owner() + ";", owner) + "." + method.name()
                + "(" + String.join(", ", args) + ")";
        return call.result().startsWith("L") ? "((" + workspace.type(call.result(), owner) + ") " + callSource + ")"
                : callSource;
    }
}
