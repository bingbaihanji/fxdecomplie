package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ir.ConstantValue;
import com.bingbaihanji.bdec.ir.Variable;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 非纯整数原型的直线方法. 每次字段读取和调用都在原位置求值, 复制只传播不可变版本. */
final class DexTypedMethod {
    private final DexCode code;
    private final String owner;
    private final short[] words;
    private final DexTypedRegisters slots;
    private final Map<Integer, Integer> lines = new HashMap<>();
    private final Set<Integer> structural = new HashSet<>();
    private final StringBuilder text = new StringBuilder();
    private int line = 2;

    private DexTypedMethod(DexCode code, String owner) {
        require(code.handlers().isEmpty() && code.registers() <= 512 && code.types().isEmpty());
        this.code = code;
        this.owner = owner;
        words = code.units();
        require(words.length > 0 && words.length <= 512);
        slots = new DexTypedRegisters(code.registers());
    }

    static Optional<DexFrontend.Preview> emit(DexCode code, String owner, String name, String descriptor) {
        try {
            var proto = MethodTypeDesc.ofDescriptor(descriptor);
            return Optional.of(new DexTypedMethod(code, owner).method(name, proto));
        } catch (IllegalArgumentException | IndexOutOfBoundsException invalid) {
            return Optional.empty();
        }
    }

    // 数组维数和基本类型由原型提供, 不把二进制内部类名猜成源码限定名.
    static String type(String descriptor) {
        require(descriptor.equals("V") || DexTypes.validType(descriptor) && !descriptor.contains("$"));
        int dims = descriptor.lastIndexOf('[') + 1;
        String element = descriptor.substring(dims);
        return (element.startsWith("L") ? element.substring(1, element.length() - 1).replace('/', '.')
                : java.lang.constant.ClassDesc.ofDescriptor(element).displayName()) + "[]".repeat(dims);
    }

    private DexFrontend.Preview method(String name, MethodTypeDesc proto) {
        boolean init = name.equals("<init>");
        boolean clinit = name.equals("<clinit>");
        int slot = code.registers() - code.inputs();
        int flags = code.accessFlags();
        if (!Modifier.isStatic(flags)) {
            slots.put(slot++, "L" + owner + ";", "this");
        }
        String result = proto.returnType().descriptorString();
        var params = new ArrayList<String>();
        // 调试名不能隐藏生成的临时变量或静态调用限定名, 有冲突时整组回退.
        var debug = code.parameterNames();
        var roots = new HashSet<String>();
        code.methods().values().forEach(m -> roots.add(m.owner().split("/", 2)[0]));
        boolean arrayLoop = !init && !clinit && result.equals("V") && (words[0] & 255) == 0x12;
        if (arrayLoop) {
            roots.addAll(Set.of("index", "firstValue", "secondValue", "combined"));
        }
        boolean named = debug.size() == proto.parameterCount() && debug.stream()
                .noneMatch(n -> n.matches("value[0-9]+") || roots.contains(n));
        for (var arg : proto.parameterList()) {
            String descriptor = arg.descriptorString();
            String param = named ? debug.get(params.size()) : "p" + params.size();
            params.add(type(descriptor) + " " + param);
            slots.put(slot, descriptor, param);
            slot += DexTypedRegisters.width(descriptor);
        }
        require(slot == code.registers());
        String modifiers = Modifier.toString(flags & Modifier.methodModifiers());
        if (!modifiers.isEmpty()) {
            text.append(modifiers).append(' ');
        }
        if (!clinit) {
            if (init) {
                require(!owner.contains("$") && (flags & ~0x10007) == 0);
                text.append(owner.substring(owner.lastIndexOf('/') + 1));
            } else {
                text.append(type(result)).append(' ').append(name);
            }
            text.append('(').append(String.join(", ", params)).append(") ");
        }
        text.append("{\n");
        if (arrayLoop) {
            return DexArrayLoop.emit(code, slots, owner, text.toString());
        }
        if (!init && !clinit && (DexCondition.supports(words[0] & 255) || (words[0] & 255) == 0xdf)) {
            return DexPureChoice.emit(code, slots, result, text.toString());
        }
        int pc = init ? superCall() : 0;
        while (pc < words.length - 1) {
            lines.put(pc, line);
            int op = words[pc] & 255;
            if (op >= 1 && op <= 9) {
                structural.add(pc);
                pc += slots.move(words, pc);
            } else if (op >= 0x52 && op <= 0x5f) {
                field(pc, op);
                pc += 2;
            } else if (op >= 0x12 && op <= 0x19) {
                pc += constant(pc, op, result);
            } else {
                require(DexInvokeDecoder.width(op) != 0);
                pc += invoke(pc, op);
            }
        }
        require(pc == words.length - 1);
        lines.put(pc, line);
        if (result.equals("V")) {
            require(words[pc] == 0x0e);
            if (clinit || init) {
                structural.add(pc);
            } else {
                statement("return");
            }
        } else {
            require((words[pc] & 255) == 0xf + kind(result));
            statement("return " + slots.read(Short.toUnsignedInt(words[pc]) >>> 8, result));
        }
        return new DexFrontend.Preview(text.append("}\n").toString(), lines, structural, java.util.List.of());
    }

    // 只接受读取器已确认直接继承 Object 的构造器, 首条必须在原始 this 上调用 Object().
    private int superCall() {
        require(words.length >= 4 && words[0] == 0x1070 && code.outputs() >= 1);
        require(Short.toUnsignedInt(words[2]) == code.registers() - code.inputs() && Short.toUnsignedInt(words[2]) < 16);
        var method = code.methods().get(Short.toUnsignedInt(words[1]));
        require(new DexCode.Method("java/lang/Object", "<init>", "()V", -1).equals(method));
        lines.put(0, line);
        statement("super()");
        return 3;
    }

