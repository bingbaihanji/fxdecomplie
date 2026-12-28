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

    private final DexWorkspace workspace;

    // 原型和各条直线路径共享同一请求的声明.
    private DexTypedMethod(DexCode code, String owner, DexWorkspace workspace) {
        this(code, owner, workspace, new DexTypedRegisters(code.registers()));
    }

    // 每条路径有独立的寄存器快照和输出缓冲, 仅共享只读代码和请求内声明.
    private DexTypedMethod(DexCode code, String owner, DexWorkspace workspace, DexTypedRegisters slots) {
        require(code.registers() <= 512);
        this.workspace = workspace;
        this.code = code;
        this.owner = owner;
        words = code.units();
        require(words.length > 0 && words.length <= 512);
        this.slots = slots;
    }

    // 受控指令入口不补充外部类型证明.
    static Optional<DexFrontend.Preview> emit(DexCode code, String owner, String name, String descriptor) {
        return emit(code, owner, name, descriptor, new DexWorkspace(java.util.List.of()));
    }

    // 解码失败时整段拒绝, 不发布部分副作用.
    static Optional<DexFrontend.Preview> emit(DexCode code, String owner, String name, String descriptor,
                                              DexWorkspace workspace) {
        try {
            var proto = MethodTypeDesc.ofDescriptor(descriptor);
            return Optional.of(new DexTypedMethod(code, owner, workspace).method(name, proto));
        } catch (IllegalArgumentException | IndexOutOfBoundsException | java.nio.BufferUnderflowException invalid) {
            return Optional.empty();
        }
    }

    // 数组维数和基本类型由原型提供, 不把二进制内部类名猜成源码限定名.
    static String type(String descriptor) {
        require(descriptor.equals("V") || DexTypes.validType(descriptor));
        int dims = descriptor.lastIndexOf('[') + 1;
        String element = descriptor.substring(dims);
        return (element.startsWith("L") ? DexTypes.sourceName(element.substring(1, element.length() - 1))
                : java.lang.constant.ClassDesc.ofDescriptor(element).displayName()) + "[]".repeat(dims);
    }

    // 保留实参类型和源参数名, 不使用重复或遮蔽限定名的调试名.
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
        if (!code.handlers().isEmpty()) {
            require(!init && !clinit);
            roots.add("caught");
        }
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
            if (!code.exceptions().isEmpty()) {
                var exceptions = code.exceptions().stream().map(t -> type("L" + t + ";")).toList();
                text.append("throws ").append(String.join(", ", exceptions)).append(' ');
            }
        }
        text.append("{\n");
        if (arrayLoop && code.handlers().isEmpty()) {
            return DexArrayLoop.emit(code, slots, owner, text.toString());
        }
        if (!code.handlers().isEmpty()) {
            return new DexTypedTry(code, result, this, text.toString()).emit(slots);
        }
        if (!init && !clinit && (DexCondition.supports(words[0] & 255) || (words[0] & 255) == 0xdf)) {
            return DexPureChoice.emit(code, slots, result, text.toString());
        }
        int pc = init ? superCall() : 0;
        straight(pc, words.length - 1, result);
        finish(words.length - 1, result, clinit || init);
        return new DexFrontend.Preview(text.append("}\n").toString(), lines, structural, java.util.List.of());
    }

    // 为单个直线区间产生相对行表. 不允许跨越 try 边界合并调用和结果.
    DexFrontend.Preview segment(int start, int end, String result, DexTypedRegisters registers, boolean returning) {
        var part = new DexTypedMethod(code, owner, workspace, registers);
        part.line = 1;
        part.straight(start, returning ? end - 1 : end, result);
        if (returning) {
            part.finish(end - 1, result, false);
        }
        return new DexFrontend.Preview(part.text.toString(), part.lines, part.structural, java.util.List.of());
    }

    // 只接受能完整消费区间的求值序列.
    private void straight(int pc, int end, String result) {
        while (pc < end) {
            lines.put(pc, line);
            int op = words[pc] & 255;
            if (op >= 1 && op <= 9) {
                structural.add(pc);
                pc += slots.move(words, pc);
            } else if (op == 0x22) {
                pc += allocate(pc);
            } else if (op == 0x1a) {
                String literal = DexTypes.quote(code.strings().get(Short.toUnsignedInt(words[pc + 1])));
                bind(pc, Short.toUnsignedInt(words[pc]) >>> 8, "Ljava/lang/String;", literal);
                pc += 2;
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
        require(pc == end);
    }

    // 返回指令需要核准槽宽和精确类型.
    private void finish(int pc, String result, boolean initializer) {
        lines.put(pc, line);
        if (result.equals("V")) {
            require(words[pc] == 0x0e);
            if (initializer) {
                structural.add(pc);
            } else {
                statement("return");
            }
        } else {
            require((words[pc] & 255) == 0xf + kind(result));
            statement("return " + workspace.argument(slots, Short.toUnsignedInt(words[pc]) >>> 8, result));
        }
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

    // 先解析字段的声明和接收者, 再对照读写宽度.
    private void field(int pc, int op) {
        int index = Short.toUnsignedInt(words[pc + 1]);
        var field = code.fields().get(index);
        int word = Short.toUnsignedInt(words[pc]);
        String receiver;
        if (field == null) {
            var ref = code.fieldRefs().get(index);
            field = workspace.field(ref, owner);
            receiver = workspace.argument(slots, word >>> 12, "L" + ref.owner() + ";");
        } else {
            require(!field.isStatic());
            receiver = slots.read(word >>> 12, "L" + owner + ";");
        }
        String descriptor = field.descriptor();
        int offset = switch (descriptor) {
            case "Z" -> 3;
            case "B" -> 4;
            case "C" -> 5;
            case "S" -> 6;
            default -> kind(descriptor);
        };
        int slot = word >>> 8 & 15;
        String target = receiver + "." + field.name();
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
            statement(target + " = " + workspace.argument(slots, slot, descriptor));
        }
    }

    // 仅合并相邻的 new-instance 和 invoke-direct, 禁止把旧槽中的值作为未初始化对象的参数.
    private int allocate(int pc) {
        int slot = Short.toUnsignedInt(words[pc]) >>> 8;
        String target = code.types().get(Short.toUnsignedInt(words[pc + 1]));
        int word = Short.toUnsignedInt(words[pc + 2]);
        int count = word >>> 12;
        var method = code.methods().get(Short.toUnsignedInt(words[pc + 3]));
        require((word & 255) == 0x70 && count > 0 && count <= 5 && count <= code.outputs());
        require(method != null && method.owner().equals(target) && method.name().equals("<init>"));
        int encoded = Short.toUnsignedInt(words[pc + 4]) | ((word & 0xf00) << 8);
        require((encoded & 15) == slot);
        var proto = MethodTypeDesc.ofDescriptor(method.descriptor());
        require(proto.returnType().descriptorString().equals("V"));
        var args = new ArrayList<String>();
        int index = 1;
        for (var param : proto.parameterList()) {
            int reg = DexInvokeDecoder.registerAt(false, encoded, index++);
            String descriptor = param.descriptorString();
            require(index <= count && reg != slot);
            if (DexTypedRegisters.width(descriptor) == 2) {
                require(index < count && DexInvokeDecoder.registerAt(false, encoded, index++) == reg + 1
                        && reg + 1 != slot);
            }
            args.add(workspace.argument(slots, reg, descriptor));
        }
        require(index == count);
        structural.add(pc);
        lines.put(pc + 2, line);
        if (target.contains("$")) {
            require(args.size() == 1);
            String action = workspace.action(method, owner, proto.parameterType(0).descriptorString(), args.getFirst());
            bind(pc, slot, "Ljava/lang/Runnable;", action);
        } else {
            workspace.verifyConstructor(method, owner);
            String descriptor = "L" + target + ";";
            bind(pc, slot, descriptor, "new " + type(descriptor) + "(" + String.join(", ", args) + ")");
        }
        return 5;
    }

    // 35c/3rc 参数必须逐字吻合原型, 包括宽参数的连续高半槽.
    private int invoke(int pc, int op) {
        var method = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
        boolean stat = op == 0x71 || op == 0x77;
        require(DexInvokeDecoder.validTarget(method, owner, stat, op == 0x70 || op == 0x76));
        workspace.verifyCall(method, owner, op);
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
            receiver = workspace.argument(slots, DexInvokeDecoder.registerAt(range, encoded, index++),
                    "L" + method.owner() + ";");
        }
        var args = new ArrayList<String>();
        for (var param : proto.parameterList()) {
            require(index < count);
            int slot = DexInvokeDecoder.registerAt(range, encoded, index++);
            args.add(workspace.argument(slots, slot, param.descriptorString()));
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
        boolean returning = pc + size == words.length - 1;
        require(returning ? (kind(descriptor) == 1) == wide : !wide);
        var scratch = new Variable[code.registers()];
        var step = wide ? DexWideDecoder.decode(words, pc, pc, scratch) : DexIntDecoder.decode(words, pc, pc, 0, scratch);
        require(step != null);
        int slot = ((Variable) step.instruction().resultValue()).slot();
        require(!returning || slot == Short.toUnsignedInt(words[pc + size]) >>> 8);
        var value = (ConstantValue) step.instruction().operands().getFirst();
        long bits = ((Number) value.value()).longValue();
        if (!returning) {
            // 仅允许原始 int 字位作为 int 使用, 不能据此假设浮点, 布尔或空引用.
            String type = bits == 0 ? nullArgument(pc + size, slot) : null;
            if (type != null) {
                bind(pc, slot, type, "null");
            } else {
                bind(pc, slot, "I", Long.toString(bits));
            }
            return size;
        }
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

    // 零常量仅在紧邻的调用按引用参数读取时解释为 null. 临时变量保留参数类型以固定重载.
    private String nullArgument(int pc, int slot) {
        int op = words[pc] & 255;
        if (DexInvokeDecoder.width(op) == 0 || op >= 0x74) {
            return null;
        }
        var target = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
        require(target != null);
        int word = Short.toUnsignedInt(words[pc]);
        int encoded = Short.toUnsignedInt(words[pc + 2]) | ((word & 0xf00) << 8);
        int index = op == 0x71 ? 0 : 1;
        for (var parameter : MethodTypeDesc.ofDescriptor(target.descriptor()).parameterList()) {
            require(index < 5 && index < word >>> 12);
            String descriptor = parameter.descriptorString();
            if (DexInvokeDecoder.registerAt(false, encoded, index) == slot && kind(descriptor) == 2) {
                return descriptor;
            }
            index += DexTypedRegisters.width(descriptor);
        }
        return null;
    }

    // 返回值与字段读写共用 DEX 宽度分类.
    private static int kind(String descriptor) {
        return switch (descriptor.charAt(0)) {
            case 'L', '[' -> 2;
            case 'D', 'J' -> 1;
            default -> 0;
        };
    }

    // 每次求值只写一条语句, 后续仅复制临时变量.
    private void bind(int pc, int slot, String descriptor, String expression) {
        String name = "value" + pc;
        slots.put(slot, descriptor, name);
        statement(type(descriptor) + " " + name + " = " + expression);
    }

    // 语句与片段行表同步推进.
    private void statement(String source) {
        require(text.length() + source.length() < 65536);
        text.append("    ").append(source).append(";\n");
        line++;
    }
}
