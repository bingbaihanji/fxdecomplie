package com.bingbaihanji.bdec.dex;

import java.util.StringJoiner;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 普通方法调用的实参投影. 只在调用点恢复被擦除的窄值转换, 不改变字段或局部变量的赋值规则. */
final class DexCallArguments {
    private DexCallArguments() {
        throw new AssertionError();
    }

    // DEX 的布尔寄存器可直接作为虚调用的字节参数, 反向转换则没有零或一的值域保证.
    static boolean booleanByte(int opcode, String actual, String expected) {
        return (opcode == 0x6e || opcode == 0x74) && "Z".equals(actual) && "B".equals(expected);
    }

    // 保持原型顺序. 显式 byte 转换固定重载, 布尔表达式只求值一次.
    static String render(DexTypedCall call, int op, DexTypedRegisters slots, DexWorkspace workspace, String owner,
                         boolean typed) {
        var values = new StringJoiner(", ");
        for (var arg : call.arguments()) {
            int slot = arg.slot();
            String actual = slots.descriptor(slot);
            if (booleanByte(op, actual, arg.type())) {
                values.add(DexNumeric.booleanAsByte(slots.read(slot, actual)));
            } else if (typed) {
                // 已核对的泛型调用没有同元数重载, 强制转 Object 会破坏实参推断.
                require(!slots.isSharedNull(slot));
                values.add(slots.read(slot, actual));
            } else {
                values.add(workspace.argument(slots, slot, arg.type(), owner));
            }
        }
        return values.toString();
    }

    // 空引用与共享整数只在当前使用点定型, 以显式向上转型固定 Java 重载选择.
    static String value(DexWorkspace workspace, DexTypedRegisters slots, int slot, String expected, String caller) {
        Integer bits = slots.sharedInteger(slot);
        if (bits != null && "IZBSC".contains(expected)) {
            String literal = DexTypedMethod.literal(expected, bits);
            return "BSC".contains(expected) ? "((" + workspace.type(expected) + ") " + literal + ")" : literal;
        }
        if (slots.isSharedNull(slot)) {
            require(expected.startsWith("L") || expected.startsWith("["));
            return "((" + workspace.type(expected, caller) + ") null)";
        }
        String actual = slots.descriptor(slot);
        String value = slots.read(slot, actual);
        if (actual.equals(expected)) {
            return value;
        }
        require(workspace.accepts(actual, expected));
        return "((" + workspace.type(expected, caller) + ") " + value + ")";
    }
}
