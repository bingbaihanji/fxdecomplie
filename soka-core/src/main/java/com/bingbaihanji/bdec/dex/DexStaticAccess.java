package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 21c 静态字段指令. 源码保留符号所有者, 不能因父类中有同名声明而改变绑定. */
record DexStaticAccess(DexCode.Field field, String qualifier, int slot, boolean store, boolean local) {
    // SSA 和源码共享核准后的声明, 不按寄存器当前值推断字段类型.
    static DexStaticAccess read(DexCode code, short[] words, int pc, String owner, DexWorkspace workspace) {
        int index = Short.toUnsignedInt(words[pc + 1]);
        var field = code.fields().get(index);
        var ref = code.fieldRefs().get(index);
        boolean local = field != null;
        String target = owner;
        if (local) {
            require(ref == null || ref.equals(new DexCode.FieldRef(owner, field.name(), field.descriptor())));
            require(DexTypes.validOwner(owner));
            String root = owner.split("/", 2)[0];
            require(!root.matches("(?:p|value)[0-9]+") && code.fields().values().stream()
                    .noneMatch(f -> f.name().equals(root)));
        } else {
            field = workspace.staticField(ref, owner);
            target = ref.owner();
        }
        int op = words[pc] & 255;
        verifyOpcode(field, op);
        return new DexStaticAccess(field, workspace.type("L" + target + ";", owner),
                Short.toUnsignedInt(words[pc]) >>> 8, op >= 0x67, local);
    }

    // 静态块的写入证据与普通访问使用相同的声明和指令类型检查.
    static void verifyOpcode(DexCode.Field field, int op) {
        require(field.isStatic() && DexTypes.validName(field.name()) && DexTypes.validType(field.descriptor()));
        int offset = switch (field.descriptor().charAt(0)) {
            case 'I', 'F' -> 0;
            case 'J', 'D' -> 1;
            case 'L', '[' -> 2;
            case 'Z' -> 3;
            case 'B' -> 4;
            case 'C' -> 5;
            case 'S' -> 6;
            default -> throw new IllegalArgumentException();
        };
        require(op == 0x60 + offset || op == 0x67 + offset);
    }
}
