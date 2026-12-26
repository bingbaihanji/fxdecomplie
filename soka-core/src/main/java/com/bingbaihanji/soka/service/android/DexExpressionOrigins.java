package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.googlecode.dex2jar.ir.ET;
import com.googlecode.dex2jar.ir.expr.Constant;
import com.googlecode.dex2jar.ir.expr.FieldExpr;
import com.googlecode.dex2jar.ir.expr.InvokeExpr;
import com.googlecode.dex2jar.ir.expr.Local;
import com.googlecode.dex2jar.ir.expr.NewExpr;
import com.googlecode.dex2jar.ir.expr.TypeExpr;
import com.googlecode.dex2jar.ir.expr.Value;
import com.googlecode.dex2jar.ir.stmt.Stmt;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** 交叉核对优化前的 DEX 单赋值操作数和已验证的 JVM 操作数栈, 找回被内联的表达式. */
final class DexExpressionOrigins {
    // 表达式分析失败不影响已验证的语句映射.
    private static final Logger log = LoggerFactory.getLogger(DexExpressionOrigins.class);

    /** 只保留不可变的值或类型, 不依赖优化器会重写的 Local 槽号. */
    private record Definition(int offset, Value.VT kind, Object value) { }

    /** 构造器也按完整描述符区分, 实例调用的第一个输入是接收者. */
    private record Signature(String owner, String name, String descriptor, int opcode) { }

    /** 输入保持 DEX 调用或运算的操作数顺序. */
    private record Site(int offset, Value.VT kind, Value[] inputs) { }

    // 只跟踪单次方法重放. 原始 IR 中每个局部定义有独立的对象身份.
    private final Map<Local, Definition> definitions = new IdentityHashMap<>();
    // 两侧调用均要求完整签名唯一, 不按出现顺序配对.
    private final Map<Signature, Site> calls = new HashMap<>();
    // 以原始方法内的 DEX 偏移区分运算和返回语句.
    private final Map<Integer, Site> consumers = new HashMap<>();
    // 有多个候选的调用不参与补充定位.
    private static final Site AMBIGUOUS = new Site(-1, Value.VT.LOCAL, new Value[0]);

    // 优化前快照操作数. 不穿越 PHI, 不把相同常量值当作相同指令.
    void capture(Stmt stmt, int marker, MethodFlow flow) {
        if (marker <= 0) {
            return;
        }
        var instruction = flow.instructions().get(marker - 1);
        int offset = instruction.dexOffset();
        Value value;
        if (stmt.st == Stmt.ST.ASSIGN && stmt.getOp1() instanceof Local local) {
            value = stmt.getOp2();
            Object literal = switch (value) {
                case Constant constant -> constant.value;
                case TypeExpr type when value.vt == Value.VT.NEW_ARRAY -> type.type;
                case FieldExpr field -> new Signature(field.owner, field.name, field.type, Opcodes.GETFIELD);
                case NewExpr allocation -> allocation.type;
                default -> null;
            };
            if (literal != null) {
                definitions.put(local, new Definition(offset, value.vt, literal));
            }
            if (value.et == ET.E2) {
                consumers.put(offset, new Site(offset, value.vt, new Value[]{value.getOp1(), value.getOp2()}));
            }
        } else if (stmt.st == Stmt.ST.VOID_INVOKE || stmt.st == Stmt.ST.RETURN) {
            value = stmt.getOp();
            if (stmt.st == Stmt.ST.RETURN) {
                consumers.put(offset, new Site(offset, value.vt, new Value[]{value}));
            }
        } else {
            return;
        }
        if (value instanceof InvokeExpr call && instruction.opcode().startsWith("invoke-")) {
            int opcode = switch (call.vt) {
                case INVOKE_STATIC -> Opcodes.INVOKESTATIC;
                case INVOKE_SPECIAL -> Opcodes.INVOKESPECIAL;
                case INVOKE_INTERFACE -> Opcodes.INVOKEINTERFACE;
                case INVOKE_VIRTUAL -> Opcodes.INVOKEVIRTUAL;
                default -> -1;
            };
            if (opcode >= 0) {
                var key = new Signature(call.getOwner(), call.getName(), call.method.getDesc(), opcode);
                calls.merge(key, new Site(offset, call.vt, call.getOps().clone()), (_, _) -> AMBIGUOUS);
            }
        }
    }

    // 在原始 class 上做栈分析. 超预算或缺帧时仅使用已确认的语句位置.
    void addPositions(String owner, MethodNode method, List<Integer> offsets, Map<Integer, Integer> positions) {
        int count = method.instructions.size();
        int stack = DexReplayVerifier.stackLimit(count, method.maxLocals);
        if (stack <= 0 || Thread.currentThread().isInterrupted() || calls.isEmpty() && consumers.isEmpty()) {
            return;
        }
        var addresses = new IdentityHashMap<AbstractInsnNode, Integer>();
        var invocations = new HashMap<Signature, Integer>();
        for (var insn : method.instructions) {
            if (insn.getOpcode() >= 0) {
                addresses.put(insn, offsets.get(addresses.size()));
            }
            if (insn instanceof MethodInsnNode call) {
                invocations.merge(signature(call), 1, Integer::sum);
            }
        }
        int previousStack = method.maxStack;
        try {
            method.maxStack = stack;
            var frames = new Analyzer<>(new StackSources()).analyze(owner, method);
            for (int i = 0; i < count; i++) {
                var insn = method.instructions.get(i);
                if (frames[i] == null || insn.getOpcode() < 0) {
                    continue;
                }
                int address = addresses.get(insn);
                if (insn instanceof MethodInsnNode call) {
                    var key = signature(call);
                    var site = calls.get(key);
                    // 优化器会新建构造调用. 两侧签名都唯一时才允许脱离语句标记配对.
                    if (site != null && site != AMBIGUOUS && invocations.get(key) == 1
                            && site.inputs.length == Type.getArgumentCount(call.desc)
                            + (key.opcode == Opcodes.INVOKESTATIC ? 0 : 1)) {
                        positions.putIfAbsent(address, site.offset);
                        matchInputs(site, frames[i], addresses, positions);
                    }
                } else if (positions.containsKey(address)) {
                    var site = consumers.get(positions.get(address));
                    if (site != null) {
                        matchConsumer(site, method, i, frames, addresses, positions);
                    }
                }
            }
        } catch (AnalyzerException e) {
            log.debug("跳过 JVM 表达式定位: {}.{}{}", owner, method.name, method.desc, e);
        } finally {
            method.maxStack = previousStack;
        }
    }

