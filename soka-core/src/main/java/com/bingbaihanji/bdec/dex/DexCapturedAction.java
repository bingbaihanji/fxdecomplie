package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.bytecode.model.AccessFlags.ACC_PUBLIC;
import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** 证明匿名 Runnable 只在唯一捕获对象上顺序执行已核准的无返回值调用. */
final class DexCapturedAction {
    // 父构造器必须是外部 Object 的无参构造器.
    private static final DexCode.Method OBJECT_INIT = new DexCode.Method("java/lang/Object", "<init>", "()V", -1);

    // 禁止实例化.
    private DexCapturedAction() {
        throw new AssertionError();
    }

    /** 没有接口声明证据时, 仅接受原有的虚调用. */
    static String render(String owner, DexCode init, DexCode run, int fieldIndex,
                         String capturedDescriptor, String capturedExpression) {
        return render(owner, init, run, fieldIndex, capturedDescriptor, capturedExpression, 0x6e);
    }

    /** 调用方须按捕获类型的声明核准所有方法和分派种类, 不得从指令反推接口身份. */
    static String render(String owner, DexCode init, DexCode run, int fieldIndex,
                         String capturedDescriptor, String capturedExpression, int kind) {
        require(kind == 0x6e || kind == 0x72);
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

            // 只折叠紧邻字段读取的单次 move-object, 不沿用上次调用的别名或覆盖 this.
            if ((words[pc] & 255) == 0x07) {
                require(end - pc >= 4);
                int move = Short.toUnsignedInt(words[pc++]);
                int copy = (move >>> 8) & 15;
                require(move >>> 12 == receiver && copy < self && copy != receiver);
                receiver = copy;
            }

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
            int count = hasString ? 2 : 1;
            require(run.outputs() >= count);
            int range = kind == 0x72 ? 0x78 : 0x74;
            if (words[pc] == ((count << 8) | range)) {
                require(words[pc + 2] == receiver && (!hasString || stringSlot == receiver + 1));
            } else {
                require(words[pc] == ((count << 12) | kind));
                require(words[pc + 2] == (receiver | (stringSlot << 4)));
            }
            var method = run.methods().get(Short.toUnsignedInt(words[pc + 1]));
            require(DexInvokeDecoder.validTarget(method, owner, false, false) && target.equals(method.owner()));
            // 捕获接口必非匿名类自身. 带本地声明标志的引用会跳过工作区的外部成员校验.
            require(kind != 0x72 || method.accessFlags() == -1);
            require(method.descriptor().equals(hasString ? "(Ljava/lang/String;)V" : "()V"));
            source.append(capturedExpression).append('.').append(method.name()).append('(').append(argument).append("); ");
            require(source.length() < 65536);
            pc += 3;
        }
        return source.append("} }").toString();
    }

    // 回调仍走完整方法验证. 允许分配具名对象, 禁止在回调中递归展开匿名类.
    static String renderOuter(String owner, DexCode run, DexWorkspace workspace) {
        var words = run.units();
        require(run.signature().isEmpty());
        for (var node : DexExceptionGraph.read(run).nodes()) {
            if ((words[node.pc()] & 255) == 0x22) {
                String target = run.types().get(Short.toUnsignedInt(words[node.pc() + 1]));
                require(target != null && workspace.allocationType(target, owner).equals("L" + target + ";"));
            }
        }
        var body = DexFrontend.decodeMethod(run, owner, "run()V", workspace).orElseThrow(IllegalArgumentException::new);
        return "new java.lang.Runnable() {\n" + body.source().indent(8) + "    }";
    }

    // 构造器只允许 iput-object p1, p0, field, invoke-direct {p0}, Object.<init>()V 和 return-void.
    static void verifyConstructor(DexCode init, int fieldIndex) {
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
