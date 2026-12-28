package com.bingbaihanji.bdec.dex;

import com.bingbaihanji.bdec.ir.ConstantValue;
import com.bingbaihanji.bdec.ir.Variable;
import com.bingbaihanji.bdec.type.JavaType;

import java.lang.constant.MethodTypeDesc;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_STATIC;

/** 异常方法的单字寄存器约束. 分配成功只产生未初始化版本, 构造成功才发布引用. */
final class DexProtectedValues {
    // 非单一来源的整数合流, 不能再穿透到形参.
    private static final int PHI = Integer.MAX_VALUE;
    // 当前方法和按代码单元寻址的只读副本.
    private final DexCode code;
    private final short[] words;
    private final String owner;
    // 正常和异常到达定义共用同一份查询结果.
    private final DexExceptionSsa ssa;
    private final Map<Integer, Value> definitions = new HashMap<>();
    private final Map<Integer, DexConstructorPairs.Pair> constructors = new HashMap<>();
    private final Map<Integer, Call> calls = new HashMap<>();
    // 实际需要读取可变整数槽的位置, 用于校验 catch 的确定赋值和构造前复制.
    private final Map<Integer, BitSet> mutableReads = new HashMap<>();
    // 只有真实 PHI 同时包含入口版本时才需要把原参数写入可变槽.
    private final BitSet initialCopies = new BitSet();
    // 与普通 CFG 共用整数解码和 AST 运算符.
    private final Map<Integer, DexRegisterIr.Step> expressions = new HashMap<>();

    /** origin 标记原始输入或定义 pc, 纯复制不生成新的值身份. */
    private record Value(String type, int origin, boolean bit) {}

    /** 接收者不计入参数. 布尔参数已经过全部到达定义的 0/1 校验. */
    record Call(DexCode.Method method, String receiver, List<String> arguments, boolean constructor) {}

    // 仅接受前向普通边. 遇到无法在使用前证明类型的反向异常依赖也拒绝发布.
    DexProtectedValues(DexCode code, DexExceptionGraph graph, String owner) {
        // 受保护路径按操作数查询 PHI, 单独限制名称展开和寄存器矩阵开销.
        require(graph.nodes().size() <= 256 && code.registers() <= 64 && code.outputs() <= 64);
        this.code = code;
        this.words = code.units();
        this.owner = owner;
        for (var pair : DexConstructorPairs.read(code, graph)) {
            constructors.put(pair.init(), pair);
        }
        var writes = new HashMap<Integer, Integer>();
        for (var node : graph.nodes()) {
            int pc = node.pc();
            require(node.next().stream().allMatch(next -> next > pc));
            if (DexIntDecoder.width(words[pc] & 255) > 0) {
                // 先解码操作数槽位, SSA 建立后才读取和校验实际定义.
                var slots = new Variable[code.registers()];
                java.util.Arrays.setAll(slots, i -> new Variable(i, 0, JavaType.INT, false, i));
                var step = DexIntDecoder.decode(words, pc, pc, 0, slots);
                require(step != null);
                expressions.put(pc, step);
            }
            int dest = destination(pc);
            if (dest >= 0) {
                writes.put(pc, dest);
            }
        }
        ssa = DexExceptionSsa.analyze(graph, code.registers(), code.inputs(), writes);
        for (var node : graph.nodes()) {
            verify(node.pc());
        }
    }

    // 读写槽独立, move-result 的定义点不是前一条调用.
    int destination(int pc) {
        if (expressions.containsKey(pc)) {
            return ((Variable) expressions.get(pc).instruction().resultValue()).slot();
        }
        int a = Short.toUnsignedInt(words[pc]) >>> 8;
        return switch (words[pc] & 255) {
            case 7 -> a & 15;
            case 8, 0x0a, 0x0d, 0x22 -> a;
            case 9 -> Short.toUnsignedInt(words[pc + 1]);
            default -> constructors.containsKey(pc) ? constructors.get(pc).register() : -1;
        };
    }