    // JVM 的类名使用内部名, DEX 的类名使用描述符.
    private static Signature signature(MethodInsnNode call) {
        return new Signature(Type.getObjectType(call.owner).getDescriptor(), call.name, call.desc,
                call.getOpcode());
    }

    // 从 return 或保存计算结果的 store 回溯, 只接收唯一的直接算术生产者.
    private void matchConsumer(Site site, MethodNode method, int index, Frame<SourceValue>[] frames,
                               Map<AbstractInsnNode, Integer> addresses, Map<Integer, Integer> positions) {
        var frame = frames[index];
        int opcode = method.instructions.get(index).getOpcode();
        if (site.inputs.length == 1 && opcode >= Opcodes.IRETURN && opcode <= Opcodes.ARETURN) {
            matchInputs(site, frame, addresses, positions);
        } else if (site.inputs.length == 2 && opcode >= Opcodes.ISTORE && opcode <= Opcodes.DSTORE) {
            var result = frame.getStack(frame.getStackSize() - 1);
            if (result.insns.size() == 1) {
                var operation = result.insns.iterator().next();
                boolean sameOperation = switch (site.kind) {
                    case ADD -> operation.getOpcode() >= Opcodes.IADD && operation.getOpcode() <= Opcodes.DADD;
                    case SUB -> operation.getOpcode() >= Opcodes.ISUB && operation.getOpcode() <= Opcodes.DSUB;
                    case MUL -> operation.getOpcode() >= Opcodes.IMUL && operation.getOpcode() <= Opcodes.DMUL;
                    case IDIV -> operation.getOpcode() == Opcodes.IDIV;
                    case LDIV -> operation.getOpcode() == Opcodes.LDIV;
                    case FDIV -> operation.getOpcode() == Opcodes.FDIV;
                    case DDIV -> operation.getOpcode() == Opcodes.DDIV;
                    case REM -> operation.getOpcode() >= Opcodes.IREM && operation.getOpcode() <= Opcodes.DREM;
                    default -> false;
                };
                if (sameOperation) {
                    matchInputs(site, frames[method.instructions.indexOf(operation)], addresses, positions);
                }
            }
        }
    }

    // JVM 栈与原始 IR 按参数位置一一核对, 即使有多个相同的 null 也不会按值就近猜测.
    private void matchInputs(Site site, Frame<SourceValue> frame, Map<AbstractInsnNode, Integer> addresses,
                             Map<Integer, Integer> positions) {
        int base = frame.getStackSize() - site.inputs.length;
        if (base < 0) {
            return;
        }
        for (int i = 0; i < site.inputs.length; i++) {
            if (!(site.inputs[i] instanceof Local local)) {
                continue;
            }
            var definition = definitions.get(local);
            var sources = frame.getStack(base + i).insns;
            if (definition != null && sources.size() == 1) {
                var producer = sources.iterator().next();
                if (matches(definition, producer)) {
                    positions.putIfAbsent(addresses.get(producer), definition.offset);
                }
            }
        }
    }

    // 除来源链以外还要求对象类型或原始字面量相同. 不穿过加载, 强转或合流点.
    private static boolean matches(Definition definition, AbstractInsnNode insn) {
        int op = insn.getOpcode();
        if (insn instanceof TypeInsnNode type) {
            return (op == Opcodes.NEW && definition.kind == Value.VT.NEW
                    || op == Opcodes.ANEWARRAY && definition.kind == Value.VT.NEW_ARRAY)
                    && Type.getObjectType(type.desc).getDescriptor().equals(definition.value);
        }
        if (insn instanceof FieldInsnNode field && op == Opcodes.GETFIELD) {
            var key = new Signature(Type.getObjectType(field.owner).getDescriptor(), field.name, field.desc, op);
            return key.equals(definition.value);
        }
        if (definition.kind != Value.VT.CONSTANT) {
            return false;
        }
        if (insn instanceof LdcInsnNode ldc) {
            return definition.value.equals(ldc.cst);
        }
        if (op == Opcodes.ACONST_NULL) {
            return Integer.valueOf(0).equals(definition.value) || definition.value == Constant.NULL;
        }
        if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) {
            return definition.value.equals(op - Opcodes.ICONST_0);
        }
        return insn instanceof IntInsnNode number && (op == Opcodes.BIPUSH || op == Opcodes.SIPUSH)
                && definition.value.equals(number.operand);
    }

    /** DUP 复制的是同一个未初始化对象或数组, 构造调用和数组填充均保留分配指令身份. */
    private static final class StackSources extends SourceInterpreter {
        // 使用与重放校验相同的 ASM 版本.
        private StackSources() {
            super(Opcodes.ASM9);
        }

        /** 仅对 DUP 穿透, 普通变量加载仍视为新的来源. */
        @Override
        public SourceValue copyOperation(AbstractInsnNode insn, SourceValue value) {
            return insn.getOpcode() == Opcodes.DUP ? value : super.copyOperation(insn, value);
        }
    }
}
