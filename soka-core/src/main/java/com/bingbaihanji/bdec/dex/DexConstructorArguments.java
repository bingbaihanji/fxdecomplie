package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import com.bingbaihanji.bdec.bytecode.model.AccessFlags;

import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 在 this 或 super 之前按 Java 从左到右的求值顺序折叠静态读取和调用. */
final class DexConstructorArguments {
    // 每次嵌套都会重新缩进已有子树, 在构建表达式之前限制总操作数和中间文本长度.
    private static final int MAX_EFFECTS = 16;
    // 与方法发射器的语句容量一致.
    private static final int MAX_SOURCE = 65_536;
    // 构造前的寄存器版本与普通发射路径共用同一份 SSA.
    private final DexCode code;
    // 当前构造器所属类.
    private final String owner;
    // 核准调用目标和实参转换的声明环境.
    private final DexWorkspace workspace;
    // 复制链和后续活跃性均按真实定义检查.
    private final DexTypedSsa ssa;
    // 只传播带类型的表达式, 不在委托前生成局部变量.
    private final DexTypedRegisters slots;
    // 以 sget 或 move-result 的地址标识定义, 已消费的定义也保留以识别别名.
    private final Set<Integer> effects = new HashSet<>();
    // 每个栈项是一棵尚未消费的实参子树, 其中的定义按源码行顺序排列, 首项为根.
    private final ArrayDeque<List<Integer>> pending = new ArrayDeque<>();

    // 状态只在当前构造器的直线前缀内有效.
    DexConstructorArguments(DexCode code, String owner, DexWorkspace workspace, DexTypedSsa ssa,
                            DexTypedRegisters slots) {
        this.code = code;
        this.owner = owner;
        this.workspace = workspace;
        this.ssa = ssa;
        this.slots = slots;
    }

    // 字段沿用 SSA 核准的限定名和类型. 调用和结果是一条不可拆分的求值单元.
    int read(short[] words, int pc) {
        require(effects.size() < MAX_EFFECTS && !owner.contains("$")
                && code.signature().isEmpty() && !workspace.inCallback());
        var access = ssa.staticAccess(pc);
        if (access != null) {
            var field = access.field();
            require(!access.store() && field.sourceType().isEmpty());
            slots.put(access.slot(), field.descriptor(), "\n        " + access.qualifier() + "." + field.name());
            effects.add(pc);
            pending.push(List.of(pc));
            return 2;
        }
        var call = ssa.call(pc);
        require(pc + 3 < words.length && !call.result().equals("V") && ssa.sourceType(pc) == null);
        int result = Short.toUnsignedInt(words[pc + 3]);
        require((result & 255) == 0x0a + DexTypedRegisters.kind(call.result()));
        DexConstructorPairs.checkPadding(words, pc);
        String target = staticTarget(pc, words[pc] & 255, call.method());
        var order = new ArrayList<Integer>();
        order.add(pc + 3);
        String args = arguments(pc, call, order);
        slots.put(result >>> 8, call.result(), "\n        " + target + "(" + args.replace("\n", "\n    ") + ")");
        effects.add(pc + 3);
        pending.push(order);
        return 4;
    }

    // 不把未解析的符号引用当成静态方法. 直接核对声明, 排除泛型推断, 桥接和可变参数.
    private String staticTarget(int pc, int op, DexCode.Method method) {
        require(DexInvokeDecoder.validTarget(method, owner, true, false) && !DexNestAccessor.matches(method.name()));
        String target = method.owner();
        String root = target.split("/", 2)[0];
        // 不能用没有成员表的平台占位父边证明限定名未被遮蔽.
        var declarations = new DexHierarchy(name -> {
            if (workspace.definition(name).isPresent()) {
                require(!workspace.libraryContains(name));
                return workspace.node(name);
            }
            return workspace.libraries().node(name);
        });
        require(!root.matches("(?:p|value)[0-9]+") && declarations.unshadowed(owner, root));
        workspace.verifyPackageRoot(target, owner);
        workspace.verifyCall(method, owner, op, code, pc);
        var definition = workspace.definition(target);
        var actual = declarations.method(target, method.name(), method.descriptor(), owner, true)
                .orElseThrow(IllegalArgumentException::new);
        int flags = actual.accessFlags();
        require(target.equals(actual.owner()) && DexMemberFlags.validMethodFlags(flags)
                && (flags & AccessFlags.ACC_VARARGS) == 0);
        require(target.equals(owner) ? method.equals(actual) : method.accessFlags() == -1);
        if (definition.isPresent()) {
            var def = definition.get();
            require(def.reader().methodAnnotations(def.entry(), workspace.metadata(target), actual)
                    .equals(DexAnnotationReader.Annotations.EMPTY));
        } else {
            // 与本地声明一样保守拒绝声明异常, 不借用构造返回后的处理器.
            String key = method.name() + method.descriptor();
            require(Modifier.isPublic(flags) && !workspace.libraries().genericMethod(target, key)
                    && workspace.libraries().exceptions(target, key).isEmpty());
        }
        return workspace.type("L" + target + ";", owner) + "." + method.name();
    }

    // 从右向左弹出本次调用消费的后缀. 不允许跨过其他操作, 重复消费或传出未初始化的 this.
    private String arguments(int pc, DexTypedCall call, List<Integer> order) {
        var children = new ArrayDeque<List<Integer>>();
        for (var arg : call.arguments().reversed()) {
            if (!effects.isEmpty()) {
                var sources = ssa.joins().origins(pc, arg.slot());
                require(sources.size() == 1);
                int source = sources.iterator().next();
                if (effects.contains(source)) {
                    require(!pending.isEmpty() && pending.peek().getFirst() == source);
                    children.push(pending.pop());
                }
            }
        }
        children.forEach(order::addAll);
        var args = new StringBuilder();
        for (var arg : call.arguments()) {
            int slot = arg.slot();
            require(!slots.read(slot, slots.descriptor(slot)).equals("this"));
            String value = workspace.argument(slots, slot, arg.type(), owner);
            if (!args.isEmpty()) {
                args.append(value.startsWith("\n") ? "," : ", ");
            }
            require(args.length() + value.length() < MAX_SOURCE);
            args.append(value);
        }
        return args.toString();
    }

    // 每个静态操作独占精确行. 调用结果共享调用行, 所有别名在构造返回后都必须失活.
    String finish(int pc, DexTypedCall call, Map<Integer, Integer> lines, int line) {
        var order = new ArrayList<Integer>();
        String args = arguments(pc, call, order);
        require(pending.isEmpty());
        if (!effects.isEmpty()) {
            for (int slot = 0; slot < code.registers(); slot++) {
                if (ssa.liveness().isLive(pc + 3, slot)) {
                    require(Collections.disjoint(effects, ssa.joins().origins(pc + 3, slot)));
                }
            }
            for (int source : order) {
                lines.put(source, ++line);
                if (ssa.staticAccess(source) == null) {
                    lines.put(source - 3, line);
                }
            }
        }
        return args;
    }
}