    // move 和 move-object 的三种编码共享寄存器布局.
    int source(int pc) {
        return switch (words[pc] & 255) {
            case 1, 7 -> Short.toUnsignedInt(words[pc]) >>> 12;
            case 2, 8 -> Short.toUnsignedInt(words[pc + 1]);
            case 3, 9 -> Short.toUnsignedInt(words[pc + 2]);
            default -> throw new IllegalArgumentException();
        };
    }

    // 初始化后的单一引用和异常对象按定义命名, 不与同槽整数共用变量.
    String reference(int pc, int slot) {
        var value = read(pc, slot);
        require(!value.type.equals("I"));
        return value.origin < 0 ? "this" : (value.type.equals("exception") ? "caught" : "object") + value.origin;
    }

    // 纯复制的形参可直接复用. 其余整数使用独立的物理槽变量保存 PHI.
    String integer(int pc, int slot) {
        var value = read(pc, slot);
        require(value.type.equals("I"));
        if (value.origin < 0) {
            return "p" + (-1 - value.origin - firstParameter());
        }
        mutableReads.computeIfAbsent(pc, ignored -> new BitSet()).set(slot);
        if (value.origin == PHI && slot >= firstParameter() && ssa.sources(pc, slot).contains(-1 - slot)) {
            initialCopies.set(slot);
        }
        return "v" + slot;
    }

    // 仅消除没有任何可变读者的整数复制, 不消除运算或可能抛错的语句.
    boolean unusedCopy(int pc) {
        int op = words[pc] & 255;
        return op >= 1 && op <= 3 && DexEffects.of(op).discardable()
                && mutableReads.values().stream().noneMatch(reads -> reads.get(destination(pc)));
    }

    // 入口定义参与 PHI 时需要保留该参数的初始副本.
    boolean needsInput(int slot) {
        return initialCopies.get(slot);
    }

    // 被折叠的复制不能改变异常臂仍会读取的可变槽.
    boolean readsOnly(int pc, BitSet available) {
        var reads = mutableReads.get(pc);
        if (reads == null) {
            return true;
        }
        var missing = (BitSet) reads.clone();
        missing.andNot(available);
        return missing.isEmpty();
    }

    // 本方法第一个显式参数的位置.
    int firstParameter() {
        return code.registers() - code.inputs() + ((code.accessFlags() & ACC_STATIC) == 0 ? 1 : 0);
    }

    // 仅为实际整数写声明变量.
    boolean writesInt(int pc) {
        var value = definitions.get(pc);
        return value != null && value.type.equals("I");
    }

    // 查询已完成分派和参数校验的调用.
    Call call(int pc) {
        return calls.get(pc);
    }

    // 构造调用与原分配指令的配对.
    DexConstructorPairs.Pair pair(int pc) {
        return constructors.get(pc);
    }

    // 未构造引用不能参与任何普通读. 不推测引用公共父类型或把异常对象视为任意接收者.
    private Value read(int pc, int slot) {
        Value merged = null;
        for (int def : ssa.sources(pc, slot)) {
            Value value = def < 0 ? new Value(slot < firstParameter() ? "L" + owner + ";" : "I", def, false)
                    : definitions.get(def);
            require(value != null && !value.type.equals("uninitialized"));
            if (merged == null || merged.equals(value)) {
                merged = value;
            } else {
                require(merged.type.equals("I") && value.type.equals("I"));
                merged = new Value("I", PHI, merged.bit && value.bit);
            }
        }
        require(merged != null);
        return merged;
    }

