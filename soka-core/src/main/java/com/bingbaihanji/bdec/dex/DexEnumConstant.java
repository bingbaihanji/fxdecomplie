package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import com.bingbaihanji.bdec.ir.ConstantValue;
import com.bingbaihanji.bdec.ir.Variable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 按枚举静态初始化器的真实调用顺序解析常量, 不依赖字段表顺序或固定的字面量寄存器. */
record DexEnumConstant(String name, List<String> arguments) {
    // 工厂完成后只允许写入已经核准的合成数组.
    static final String VALUES = "$VALUES";

    // 不允许后续修改已核准的实参列表.
    DexEnumConstant {
        arguments = List.copyOf(arguments);
    }

    // 编译器提供名称和序号, 只输出用户实参.
    String source() {
        return arguments.isEmpty() ? name : name + "(" + String.join(", ", arguments) + ")";
    }

    // 严格消费所有常量及数组工厂调用. 不接受分支, 多余字段写入或未处理的尾部.
    static List<DexEnumConstant> read(DexCode code, Set<String> names, DexCode.Method init, DexCode.Method factory) {
        var remaining = new HashSet<>(names);
        var order = new ArrayList<DexEnumConstant>(names.size());
        String type = "L" + init.owner() + ";";
        var words = code.units();
        var scratch = new Variable[code.registers()];
        int end = words.length - 7;
        int pc = 0;
        while (!remaining.isEmpty()) {
            require(pc + 10 <= end && words[pc] == 0x22
                    && init.owner().equals(code.types().get(Short.toUnsignedInt(words[pc + 1]))));
            pc += 2;
            // 各组只使用自己定义的字面量, v0 从分配到写入始终保存同一个枚举实例.
            var numbers = new HashMap<Integer, Integer>();
            int nameSlot = -1;
            String name = null;
            while (pc + 5 < end && (words[pc] & 255) != 0x70) {
                int op = words[pc] & 255;
                if (op == 0x1a) {
                    require(nameSlot == -1);
                    nameSlot = Short.toUnsignedInt(words[pc]) >>> 8;
                    name = code.strings().get(Short.toUnsignedInt(words[pc + 1]));
                    require(nameSlot > 0 && nameSlot < code.registers() && !numbers.containsKey(nameSlot)
                            && remaining.remove(name));
                    pc += 2;
                } else {
                    require(op >= 0x12 && op <= 0x15);
                    var step = DexIntDecoder.decode(words, pc, pc, 0, scratch);
                    require(step != null);
                    int slot = ((Variable) step.instruction().resultValue()).slot();
                    var literal = (ConstantValue) step.instruction().operands().getFirst();
                    require(slot != 0 && slot != nameSlot && numbers.put(slot, (int) literal.value()) == null);
                    pc += DexIntDecoder.width(op);
                }
            }
            require(name != null && pc + 5 <= end && (words[pc] & 255) == 0x70);
            // 35c 的未用参数位也必须为零, 不能借非规范编码携带无关寄存器.
            int slots = Short.toUnsignedInt(words[pc + 2]) | (words[pc] & 0xf00) << 8;
            require(slots >>> (4 * code.outputs()) == 0);
            var call = DexTypedCall.read(code, words, pc);
            require(init.equals(call.method()) && call.receiver() == 0
                    && call.arguments().getFirst().slot() == nameSlot);
            // 相同的序号与实参可共享一个槽, 但不得从其他常量借值或留下未消费的写入.
            var used = new HashSet<Integer>();
            var args = new ArrayList<String>();
            for (int i = 1; i < call.arguments().size(); i++) {
                int slot = call.arguments().get(i).slot();
                var value = numbers.get(slot);
                require(value != null);
                used.add(slot);
                if (i == 1) {
                    require(value == order.size());
                } else {
                    args.add(value.toString());
                }
            }
            require(used.size() == numbers.size() && words[pc + 3] == 0x69);
            field(code, words[pc + 4], init.owner(), name, type);
            order.add(new DexEnumConstant(name, args));
            pc += 5;
        }
        require(pc == end && words[end] == 0x71
                && factory.equals(code.methods().get(Short.toUnsignedInt(words[end + 1])))
                && words[end + 2] == 0 && words[end + 3] == 0x0c && words[end + 4] == 0x69 && words[end + 6] == 0x0e);
        field(code, words[end + 5], init.owner(), VALUES, "[" + type);
        return List.copyOf(order);
    }

    // 静态字段读写与已验证的本类声明逐项比对.
    static void field(DexCode code, short id, String owner, String name, String descriptor) {
        require(new DexCode.FieldRef(owner, name, descriptor).equals(code.fieldRefs().get(Short.toUnsignedInt(id))));
    }
}
