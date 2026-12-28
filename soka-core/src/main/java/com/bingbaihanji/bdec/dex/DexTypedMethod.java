package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ir.ConstantValue;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.dex.DexDiagnostic.Reason;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 类型化方法的声明和直线片段. 每次字段读取和调用都在原位置求值, 复制只传播不可变版本. */
final class DexTypedMethod {
    private final DexCode code;
    private final String owner;
    private final short[] words;
    private final DexTypedRegisters slots;
    private final Map<Integer, Integer> lines = new HashMap<>();
    private final Set<Integer> structural = new HashSet<>();
    private final StringBuilder text = new StringBuilder();
    private int line = 2;
    private final Set<String> initialized = new HashSet<>();
    private boolean classInitializer;
    private boolean constructor;
    private String methodKey;

    private final DexWorkspace workspace;
    private DexTypedSsa ssa;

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
        return emit(code, owner, name, descriptor, workspace, new DexDiagnostic.Progress());
    }

    static Optional<DexFrontend.Preview> emit(DexCode code, String owner, String name, String descriptor,
                                              DexWorkspace workspace, DexDiagnostic.Progress progress) {
        try {
            progress.stage = Reason.SIGNATURE;
            var proto = MethodTypeDesc.ofDescriptor(descriptor);
            progress.stage = Reason.SIZE_LIMIT;
            return Optional.of(new DexTypedMethod(code, owner, workspace).method(name, proto, progress));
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
    private DexFrontend.Preview method(String name, MethodTypeDesc proto, DexDiagnostic.Progress progress) {
        methodKey = name + proto.descriptorString();
        progress.stage = Reason.SIGNATURE;
        boolean init = name.equals("<init>");
        constructor = init;
        boolean clinit = name.equals("<clinit>");
        classInitializer = clinit;
        require(!clinit || proto.descriptorString().equals("()V") && Modifier.isStatic(code.accessFlags())
                && code.exceptions().isEmpty());
        int slot = code.registers() - code.inputs();
        int flags = code.accessFlags();
        if (!Modifier.isStatic(flags)) {
            slots.put(slot++, "L" + owner + ";", "this");
        }
        String result = proto.returnType().descriptorString();
        DexGenericSignature signature = null;
        var bindings = code.signature().isEmpty() ? null : new DexGenericBindings(workspace, owner);
        if (bindings != null) {
            var variables = Modifier.isStatic(flags) ? java.util.List.<String>of() : bindings.variables(owner);
            signature = bindings.parse(code.signature(), proto, variables);
        }
        require(signature == null || !init && !clinit && code.handlers().isEmpty() && kind(result) == 2);
        var params = new ArrayList<String>();
        // 调试名不能隐藏生成的临时变量或静态调用限定名, 有冲突时整组回退.
        var debug = code.parameterNames();
        var roots = new HashSet<String>();
        code.methods().values().forEach(m -> roots.add(m.owner().split("/", 2)[0]));
        code.fieldRefs().values().forEach(field -> roots.add(field.owner().split("/", 2)[0]));
        // 泛型形参也可能遮蔽静态调用的首段, 此时换用调试参数名无法消除歧义.
        require(signature == null || java.util.Collections.disjoint(roots, signature.bounds().keySet()));
        var loop = init || clinit || !code.handlers().isEmpty() ? DexLoopShape.NONE
                : DexLoopShape.detect(words, proto.descriptorString());
        roots.addAll(loop.reserved());
        if (!code.handlers().isEmpty()) {
            require(!init && !clinit);
            roots.add("caught");
        }
        // 匿名体的静态限定名不在外围方法的引用表中. 内联时避免调试形参名遮蔽其包名.
        boolean anonymous = !debug.isEmpty() && code.types().values().stream()
                .anyMatch(t -> DexWorkspace.anonymousCandidate(t, owner));
        boolean named = !anonymous && debug.size() == proto.parameterCount() && debug.stream()
                .noneMatch(n -> n.matches("value[0-9]+") || roots.contains(n));
        boolean capturesOuter = init && (words[0] & 255) == 0x5b;
        if (capturesOuter) {
            require(proto.parameterCount() > 0);
            workspace.verifyOuterCapture(owner, code, proto.parameterType(0).descriptorString());
            slot++;
        }
        for (int i = capturesOuter ? 1 : 0; i < proto.parameterCount(); i++) {
            var arg = proto.parameterType(i);
            String descriptor = arg.descriptorString();
            String param = named ? debug.get(i) : "p" + params.size();
            String sourceType = signature == null ? workspace.type(descriptor, owner) : signature.parameters().get(i);
            roots.add(param);
            params.add(sourceType + " " + param);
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
                require((flags & ~0x10007) == 0);
                progress.stage = Reason.NESTED_CONSTRUCTOR;
                text.append(workspace.constructorName(owner, capturesOuter));
                progress.stage = Reason.SIGNATURE;
            } else {
                if (signature != null && !signature.prefix().isEmpty()) {
                    text.append(signature.prefix()).append(' ');
                }
                text.append(signature == null ? workspace.type(result, owner) : signature.result()).append(' ').append(name);
            }
            text.append('(').append(String.join(", ", params)).append(") ");
            if (!code.exceptions().isEmpty()) {
                var exceptions = code.exceptions().stream().map(t -> workspace.type("L" + t + ";")).toList();
                text.append("throws ").append(String.join(", ", exceptions)).append(' ');
            }
        }
        text.append("{\n");
        if (loop != DexLoopShape.NONE) {
            progress.stage = Reason.LOOP;
            return loop.emit(code, slots, owner, text.toString());
        }
        if (!init && !clinit && code.handlers().isEmpty() && result.equals("Z") && (words[0] & 255) == 0xdf) {
            progress.stage = Reason.BRANCH;
            return DexPureChoice.negate(code, slots, result, text.toString());
        }
        ssa = new DexTypedSsa(code, owner, proto, workspace, signature, bindings, progress);
        boolean cyclic = ssa.graph().nodes().stream().anyMatch(node ->
                node.next().stream().anyMatch(next -> next <= node.pc()));
        if (!code.handlers().isEmpty()) {
            progress.stage = Reason.EXCEPTION_FLOW;
            if (cyclic) {
                var first = code.handlers().getFirst();
                if (first.type() == null && result.equals("V")) {
                    if (code.handlers().size() == 1) {
                        return new DexLoopRegions(code, ssa, this, result, text.toString(), roots, ssa.loopInputs())
                                .emitMonitorLoop(slots);
                    }
                    var plan = DexMonitorFinally.analyze(code, ssa);
                    return new DexLoopRegions(code, ssa, this, result, text.toString(), roots, ssa.loopInputs())
                            .emitMonitor(slots, plan);
                }
                if (ssa.graph().nodes().stream().anyMatch(node -> node.next().stream()
                        .anyMatch(next -> next <= node.pc() && next >= first.target()))) {
                    var prefix = DexTryPrefix.analyze(code, ssa);
                    var inputs = ssa.loopInputs();
                    return new DexLoopRegions(code, ssa, this, result, text.toString(), roots, inputs)
                            .emitPrefix(slots, prefix);
                }
                var guard = DexLoopCatch.analyze(code, ssa.graph());
                var live = ssa.loopInputs();
                return new DexLoopRegions(code, ssa, this, result, text.toString(), roots, live)
                        .emitGuarded(slots, guard);
            }
            return new DexTypedTry(code, result, this, text.toString(), ssa).emit(slots);
        }
        progress.stage = cyclic ? Reason.LOOP : Reason.BRANCH;
        if (!init && !clinit && (words[words.length - 1] & 255) == 0x27
                && ssa.graph().nodes().getLast().pc() == words.length - 1) {
            var loops = cyclic ? DexNaturalLoops.analyze(ssa.graph()) : java.util.List.<DexNaturalLoops.Loop>of();
            return new DexLoopRegions(code, ssa, this, result, text.toString(), roots, ssa.loopInputs())
                    .emit(slots, loops);
        }
        if (!init && !clinit && cyclic) {
            return new DexCountedLoop(code, ssa, this, result, text.toString()).emit(slots, roots);
        }
        if (!init && !clinit && ssa.graph().nodes().stream().anyMatch(node -> node.next().size() == 2)) {
            if (DexPureChoice.supports(words, ssa.graph())) {
                return DexPureChoice.emit(code, slots, result, text.toString(), ssa, workspace);
            }
            try {
                return new DexBranchTree(code, ssa.graph(), this, result, text.toString()).emit(slots.copy());
            } catch (IllegalArgumentException unsupportedTree) {
                // 共享尾部有可观察操作时不能复制路径. 从原始输入重新按合流区间验证.
                require(signature == null && ssa.graph().nodes().stream().allMatch(node ->
                        node.next().stream().allMatch(next -> next > node.pc())));
                return new DexLoopRegions(code, ssa, this, result, text.toString(), roots, ssa.loopInputs())
                        .emit(slots, java.util.List.of());
            }
        }
        progress.stage = Reason.SUPER_CONSTRUCTOR;
        int pc = init ? superCall(capturesOuter) : 0;
        progress.stage = init ? Reason.CONSTRUCTOR : Reason.STRAIGHT_LINE;
        int last = ssa.graph().nodes().getLast().pc();
        straight(pc, last);
        // 构造器只走直线路径. 每个重载都必须独立完成全部实例 final 赋值.
        if (init) {
            require(code.fields().values().stream().allMatch(field -> field.isStatic() || !field.isFinal()
                    || initialized.contains(field.name())));
        }
        finish(last, result, clinit || init);
        // 返回后的对齐填充和数组载荷不是可执行指令, 不生成 PC 映射.
        return new DexFrontend.Preview(text.append("}\n").toString(), lines, structural, java.util.List.of());
    }

    // 为单个直线区间产生相对行表. 不允许跨越 try 边界合并调用和结果.
    DexFrontend.Preview segment(int start, int end, String result, DexTypedRegisters registers, boolean returning) {
        if (returning && (words[end - 1] & 255) == 0x27) {
            return DexThrowTail.emit(code, ssa, workspace, owner, start, end, registers);
        }
        var part = new DexTypedMethod(code, owner, workspace, registers);
        part.ssa = ssa;
        part.methodKey = methodKey;
        part.line = 1;
        part.straight(start, returning ? end - 1 : end);
        if (returning) {
            part.finish(end - 1, result, false);
        }
        return new DexFrontend.Preview(part.text.toString(), part.lines, part.structural, java.util.List.of());
    }

    // 只接受能完整消费区间的求值序列.
    private void straight(int pc, int end) {
        while (pc < end) {
            lines.put(pc, line);
            int op = words[pc] & 255;
            if (words[pc] == 0) {
                // D8 可在静态初始化器的行号边界插入 nop. 不将载荷头当作空操作.
                structural.add(pc++);
            } else if (op >= 1 && op <= 9) {
                structural.add(pc);
                pc += slots.move(words, pc);
            } else if (ssa.array(pc) != null) {
                array(pc, ssa.array(pc));
                pc += DexArrayOp.width(op);
            } else if (ssa.filledArray(pc) != null) {
                var init = ssa.filledArray(pc);
                require(pc + 3 < end);
                lines.put(pc + 3, line);
                bind(pc, Short.toUnsignedInt(words[pc + 3]) >>> 8, init.descriptor(), init.expression(slots, workspace));
                pc += 4;
            } else if (op == 0x26) {
                // 紧邻的数组分配已经合并了全部元素, 不把填充动作移过其他求值.
                lines.put(pc, lines.get(pc - 2));
                structural.add(pc);
                pc += 3;
            } else if (ssa.staticAccess(pc) != null) {
                staticField(pc, ssa.staticAccess(pc));
                pc += 2;
            } else if (DexIntDecoder.literalOp(op)) {
                var literal = DexIntDecoder.literal(words, pc);
                bind(pc, literal.dest(), "I", literal.expression(slots));
                pc += 2;
            } else if (ssa.reference(pc) != null) {
                var reference = ssa.reference(pc);
                bind(pc, reference.output(), reference.result(), reference.expression(slots, workspace, ssa.sourceType(pc)));
                pc += 2;
            } else if (op == 0x22) {
                pc += allocate(pc, end);
            } else if (op == 0x1a) {
                String literal = DexTypes.quote(code.strings().get(Short.toUnsignedInt(words[pc + 1])));
                bind(pc, Short.toUnsignedInt(words[pc]) >>> 8, "Ljava/lang/String;", literal);
                pc += 2;
            } else if (op >= 0x52 && op <= 0x5f) {
                field(pc, op);
                pc += 2;
            } else if (op >= 0x12 && op <= 0x19) {
                pc += constant(pc, op);
            } else if (DexFloatCompare.supports(op)) {
                var compare = DexFloatCompare.read(words, pc, code.registers());
                bind(pc, compare.dest(), "I", compare.expression(slots));
                pc += 2;
            } else if (DexNumeric.width(op) != 0) {
                var math = DexNumeric.read(words, pc, code.registers());
                bind(pc, math.dest(), math.result(), math.expression(slots));
                pc += math.width();
            } else {
                require(DexInvokeDecoder.typedWidth(op) != 0);
                pc += invoke(pc, op);
            }
        }
        require(pc == end);
    }

    // 数组读取独立绑定, 不把可能抛错的求值移到调用或写回之后.
    private void array(int pc, DexArrayOp op) {
        if (op.op() == 0x23) {
            String type = code.types().get(Short.toUnsignedInt(words[pc + 1]));
            int dimensions = type.lastIndexOf('[') + 1;
            String base = workspace.type(type.substring(dimensions), owner);
            String size = slots.read(op.index(), "I");
            if (pc + 2 < words.length && (words[pc + 2] & 255) == 0x26) {
                bind(pc, op.value(), type, "new " + base + "[]" + DexArrayPayload.elements(words, pc + 2, type));
                return;
            }
            bind(pc, op.value(), type, "new " + base + "[" + size + "]" + "[]".repeat(dimensions - 1));
            return;
        }
        String type = slots.descriptor(op.array());
        require(type.startsWith("["));
        String target = slots.read(op.array(), type);
        if (op.op() == 0x21) {
            bind(pc, op.value(), "I", target + ".length");
            return;
        }
        String element = op.component(type);
        String access = target + "[" + slots.read(op.index(), "I") + "]";
        if (op.store()) {
            statement(access + " = " + workspace.argument(slots, op.value(), element));
        } else {
            bind(pc, op.value(), element, access);
        }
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

    // 构造调用前只传播无副作用的常量和复制. this 可以复制到连续参数区, 但不能作为实参逸出.
    private int superCall(boolean capturesOuter) {
        int pc = 0;
        if (capturesOuter) {
            // 隐式外围赋值归属构造器声明. 被隐藏的形参不进入槽表, 后续不能误用.
            lines.put(0, 1);
            structural.add(0);
            pc = 2;
        }
        while (pc < words.length) {
            int op = words[pc] & 255;
            if (op == 0x70 || op == 0x76) {
                break;
            }
            lines.put(pc, line);
            structural.add(pc);
            if (op >= 1 && op <= 9) {
                pc += slots.move(words, pc);
            } else {
                require(op >= 0x12 && op <= 0x19);
                pc += constant(pc, op, true);
            }
        }
        require(pc <= words.length - 4);
        var call = ssa.call(pc);
        require(slots.read(call.receiver(), "L" + owner + ";").equals("this"));
        if ((words[pc] & 255) == 0x70) {
            int packed = Short.toUnsignedInt(words[pc + 2]) | (words[pc] & 0xf00) << 8;
            require((packed >>> ((Short.toUnsignedInt(words[pc]) >>> 12) * 4)) == 0);
        }
        workspace.verifySuperConstructor(call.method(), owner, code, pc);
        var args = new ArrayList<String>();
        for (var arg : call.arguments()) {
            require(!slots.read(arg.slot(), slots.descriptor(arg.slot())).equals("this"));
            args.add(workspace.argument(slots, arg.slot(), arg.type()));
        }
        lines.put(pc, line);
        statement("super(" + String.join(", ", args) + ")");
        return pc + 3;
    }

    // 静态访问可能触发类初始化或 volatile 同步, 每次读取均在原地址求值.
    private void staticField(int pc, DexStaticAccess access) {
        var field = access.field();
        String target = access.qualifier() + "." + field.name();
        if (access.store()) {
            if (field.isFinal()) {
                require(classInitializer && access.local() && !field.encoded()
                        && !field.name().matches("value[0-9]+") && initialized.add(field.name()));
                target = field.name();
            }
            statement(target + " = " + fieldValue(field, access.slot()));
        } else {
            require(!classInitializer || !access.local() || !field.isFinal() || field.encoded()
                    || initialized.contains(field.name()) || field.descriptor().length() == 1 && !ssa.writesStatic(field));
            bind(pc, access.slot(), field.descriptor(), target, field.sourceType());
        }
    }

    // 两个参数化字段之间的直接赋值必须保留相同实参, 不能只比较擦除描述符.
    private String fieldValue(DexCode.Field field, int slot) {
        String source = slots.generic(slot);
        require(source.isEmpty() || field.sourceType().isEmpty() || field.sourceType().equals(source));
        return workspace.argument(slots, slot, field.descriptor(), owner);
    }

    // 先解析字段的声明和接收者, 再对照读写宽度.
    private void field(int pc, int op) {
        int index = Short.toUnsignedInt(words[pc + 1]);
        var field = code.fields().get(index);
        int word = Short.toUnsignedInt(words[pc]);
        String receiver;
        if (field == null) {
            var ref = code.fieldRefs().get(index);
            if (!constructor && ref != null && op == 0x54 && (workspace.captured(ref) != null
                    || ref.owner().equals(owner) && ref.name().matches("this\\$[0-9]+"))) {
                require(ref.descriptor().startsWith("L") || ref.descriptor().startsWith("["));
                String receiverType = "L" + ref.owner() + ";";
                require(ref.owner().equals(owner) ? slots.read(word >>> 12, receiverType).equals("this")
                        : slots.enclosing(word >>> 12, receiverType));
                String capture = workspace.captured(ref);
                if ("".equals(capture)) {
                    slots.putEnclosing(word >>> 8 & 15, ref.descriptor());
                } else {
                    slots.put(word >>> 8 & 15, ref.descriptor(), capture != null ? capture : workspace.outerReceiver(ref));
                }
                structural.add(pc);
                return;
            }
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
            require(!constructor || !field.isFinal() || !receiver.equals("this") || initialized.contains(field.name()));
            // 只有相邻返回且读取同一槽时才直接输出字段, 保留 volatile 的原始读取次数.
            int next = pc + 2;
            if (!DexEffects.of(op, field).volatileAccess() && next == words.length - 1
                    && (words[next] & 255) == 0xf + kind(descriptor)
                    && Short.toUnsignedInt(words[next]) >>> 8 == slot) {
                slots.put(slot, descriptor, target);
                structural.add(next);
            } else {
                bind(pc, slot, descriptor, target, field.sourceType());
            }
        } else {
            require(op == 0x59 + offset);
            if (field.isFinal()) {
                require(constructor && code.fields().containsKey(index) && receiver.equals("this")
                        && !field.encoded() && initialized.add(field.name()));
            }
            statement(target + " = " + fieldValue(field, slot));
        }
    }

    // 只合并同一直线段内的 new-instance 和 invoke-direct, 禁止把旧槽中的值作为未初始化对象的参数.
    private int allocate(int pc, int end) {
        int slot = Short.toUnsignedInt(words[pc]) >>> 8;
        String target = code.types().get(Short.toUnsignedInt(words[pc + 1]));
        int invoke = pc + 2;
        // D8 可在分配后才读取外层 final 捕获. 仅沿已绑定的 this 读取, 不移动普通字段访问.
        if (workspace.inCallback() && DexWorkspace.anonymousCandidate(target, owner)) {
            while (invoke + 2 <= end && (words[invoke] & 255) == 0x54) {
                int word = Short.toUnsignedInt(words[invoke]);
                var ref = code.fieldRefs().get(Short.toUnsignedInt(words[invoke + 1]));
                require(ref != null && workspace.captured(ref) != null && (word >>> 8 & 15) != slot
                        && word >>> 12 != slot);
                lines.put(invoke, line);
                field(invoke, 0x54);
                invoke += 2;
            }
        }
        int capturedEnd = invoke;
        // 只折叠无副作用的数值定义, 不把求值移到分配之前. 宽值的高位也不能覆盖未初始化对象.
        while (invoke < end) {
            int op = words[invoke] & 255;
            if (op < 0x12 || op > 0x19) {
                break;
            }
            int dest = Short.toUnsignedInt(words[invoke]) >>> 8;
            if (op == 0x12) {
                dest &= 15;
            }
            require(dest != slot && (op < 0x16 || dest + 1 != slot));
            lines.put(invoke, line);
            structural.add(invoke);
            invoke += constant(invoke, op, true);
        }
        // D8 可把字符串常量放在分配和构造之间. 只在同一直线段保留该参数, 不移动其他调用.
        if (invoke < end && (words[invoke] & 255) == 0x1a) {
            int dest = Short.toUnsignedInt(words[invoke]) >>> 8;
            require(dest != slot && invoke + 5 <= end);
            var constructor = ssa.call(invoke + 2);
            require(constructor.method().descriptor().equals("(Ljava/lang/String;)V")
                    && constructor.arguments().getFirst().slot() == dest);
            // Java 先分配对象再求值参数, 直接把字面量放回实参, 不把取值提前到 new 之前.
            String literal = DexTypes.quote(code.strings().get(Short.toUnsignedInt(words[invoke + 1])));
            slots.put(dest, "Ljava/lang/String;", literal);
            lines.put(invoke, line);
            structural.add(invoke);
            invoke += 2;
        }
        // 只有具名对象能直接保留 new 的求值语义, 匿名体和桥接参数另有作用域.
        DexConstructorArgument chain = null;
        if (invoke < end && (DexNumeric.width(words[invoke] & 255) != 0
                || DexEffects.of(words[invoke] & 255) == DexEffects.INVOKE_STATIC)) {
            require(!DexWorkspace.anonymousCandidate(target, owner));
            chain = DexConstructorArgument.read(code, ssa, workspace, owner, slots, invoke, end, slot);
            invoke = chain.init();
        }
        require(invoke + 3 <= end);
        int word = Short.toUnsignedInt(words[invoke]);
        var call = ssa.call(invoke);
        var method = call.method();
        require(((word & 255) == 0x70 || (word & 255) == 0x76)
                && method.owner().equals(target) && method.name().equals("<init>"));
        require(call.receiver() == slot && call.result().equals("V"));
        boolean bridge = DexConstructorBridge.hasMarker(method.descriptor());
        if (chain != null) {
            require(!bridge && chain.consumedOnceBy(call));
            int argumentLine = chain.callPc() < 0 ? line : line + 1;
            for (int arithmetic : chain.arithmetic()) {
                structural.add(arithmetic);
                lines.put(arithmetic, argumentLine);
            }
            if (chain.callPc() >= 0) {
                lines.put(chain.callPc(), argumentLine);
                lines.put(chain.callPc() + 3, argumentLine);
            }
        }
        if (bridge) {
            require(call.arguments().getLast().slot() != slot);
            ssa.verifyNullMarker(invoke, call.arguments().getLast().slot(), words);
            workspace.verifyBridge(method, owner, code, invoke);
        }
        var args = new ArrayList<String>();
        int count = call.arguments().size() - (bridge ? 1 : 0);
        for (int i = 0; i < count; i++) {
            var arg = call.arguments().get(i);
            require(slot < arg.slot() || slot >= arg.slot() + DexTypedRegisters.width(arg.type()));
            String value = workspace.argument(slots, arg.slot(), arg.type());
            // 宿主只允许调用和紧邻的结果共享精确行. 构造调用仍锚定 new 所在行.
            if (chain != null && chain.callPc() >= 0 && arg.slot() == chain.slot()) {
                value = "\n        " + value;
            }
            args.add(value);
        }
        if (chain != null) {
            slots.invalidate(chain.slot());
        }
        structural.add(pc);
        lines.put(invoke, line);
        if (DexWorkspace.anonymousCandidate(target, owner)) {
            String contract = workspace.allocationType(target, owner);
            if (contract.equals("Ljava/lang/Runnable;") && args.size() == 1 && !workspace.inCallback()) {
                String action = workspace.action(method, owner, methodKey, call.arguments().getFirst().type(), args.getFirst());
                bind(pc, slot, contract, action);
            } else {
                require(!bridge && invoke == capturedEnd);
                var action = DexAnonymous.render(workspace, owner, methodKey, call, args, pc, ssa.sourceType(pc));
                action.declarations().forEach(this::statement);
                lines.put(pc, line);
                lines.put(invoke, line);
                bind(pc, slot, contract, action.expression());
            }
        } else {
            if (!bridge) {
                workspace.verifyConstructor(method, owner);
            }
            String descriptor = "L" + target + ";";
            bind(pc, slot, descriptor, "new " + workspace.type(descriptor, owner) + "(" + String.join(", ", args) + ")");
        }
        return invoke + 3 - pc;
    }

    // 35c/3rc 参数必须逐字吻合原型, 包括宽参数的连续高半槽.
    private int invoke(int pc, int op) {
        var decoded = ssa.call(pc);
        var method = decoded.method();
        boolean stat = decoded.receiver() < 0;
        boolean parent = DexInvokeDecoder.isSuper(op);
        if (DexNestAccessor.matches(method.name())) {
            require(stat && ssa.sourceType(pc) == null && !method.owner().matches("(?:p|value)[0-9]+(?:/.*)?"));
            return invokeAccessor(pc, decoded);
        }
        boolean nestedStatic = stat && method.owner().contains("$");
        if (nestedStatic) {
            workspace.verifyStaticMember(method, owner);
        }
        if (parent) {
            // 不能把同类型参数或被覆盖的 this 槽改写成对当前实例的父类调用.
            require(!stat && slots.read(decoded.receiver(), "L" + owner + ";").equals("this")
                    && ssa.sourceType(pc) == null);
            workspace.verifySuperCall(method, owner);
        } else if ((op == 0x6e || op == 0x74) && method.accessFlags() == -1 && method.owner().equals(owner)) {
            // 符号引用指向本类, 实际声明可以来自其父类. 无工作区时不能确认继承关系.
            require(workspace.definition(owner).isPresent());
            workspace.verifyCall(method, owner, op, code, pc);
        } else if (!DexTypedCall.arrayClone(method, op)) {
            require(DexInvokeDecoder.validTarget(method, owner, stat, op == 0x70 || op == 0x76, nestedStatic));
            workspace.verifyCall(method, owner, op, code, pc);
        }
        // 限定名首段被参数或局部变量遮蔽时, Java 会将静态访问绑定为表达式.
        require(!stat || !method.owner().matches("(?:p|value)[0-9]+(?:/.*)?"));
        String receiver;
        if (parent) {
            receiver = "super";
        } else if (stat) {
            receiver = workspace.type("L" + method.owner() + ";", owner);
        } else if (ssa.sourceType(pc) != null && !method.owner().startsWith("java/")) {
            // 已对照实际接收者核准整个声明链, 转为原始父类型反而会丢失类型实参.
            receiver = slots.read(decoded.receiver(), slots.descriptor(decoded.receiver()));
        } else {
            receiver = workspace.argument(slots, decoded.receiver(), decoded.receiverType());
        }
        // 已知参数化字段不能继续把 put 的两个实参都强转为 Object.
        String generic = stat ? "" : slots.generic(decoded.receiver());
        String inferred = "";
        boolean typed = ssa.sourceType(pc) != null;
        if (!generic.isEmpty() && !typed) {
            var resultType = DexGenericCalls.fieldCall(decoded, generic, slots, op);
            if (resultType == null) {
                // 未证明的写入按原始擦除接收者调用, 不凭字段签名插入新的运行时类型检查.
                receiver = "((" + workspace.type("L" + method.owner() + ";") + ") " + receiver + ")";
            } else {
                inferred = resultType;
                typed = true;
            }
        }
        var args = new ArrayList<String>();
        for (var arg : decoded.arguments()) {
            // 已核对的泛型调用没有同元数重载, 强制转 Object 会破坏 singletonList 的实参推断.
            require(!typed || !slots.isSharedNull(arg.slot()));
            args.add(!typed ? workspace.argument(slots, arg.slot(), arg.type(), owner)
                    : slots.read(arg.slot(), slots.descriptor(arg.slot())));
        }
        String call = receiver + "." + method.name() + "(" + String.join(", ", args) + ")";
        return finishInvocation(pc, decoded.result(), call, inferred);
    }

    // 实例访问器的首参是经过核准的外围实例. 其他实参继续按桥接原型逐项绑定.
    private int invokeAccessor(int pc, DexTypedCall decoded) {
        var method = decoded.method();
        var args = new ArrayList<String>();
        String receiver = null;
        for (var arg : decoded.arguments()) {
            if (receiver == null && !DexNestAccessor.staticMethod(method.name())) {
                receiver = slots.read(arg.slot(), arg.type());
            } else {
                require(slots.generic(arg.slot()).isEmpty());
                args.add(workspace.argument(slots, arg.slot(), arg.type(), owner));
            }
        }
        require(receiver != null || DexNestAccessor.staticMethod(method.name()));
        String call = workspace.expandAccessor(owner, method, receiver, args);
        int next = words[pc + 3] & 255;
        require(!DexNestAccessor.fieldRead(method.name()) || next >= 10 && next <= 12);
        return finishInvocation(pc, decoded.result(), call, "");
    }

    // 普通调用和访问器展开共享结果宽度检查与指令行号.
    private int finishInvocation(int pc, String result, String call, String inferred) {
        int next = Short.toUnsignedInt(words[pc + 3]);
        if ((next & 255) >= 10 && (next & 255) <= 12) {
            require(!result.equals("V") && (next & 255) == 10 + kind(result));
            lines.put(pc + 3, line);
            bind(pc, next >>> 8, result, call, inferred);
            return 4;
        }
        statement(call);
        return 3;
    }

    // 由同一定义的所有使用点解释位模式, 直接返回时才省略临时变量.
    private int constant(int pc, int op) {
        return constant(pc, op, false);
    }

    // 构造参数不能生成前置局部声明. 显式固定窄整数和空引用的类型, 避免重载分派变化.
    private int constant(int pc, int op, boolean inline) {
        String descriptor = ssa.constantType(pc);
        boolean wide = op >= 0x16;
        int size = wide ? DexWideDecoder.width(op) : DexIntDecoder.width(op);
        var scratch = new Variable[code.registers()];
        var step = wide ? DexWideDecoder.decode(words, pc, pc, scratch) : DexIntDecoder.decode(words, pc, pc, 0, scratch);
        require(step != null);
        int slot = ((Variable) step.instruction().resultValue()).slot();

        var value = (ConstantValue) step.instruction().operands().getFirst();
        long bits = ((Number) value.value()).longValue();
        if (ssa.sharedInteger(pc)) {
            require(op == 0x12);
            slots.putSharedInteger(slot, (int) bits, ssa.sharedNull(pc));
            structural.add(pc);
            return size;
        }
        if (ssa.sharedNull(pc)) {
            require(bits == 0 && op == 0x12);
            slots.putSharedNull(slot);
            structural.add(pc);
            return size;
        }
        String literal = literal(descriptor, bits);
        int next = pc + size;
        require(DexEffects.of(op).discardable());
        if (inline) {
            if (literal.equals("null") || "BSC".contains(descriptor)) {
                literal = "((" + workspace.type(descriptor) + ") " + literal + ")";
            }
            slots.put(slot, descriptor, literal);
        } else if (!code.signature().isEmpty() && literal.equals("null") || next == words.length - 1
                && (words[next] & 255) == 0xf + kind(descriptor) && Short.toUnsignedInt(words[next]) >>> 8 == slot) {
            structural.add(pc);
            slots.put(slot, descriptor, literal);
        } else {
            bind(pc, slot, descriptor, literal);
        }
        return size;
    }

    // 常量和数组数据使用同一套位模式转换, 不把非有限浮点数改写成普通数值.
    static String literal(String descriptor, long bits) {
        return switch (descriptor) {
            case "Z" -> { require(bits == 0 || bits == 1); yield Boolean.toString(bits != 0); }
            case "J" -> bits + "L";
            // 只接受规范 NaN. 用浮点常量表达式避免限定名被参数或字段遮蔽.
            case "D" -> {
                double d = Double.longBitsToDouble(bits);
                if (Double.isNaN(d)) {
                    require(bits == Double.doubleToLongBits(Double.NaN));
                    yield "(0.0D / 0.0D)";
                }
                if (Double.isInfinite(d)) {
                    yield d < 0 ? "(-1.0D / 0.0D)" : "(1.0D / 0.0D)";
                }
                yield d + "D";
            }
            case "F" -> {
                // 指令和编码初值分别可能按有符号和无符号扩展, 只比较原始 32 位.
                int raw = (int) bits;
                float f = Float.intBitsToFloat(raw);
                if (Float.isNaN(f)) {
                    require(raw == Float.floatToIntBits(Float.NaN));
                    yield "(0.0F / 0.0F)";
                }
                if (Float.isInfinite(f)) {
                    yield f < 0 ? "(-1.0F / 0.0F)" : "(1.0F / 0.0F)";
                }
                yield f + "F";
            }
            case "I", "B", "S", "C" -> {
                require(descriptor.equals("I") || descriptor.equals("B") && bits == (byte) bits
                        || descriptor.equals("S") && bits == (short) bits || descriptor.equals("C") && bits == (char) bits);
                yield Long.toString(bits);
            }
            default -> { require(kind(descriptor) == 2 && bits == 0); yield "null"; }
        };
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
        bind(pc, slot, descriptor, expression, "");
    }

    // 保留具体接收者类型, 擦除返回值仍在 DEX check-cast 处才允许收窄.
    private void bind(int pc, int slot, String descriptor, String expression, String generic) {
        if (ssa.unusedPureDefinition(pc)) {
            // 先让解码器核对操作数和类型再消除结果. 覆盖仍然生效, 不得读回旧版本.
            slots.invalidate(slot);
            if (DexTypedRegisters.width(descriptor) == 2) {
                slots.invalidate(slot + 1);
            }
            structural.add(pc);
            return;
        }
        String name = "value" + pc;
        slots.put(slot, descriptor, name, generic);
        String inferred = generic.isEmpty() ? ssa.sourceType(pc) : generic;
        String type = inferred == null ? workspace.type(descriptor, owner) : inferred;
        statement(type + " " + name + " = " + expression);
    }

    // 语句与片段行表同步推进.
    private void statement(String source) {
        require(text.length() + source.length() < 65536);
        text.append("    ").append(source).append(";\n");
        // 匿名方法有独立的指令空间. 外层只保留创建行, 后续语句按实际换行数偏移.
        line += 1 + (int) source.chars().filter(c -> c == '\n').count();
    }
}