    // 白名单以外的操作即使建图成功也不能生成代码.
    private void verify(int pc) {
        int op = words[pc] & 255;
        int a = Short.toUnsignedInt(words[pc]) >>> 8;
        if (DexInvokeDecoder.width(op) != 0) {
            calls.put(pc, invoke(pc, op, a));
            if (constructors.containsKey(pc)) {
                definitions.put(pc, new Value("L" + constructors.get(pc).owner() + ";", pc, false));
            }
        } else if (DexCondition.supports(op)) {
            var branch = DexCondition.read(words, pc, code.registers()).orElseThrow(IllegalArgumentException::new);
            integer(pc, branch.left());
            if (branch.right() >= 0) {
                integer(pc, branch.right());
            }
        } else if (DexIntDecoder.width(op) > 0) {
            verifyInt(pc, op);
        } else {
            switch (op) {
                case 0, 0x28, 0x29, 0x2a -> { /* 无数据依赖. */ }
                case 7, 8, 9 -> {
                    reference(pc, source(pc));
                    definitions.put(pc, read(pc, source(pc)));
                }
                case 0x0a -> {
                    require(calls.containsKey(pc - 3) && calls.get(pc - 3).method.descriptor().endsWith(")I"));
                    definitions.put(pc, new Value("I", pc, false));
                }
                case 0x0d -> definitions.put(pc, new Value("exception", pc, false));
                case 0x0f -> integer(pc, a);
                case 0x1d, 0x1e -> require(!read(pc, a).type.equals("exception") && !read(pc, a).type.equals("I"));
                case 0x22 -> definitions.put(pc, new Value("uninitialized", pc, false));
                case 0x27 -> require(read(pc, a).type.equals("exception"));
                default -> throw new IllegalArgumentException();
            }
        }
    }

    // 仅常量和已证明的复制链可以满足 boolean 参数约束.
    private void verifyInt(int pc, int op) {
        var operands = expressions.get(pc).instruction().operands();
        for (var operand : operands) {
            if (operand instanceof Variable variable) {
                variable.setName(integer(pc, variable.slot()));
            }
        }
        if (op <= 3) {
            definitions.put(pc, read(pc, source(pc)));
        } else {
            boolean bit = operands.size() == 1 && operands.getFirst() instanceof ConstantValue constant
                    && (Integer.valueOf(0).equals(constant.value()) || Integer.valueOf(1).equals(constant.value()));
            definitions.put(pc, new Value("I", pc, bit));
        }
    }

    // 已验证的整数表达式, 供结构化输出直接复用.
    DexRegisterIr.Step expression(int pc) {
        return expressions.get(pc);
    }

    // 只处理单字参数以及 int/void 返回值. receiver 和实参全部取调用前版本.
    private Call invoke(int pc, int op, int a) {
        var method = code.methods().get(Short.toUnsignedInt(words[pc + 1]));
        boolean constructor = constructors.containsKey(pc);
        require(method != null && method.owner().indexOf('$') < 0);
        boolean isStatic = op == 0x71 || op == 0x77;
        require(constructor || DexInvokeDecoder.validTarget(method, owner, isStatic, op == 0x70 || op == 0x76));
        var proto = MethodTypeDesc.ofDescriptor(method.descriptor());
        require(method.descriptor().endsWith(")V") || method.descriptor().endsWith(")I"));
        boolean suppressed = method.owner().equals("java/lang/Throwable") && method.name().equals("addSuppressed")
                && method.descriptor().equals("(Ljava/lang/Throwable;)V") && (op == 0x6e || op == 0x74);
        boolean range = op >= 0x74;
        int count = range ? a : a >>> 4;
        require(count == proto.parameterCount() + (isStatic ? 0 : 1));
        int encoded = Short.toUnsignedInt(words[pc + 2]) | (range ? 0 : (a & 15) << 16);
        String receiver = method.owner().replace('/', '.');
        var args = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            int slot = DexInvokeDecoder.registerAt(range, encoded, i);
            if (i == 0 && !isStatic) {
                if (constructor) {
                    var pair = constructors.get(pc);
                    require(ssa.sources(pc, slot).equals(java.util.Set.of(pair.allocation())));
                } else {
                    require(read(pc, slot).type.equals(suppressed ? "exception" : "L" + method.owner() + ";"));
                    receiver = reference(pc, slot);
                }
                continue;
            }
            String type = proto.parameterType(isStatic ? i : i - 1).descriptorString();
            var value = read(pc, slot);
            if (suppressed) {
                require(value.type.equals("exception"));
                args.add(reference(pc, slot));
            } else if (type.equals("Z")) {
                require(value.bit);
                args.add(integer(pc, slot) + " != 0");
            } else {
                require(type.equals(value.type));
                args.add(type.equals("I") ? integer(pc, slot) : reference(pc, slot));
            }
        }
        return new Call(method, receiver, List.copyOf(args), constructor);
    }

    // 类型缺失或合流冲突统一回退整个方法.
    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalArgumentException();
        }
    }
}
