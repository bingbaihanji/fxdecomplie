package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PUBLIC;
import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 证明匿名 Runnable 只在唯一捕获对象上顺序执行无返回值的虚调用. */
final class DexCapturedAction {
    // 父构造器必须是外部 Object 的无参构造器.
    private static final DexCode.Method OBJECT_INIT = new DexCode.Method("java/lang/Object", "<init>", "()V", -1);

    // 禁止实例化.
    private DexCapturedAction() {
        throw new AssertionError();
    }

    /** 调用方已核准匿名类和唯一合成字段. 捕获值必须已绑定到可直接引用的局部名, 不能重复求值. */
    static String render(String owner, DexCode init, DexCode run, int fieldIndex,
                         String capturedDescriptor, String capturedExpression) {
        require(DexTypes.validOwner(owner) && DexTypes.validName(capturedExpression));
        require(DexTypes.validType(capturedDescriptor) && capturedDescriptor.startsWith("L"));
        String target = capturedDescriptor.substring(1, capturedDescriptor.length() - 1);
        require(!owner.equals(target));
        verifyConstructor(init, fieldIndex);

        require(run != null && run.accessFlags() == ACC_PUBLIC && run.inputs() == 1 && run.handlers().isEmpty());
        short[] words = run.units();
        int end = words.length - 1;
        require(end > 0 && words.length <= 512 && words[end] == 0x0e);
        int self = run.registers() - 1;
        var source = new StringBuilder("new java.lang.Runnable() { public void run() { ");
        int pc = 0;
        while (pc < end) {
            // 每次调用都必须重新从原始 this 读取同一字段. 局部槽只在本次调用内有效.
            require(end - pc >= 5);
            int read = Short.toUnsignedInt(words[pc]);
            int receiver = (read >>> 8) & 15;
            require((read & 255) == 0x54 && read >>> 12 == self && receiver < self);
            require(Short.toUnsignedInt(words[pc + 1]) == fieldIndex);
            pc += 2;

            // 可选的 const-string 必须定义独立的局部槽, 不得覆盖接收者或 this.
            boolean hasString = (words[pc] & 255) == 0x1a;
            int stringSlot = 0;
            String argument = "";
            if (hasString) {
                require(end - pc >= 5);
                stringSlot = Short.toUnsignedInt(words[pc]) >>> 8;
                require(stringSlot < self && stringSlot != receiver);
                argument = DexTypes.quote(run.strings().get(Short.toUnsignedInt(words[pc + 1])));
                pc += 2;
            }

            // 3rc 只编码起点, 字符串必须紧跟接收者. 35c 则逐位核对显式槽和未用位.
            require(run.outputs() >= (hasString ? 2 : 1));
            if (words[pc] == (hasString ? 0x0274 : 0x0174)) {
                require(words[pc + 2] == receiver && (!hasString || stringSlot == receiver + 1));
            } else {
                require(words[pc] == (hasString ? 0x206e : 0x106e));
                require(words[pc + 2] == (receiver | (stringSlot << 4)));
            }
            var method = run.methods().get(Short.toUnsignedInt(words[pc + 1]));
            require(DexInvokeDecoder.validTarget(method, owner, false, false) && target.equals(method.owner()));
            require(method.descriptor().equals(hasString ? "(Ljava/lang/String;)V" : "()V"));
            source.append(capturedExpression).append('.').append(method.name()).append('(').append(argument).append("); ");
            require(source.length() < 65536);
            pc += 3;
        }
        return source.append("} }").toString();
    }

    // 构造器只允许 iput-object p1, p0, field, invoke-direct {p0}, Object.<init>()V 和 return-void.
    private static void verifyConstructor(DexCode init, int fieldIndex) {
        require(init != null && DexConstructorPairs.validFlags(init.accessFlags()) && init.handlers().isEmpty());
        require(init.inputs() == 2 && init.registers() >= 2 && init.registers() <= 16 && init.outputs() >= 1);
        int self = init.registers() - 2;
        short[] words = init.units();
        require(words.length == 6 && words[5] == 0x0e);
        int store = Short.toUnsignedInt(words[0]);
        require((store & 255) == 0x5b && ((store >>> 8) & 15) == self + 1 && store >>> 12 == self);
        require(Short.toUnsignedInt(words[1]) == fieldIndex);
        require((words[2] == 0x1070 || words[2] == 0x0176) && words[4] == self);
        require(OBJECT_INIT.equals(init.methods().get(Short.toUnsignedInt(words[3]))));
    }
}