    private void field(int pc, int op) {
        var field = code.fields().get(Short.toUnsignedInt(words[pc + 1]));
        require(field != null && !field.isStatic());
        int word = Short.toUnsignedInt(words[pc]);
        require(slots.read(word >>> 12, "L" + owner + ";").equals("this"));
        String descriptor = field.descriptor();
        int offset = switch (descriptor) {
            case "Z" -> 3;
            case "B" -> 4;
            case "C" -> 5;
            case "S" -> 6;
            default -> kind(descriptor);
        };
        int slot = word >>> 8 & 15;
        String target = "this." + field.name();
        if (op == 0x52 + offset) {
            // 只有相邻返回且读取同一槽时才直接输出字段, 保留 volatile 的原始读取次数.
            int next = pc + 2;
            if (next == words.length - 1 && Short.toUnsignedInt(words[next]) >>> 8 == slot) {
                slots.put(slot, descriptor, target);
                structural.add(next);
            } else {
                bind(pc, slot, descriptor, target);
            }
        } else {
            require(op == 0x59 + offset && !field.isFinal());
            statement(target + " = " + slots.read(slot, descriptor));
        }
    }

    // 35c/3rc 参数必须逐字吻合原型, 包括宽参数的连续高半槽.
    private int invoke(int pc, int op) {
        var method = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
        boolean stat = op == 0x71 || op == 0x77;
        require(DexInvokeDecoder.validTarget(method, owner, stat, op == 0x70 || op == 0x76));
        // 限定名首段被参数或局部变量遮蔽时, Java 会将静态访问绑定为表达式.
        require(!stat || !method.owner().matches("(?:p|value)[0-9]+(?:/.*)?"));
        var proto = MethodTypeDesc.ofDescriptor(method.descriptor());
        boolean range = op >= 0x74;
        int a = Short.toUnsignedInt(words[pc]) >>> 8;
        int count = range ? a : a >>> 4;
        int encoded = Short.toUnsignedInt(words[pc + 2]) | (range ? 0 : (a & 15) << 16);
        require(count <= code.outputs() && (range ? count + encoded <= code.registers() : count <= 5));
        int index = 0;
        String receiver = method.owner().replace('/', '.');
        if (!stat) {
            receiver = slots.read(DexInvokeDecoder.registerAt(range, encoded, index++), "L" + method.owner() + ";");
        }
        var args = new ArrayList<String>();
        for (var param : proto.parameterList()) {
            require(index < count);
            int slot = DexInvokeDecoder.registerAt(range, encoded, index++);
            args.add(slots.read(slot, param.descriptorString()));
            if (DexTypedRegisters.width(param.descriptorString()) == 2) {
                require(index < count && DexInvokeDecoder.registerAt(range, encoded, index++) == slot + 1);
            }
        }
        require(index == count);
        String call = receiver + "." + method.name() + "(" + String.join(", ", args) + ")";
        String result = proto.returnType().descriptorString();
        int next = Short.toUnsignedInt(words[pc + 3]);
        if ((next & 255) >= 10 && (next & 255) <= 12) {
            require(!result.equals("V") && (next & 255) == 10 + kind(result));
            lines.put(pc + 3, line);
            bind(pc, next >>> 8, result, call);
            return 4;
        }
        statement(call);
        return 3;
    }

    // 只有直接返回时才能用返回类型解释无类型位模式. 复用整数和宽常量解码器.
    private int constant(int pc, int op, String descriptor) {
        boolean wide = op >= 0x16;
        int size = wide ? DexWideDecoder.width(op) : DexIntDecoder.width(op);
        require(pc + size == words.length - 1 && (kind(descriptor) == 1) == wide);
        var scratch = new Variable[code.registers()];
        var step = wide ? DexWideDecoder.decode(words, pc, pc, scratch) : DexIntDecoder.decode(words, pc, pc, 0, scratch);
        require(step != null);
        int slot = ((Variable) step.instruction().resultValue()).slot();
        require(slot == Short.toUnsignedInt(words[pc + size]) >>> 8);
        var value = (ConstantValue) step.instruction().operands().getFirst();
        long bits = ((Number) value.value()).longValue();
        String literal = switch (descriptor) {
            case "Z" -> { require(bits == 0 || bits == 1); yield Boolean.toString(bits != 0); }
            case "J" -> bits + "L";
            case "D" -> { double d = Double.longBitsToDouble(bits); require(Double.isFinite(d)); yield d + "D"; }
            case "F" -> { float f = Float.intBitsToFloat((int) bits); require(Float.isFinite(f)); yield f + "F"; }
            case "I", "B", "S", "C" -> {
                require(descriptor.equals("I") || descriptor.equals("B") && bits == (byte) bits
                        || descriptor.equals("S") && bits == (short) bits || descriptor.equals("C") && bits == (char) bits);
                yield Long.toString(bits);
            }
            default -> { require(kind(descriptor) == 2 && bits == 0); yield "null"; }
        };
        // 直接返回的常量只有一个使用点, 不复制求值. 常量地址保留为结构锚点.
        structural.add(pc);
        slots.put(slot, descriptor, literal);
        return size;
    }

    private static int kind(String descriptor) {
        return switch (descriptor.charAt(0)) {
            case 'L', '[' -> 2;
            case 'D', 'J' -> 1;
            default -> 0;
        };
    }

    private void bind(int pc, int slot, String descriptor, String expression) {
        String name = "value" + pc;
        slots.put(slot, descriptor, name);
        statement(type(descriptor) + " " + name + " = " + expression);
    }

    private void statement(String source) {
        require(text.length() + source.length() < 65536);
        text.append("    ").append(source).append(";\n");
        line++;
    }
}
