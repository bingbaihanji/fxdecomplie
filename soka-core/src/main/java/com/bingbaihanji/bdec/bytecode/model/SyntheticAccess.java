package com.bingbaihanji.bdec.bytecode.model;

import com.bingbaihanji.bdec.bytecode.model.constantpool.ConstantPoolEntry;
import com.bingbaihanji.bdec.bytecode.opcode.Opcode;
import com.bingbaihanji.bdec.bytecode.parser.ConstantPoolParser;
import com.bingbaihanji.bdec.type.TypeKind;

/** D8 拆除 nestmate 后的直通访问桥. 以实际转发指令为准, 不从混淆后的名字猜目标. */
public final class SyntheticAccess {
    // 仅提供无状态匹配.
    private SyntheticAccess() {
        throw new AssertionError();
    }

    // 限制跨类查询, 普通方法调用不读取依赖.
    public static boolean candidate(String name, String descriptor) {
        return name != null && descriptor != null && (name.startsWith("-$$Nest$")
                || "<init>".equals(name) && descriptor.endsWith("-IA;)V"));
    }

    // 必须按原顺序读取全部有效参数, 中间没有计算, 分支或异常处理.
    public static Instruction target(ClassFileModel owner, MethodModel method) {
        boolean outline = owner.internalName().contains("$$ExternalSyntheticApiModelOutline")
                && (method.accessFlags() & AccessFlags.ACC_SYNTHETIC) != 0;
        if (!outline && (!candidate(method.name(), method.descriptor())
                || (method.accessFlags() & AccessFlags.ACC_SYNTHETIC) == 0)
                || !method.exceptionHandlers().isEmpty() || method.instructions() == null) {
            return null;
        }
        boolean constructor = "<init>".equals(method.name());
        if (constructor == ((method.accessFlags() & AccessFlags.ACC_STATIC) != 0)) {
            return null;
        }
        var code = method.instructions();
        var params = method.parameterTypes();
        if (code.size() != params.length + 2 || !code.getLast().mnemonic().endsWith("return")) {
            return null;
        }
        int slot = 0;
        for (int i = 0; i < params.length; i++) {
            var load = code.get(i);
            if (!load.mnemonic().matches("[ailfd]load(_[0-3])?") || load.varIndex() != slot) {
                return null;
            }
            TypeKind kind = constructor && i == 0 ? TypeKind.CLASS : params[constructor ? i - 1 : i].kind();
            slot += kind == TypeKind.LONG || kind == TypeKind.DOUBLE ? 2 : 1;
        }
        var target = code.get(params.length);
        if (target.rawOperands().isEmpty()) {
            return null;
        }
        var cp = owner.constantPool();
        int index = target.rawOperands().getFirst();
        if (index <= 0 || index >= cp.length) {
            return null;
        }
        var op = Opcode.byCode(target.opcode());
        if (cp[index] instanceof ConstantPoolEntry.CpFieldRef f && !constructor
                && owner.internalName().equals(ConstantPoolParser.className(cp, f.classIndex()))) {
            return switch (op) {
                case GETFIELD -> params.length == 1 ? target : null;
                case PUTFIELD -> params.length == 2 ? target : null;
                default -> null;
            };
        }
        if (!(cp[index] instanceof ConstantPoolEntry.CpMethodRef m)
                || !outline && !owner.internalName().equals(ConstantPoolParser.className(cp, m.classIndex()))
                || !(cp[m.nameAndTypeIndex()] instanceof ConstantPoolEntry.CpNameAndType nat)) {
            return null;
        }
        String name = ConstantPoolParser.utf8(cp, nat.nameIndex());
        String desc = ConstantPoolParser.utf8(cp, nat.descriptorIndex());
        String expected = method.descriptor();
        String targetOwner = ConstantPoolParser.className(cp, m.classIndex());
        if (outline && (targetOwner.contains("$$ExternalSyntheticApiModelOutline") || op != Opcode.INVOKEVIRTUAL)) {
            return null;
        }
        if (constructor) {
            if (op != Opcode.INVOKESPECIAL || !"<init>".equals(name) || params.length == 0) {
                return null;
            }
            expected = expected.substring(0, expected.lastIndexOf(')') - params[params.length - 1].descriptor().length())
                    + ")V";
        } else if (op == Opcode.INVOKESPECIAL || op == Opcode.INVOKEVIRTUAL) {
            if (params.length == 0 || !targetOwner.equals(params[0].internalName())) {
                return null;
            }
            expected = "(" + expected.substring(1 + params[0].descriptor().length());
        } else if (op != Opcode.INVOKESTATIC) {
            return null;
        }
        return expected.equals(desc) && !candidate(name, desc) ? target : null;
    }
}
