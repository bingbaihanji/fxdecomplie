package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_BRIDGE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_SYNCHRONIZED;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_SYNTHETIC;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_VARARGS;
import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.constant.MethodTypeDesc;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/** 校验 DEX 方法标志, 仅将有指令证据的同步声明转换为 Java 方法修饰符. */
final class DexMethodFlags {
    // DEX 声明位仅表示源声明, 不能代替实际加锁.
    private static final int DECLARED_SYNCHRONIZED = 0x20000;
    // 互斥的可见性位.
    private static final int VISIBILITY = Modifier.PUBLIC | Modifier.PRIVATE | Modifier.PROTECTED;
    // 有代码的普通方法不接受仅用于原生方法的同步位.
    private static final int SUPPORTED = VISIBILITY | Modifier.STATIC | Modifier.FINAL | ACC_VARARGS
            | DECLARED_SYNCHRONIZED;

    // 禁止实例化.
    private DexMethodFlags() {
        throw new AssertionError();
    }

    // 已经证明的嵌套访问器由前端单独处理, 其余桥接和合成方法不能冒充普通声明.
    static void validate(int flags, String name, String descriptor) {
        require((flags & (ACC_BRIDGE | ACC_SYNTHETIC)) == 0 && Integer.bitCount(flags & VISIBILITY) <= 1);
        if (name.equals("<clinit>")) {
            require(flags == (DexCodeReader.ACC_CONSTRUCTOR | Modifier.STATIC) && descriptor.equals("()V"));
        } else if (name.equals("<init>")) {
            require(DexConstructorPairs.validFlags(flags) && descriptor.endsWith(")V"));
        } else {
            require((flags & ~SUPPORTED) == 0);
        }
        if ((flags & ACC_VARARGS) != 0) {
            validateVarargs(flags, MethodTypeDesc.ofDescriptor(descriptor));
        }
    }

    // 零参数和非数组末参数均不能标记为可变参数.
    static void validateVarargs(int flags, MethodTypeDesc proto) {
        if ((flags & ACC_VARARGS) != 0) {
            require(proto.parameterCount() > 0 && proto.parameterType(proto.parameterCount() - 1).isArray());
        }
    }

    // 只处理最后一个形参的最外层维度, 不改变泛型实参或寄存器描述符.
    static String parameterType(int flags, MethodTypeDesc proto, int index, String type) {
        if ((flags & ACC_VARARGS) == 0 || index != proto.parameterCount() - 1) {
            return type;
        }
        require(proto.parameterType(index).isArray() && type.endsWith("[]"));
        return type.substring(0, type.length() - 2) + "...";
    }

    // 不从普通同步块反推声明位.
    static boolean declaredSynchronized(int flags) {
        return (flags & DECLARED_SYNCHRONIZED) != 0;
    }

    // 只折叠单入口, 单返回的直线方法. 所有偏移判断都基于原始指令边界.
    static SynchronizedBody synchronizedBody(DexMethodAnalysis original, String owner, String descriptor,
                                             DexWorkspace workspace) {
        var code = original.code;
        var words = code.units();
        var nodes = original.graph().nodes();
        boolean statik = Modifier.isStatic(code.accessFlags());
        int enter = statik ? 2 : 0;
        int start = enter + 1;
        int end = words.length - (code.handlers().isEmpty() ? 2 : 5);
        require(end >= start && (words[enter] & 255) == 0x1d);
        int lock = Short.toUnsignedInt(words[enter]) >>> 8;
        int first = code.registers() - code.inputs();
        if (statik) {
            require(lock < first && words[0] == (short) (lock << 8 | 0x1c)
                    && owner.equals(code.types().get(Short.toUnsignedInt(words[1]))));
        } else {
            require(code.inputs() > 0 && lock == first);
        }
        int ret = words[end + 1] & 255;
        require(words[end] == (short) (lock << 8 | 0x1e) && ret >= 0xe && ret <= 0x11);
        verifyRelease(code, nodes, start, end, lock);

        // 仅复制业务指令和原返回指令, 不修改原始代码或对源码做文本替换.
        var body = Arrays.copyOfRange(words, start, end + 1);
        body[body.length - 1] = words[end + 1];
        int flags = (code.accessFlags() & ~DECLARED_SYNCHRONIZED) | ACC_SYNCHRONIZED;
        var inner = new DexCode(flags, code.registers(), code.inputs(), body, code.fields(), code.methods(),
                code.outputs(), List.of(), code.types(), code.parameterNames(), code.strings(), code.fieldRefs(),
                code.exceptions(), code.signature());
        var analysis = new DexMethodAnalysis(inner);
        // 根据实际定义检查锁槽, 宽写入的高位也不能覆盖它.
        var ssa = new DexTypedSsa(analysis, owner, MethodTypeDesc.ofDescriptor(descriptor), workspace,
                null, null, new DexDiagnostic.Progress());
        for (var node : analysis.graph().nodes()) {
            require(!ssa.writesSlot(node.pc(), lock));
        }
        return new SynchronizedBody(analysis, original, start, end);
    }

    // 每个可能抛出的业务指令都必须直达同一释放尾, 且原样重抛捕获的异常.
    private static void verifyRelease(DexCode code, List<DexExceptionGraph.Node> nodes, int start, int end, int lock) {
        var words = code.units();
        int handler = end + 2;
        if (!code.handlers().isEmpty()) {
            int exception = Short.toUnsignedInt(words[handler]) >>> 8;
            require((words[handler] & 255) == 0xd && exception != lock && words[handler + 1] == words[end]
                    && words[handler + 2] == (short) (exception << 8 | 0x27));
            for (var h : code.handlers()) {
                require(h.type() == null && h.target() == handler && h.start() >= start && h.end() <= handler + 2);
            }
        }
        int next = start;
        for (var node : nodes) {
            int pc = node.pc();
            if (pc < start || pc >= end) {
                continue;
            }
            int op = words[pc] & 255;
            next = pc + node.width();
            require(op != 0x1d && op != 0x1e && op != 0xd && DexEffects.of(op) != DexEffects.CONTROL
                    && node.next().equals(List.of(next)));
            require(!DexExceptionGraph.canThrow(op) || node.handlers().size() == 1);
        }
        require(next == end);
    }

    /** 用原图恢复被折叠的加锁, 解锁, 异常尾及保护区间, 保留业务指令的精确行号. */
    record SynchronizedBody(DexMethodAnalysis analysis, DexMethodAnalysis original, int start, int end) {
        // 外壳定位到方法头, 正常返回定位到原 monitor-exit 之后.
        DexFrontend.Preview restore(DexFrontend.Preview preview) {
            var indexes = new HashMap<Integer, Integer>();
            var lines = new HashMap<Integer, Integer>();
            var structural = new HashSet<Integer>();
            for (var node : original.graph().nodes()) {
                int pc = node.pc();
                indexes.put(pc, indexes.size());
                if (pc < start || pc == end || pc > end + 1) {
                    lines.put(pc, 1);
                    structural.add(pc);
                } else {
                    int inner = pc == end + 1 ? end - start : pc - start;
                    require(preview.lines().containsKey(inner));
                    lines.put(pc, preview.lines().get(inner));
                    if (preview.structural().contains(inner)) {
                        structural.add(pc);
                    }
                }
            }
            var protections = original.code.handlers().stream().map(h -> new DexFrontend.Protection(
                    indexes.get(h.start()), indexes.get(h.end()), indexes.get(h.target()), h.type())).toList();
            return new DexFrontend.Preview(preview.source(), lines, structural, protections);
        }
    }
}
