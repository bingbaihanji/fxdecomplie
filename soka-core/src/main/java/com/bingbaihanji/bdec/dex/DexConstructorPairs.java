package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PRIVATE;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PROTECTED;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PUBLIC;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_SYNTHETIC;
import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_VARARGS;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/** 在逐指令异常图上验证 new-instance 到构造调用之间的未初始化引用. */
final class DexConstructorPairs {
    // 声明至多指定一种可见性.
    private static final int VISIBILITY = ACC_PUBLIC | ACC_PRIVATE | ACC_PROTECTED;

    // 禁止实例化.
    private DexConstructorPairs() {
        throw new AssertionError();
    }

    /** 分配和初始化均使用代码单元地址, owner 为分配类型的内部名. */
    record Pair(int allocation, int init, int register, String owner) {}

    // 仅定位 this 或 super. 静态调用必须紧跟结果, 完整原型和求值顺序由发射层证明.
    static int firstCall(short[] words) {
        int pc = words.length > 0 && (words[0] & 255) == 0x5b ? 2 : 0;
        while (pc < words.length) {
            int op = words[pc] & 255;
            if (op >= 1 && op <= 9) {
                pc += (op - 1) % 3 + 1;
            } else if (op >= 0x12 && op <= 0x19) {
                pc += op >= 0x16 ? DexWideDecoder.width(op) : DexIntDecoder.width(op);
            } else if (op >= 0x60 && op <= 0x66) {
                pc += 2;
            } else if ((op == 0x71 || op == 0x77) && pc <= words.length - 4) {
                int result = words[pc + 3] & 255;
                if (result < 0x0a || result > 0x0c) {
                    return -1;
                }
                pc += 4;
            } else {
                return (op == 0x70 || op == 0x76) && pc <= words.length - 3 ? pc : -1;
            }
        }
        return -1;
    }

    // 35c 未使用的寄存器位必须清零, 不能在原型之外隐藏额外输入.
    static void checkPadding(short[] words, int pc) {
        if ((words[pc] & 255) < 0x74) {
            int packed = Short.toUnsignedInt(words[pc + 2]) | (words[pc] & 0xf00) << 8;
            require((packed >>> ((Short.toUnsignedInt(words[pc]) >>> 12) * 4)) == 0);
        }
    }

    /** 顺序检查所有指令, 包括不可达的分配和孤立的构造调用. */
    static List<Pair> read(DexCode code, DexExceptionGraph graph) {
        require(code != null && graph != null);
        short[] words = code.units();
        var entries = alternateEntries(code, graph, words.length);
        var pairs = new ArrayList<Pair>();
        int allocation = -1;
        int register = -1;
        for (var node : graph.nodes()) {
            int pc = node.pc();
            int word = Short.toUnsignedInt(words[pc]);
            int op = word & 255;
            if (allocation >= 0) {
                // 分配本身可作为入口, 后续各指令直到调用都只能由前一条顺序进入.
                require(!entries.get(pc));
                if (op == 0x70 || op == 0x76) {
                    var method = methodAt(code, words, pc);
                    String owner = code.types().get(Short.toUnsignedInt(words[allocation + 1]));
                    require(DexTypes.validOwner(owner) && owner.equals(method.owner()));
                    checkInit(method, words, pc, register);
                    pairs.add(new Pair(allocation, pc, register, owner));
                    allocation = -1;
                } else {
                    // 延后构造表达式不能越过可观察操作或其他抛出点.
                    require(DexEffects.of(op).discardable());
                    checkMoveOrNop(words, pc, register);
                }
            } else if (DexEffects.of(op) == DexEffects.NEW_INSTANCE) {
                allocation = pc;
                register = word >>> 8;
            } else if (DexEffects.of(op).invocation()) {
                // 包括 invoke-super 在内的所有分派都不能绕过构造配对.
                var method = methodAt(code, words, pc);
                require(!"<init>".equals(method.name()));
                require(method.accessFlags() == -1 || (method.accessFlags() & DexMemberFlags.ACC_CONSTRUCTOR) == 0);
            }
        }
        require(allocation < 0);
        return List.copyOf(pairs);
    }

    // 先收集全部非顺序入口, 包括后方回跳和未实际触发的处理器入口. 不比较两端的异常分派.
    static BitSet alternateEntries(DexCode code, DexExceptionGraph graph, int length) {
        var entries = new BitSet(length);
        int end = 0;
        for (var node : graph.nodes()) {
            require(node.pc() == end && node.width() > 0 && node.width() <= length - end);
            end += node.width();
            for (int target : node.next()) {
                require(target >= 0 && target < length);
                if (target != end) {
                    entries.set(target);
                }
            }
        }
        require(end == length && end > 0);
        for (var handler : code.handlers()) {
            require(handler.target() >= 0 && handler.target() < length);
            entries.set(handler.target());
        }
        return entries;
    }

    // 无法解析的调用也可能是构造器, 不允许跳过.
    private static DexCode.Method methodAt(DexCode code, short[] words, int pc) {
        require(pc <= words.length - 3);
        var method = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
        require(method != null && method.name() != null);
        return method;
    }

    // 元数据解析和调用点共用本类构造器声明约束.
    static boolean validFlags(int flags) {
        return (flags & DexMemberFlags.ACC_CONSTRUCTOR) != 0 && Integer.bitCount(flags & VISIBILITY) <= 1
                && (flags & ~(VISIBILITY | DexMemberFlags.ACC_CONSTRUCTOR | ACC_VARARGS | ACC_SYNTHETIC)) == 0;
    }

    // 图已校验寄存器边界和出参空间, 此处按实际字数匹配仅包含 int 的构造原型.
    private static void checkInit(DexCode.Method method, short[] words, int pc, int register) {
        require("<init>".equals(method.name()));
        int flags = method.accessFlags();
        if (flags != -1) {
            // 外部引用没有声明标志, 已解析的声明则必须是合法的实例构造器.
            require(validFlags(flags));
        }
        boolean range = (words[pc] & 255) == 0x76;
        int a = Short.toUnsignedInt(words[pc]) >>> 8;
        int count = range ? a : a >>> 4;
        require(count > 0 && ("(" + "I".repeat(count - 1) + ")V").equals(method.descriptor()));
        int encoded = Short.toUnsignedInt(words[pc + 2]) | (range ? 0 : (a & 15) << 16);
        require(DexInvokeDecoder.registerAt(range, encoded, 0) == register);
        for (int i = 1; i < count; i++) {
            require(DexInvokeDecoder.registerAt(range, encoded, i) != register);
        }
        // 构造调用没有返回值, 不得绑定任何 move-result 变体.
        if (pc + 3 < words.length) {
            int next = words[pc + 3] & 255;
            require(next < 0x0a || next > 0x0c);
        }
    }

    // 仅放行 nop 和不读写分配槽的单字整数复制, 不放行对象复制或宽值复制.
    private static void checkMoveOrNop(short[] words, int pc, int register) {
        int word = Short.toUnsignedInt(words[pc]);
        if (word == 0) {
            return;
        }
        int op = word & 255;
        require(op >= 1 && op <= 3 && op <= words.length - pc);
        int dest = op == 1 ? (word >>> 8) & 15 : op == 2 ? word >>> 8 : Short.toUnsignedInt(words[pc + 1]);
        int source = op == 1 ? word >>> 12 : Short.toUnsignedInt(words[pc + op - 1]);
        require(dest != register && source != register);
    }
}
