package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.reflect.Modifier;

/** 为普通顶级类的一跳 this(...) 委托证明目标原型和实例 final 初始化. */
final class DexConstructorDelegation {
    // 只接受直接继承 Object 的终点, 不沿委托链递归解码.
    private static final String OBJECT = "java/lang/Object";

    // 禁止实例化.
    private DexConstructorDelegation() {
        throw new AssertionError();
    }

    // 接收者身份和参数槽由调用点校验, 此处只核准唯一声明和终点方法体.
    static void verify(DexWorkspace workspace, String owner, String caller, DexCode code, DexCode.Method target) {
        require(!owner.contains("$") && !OBJECT.equals(owner));
        require(target.owner().equals(owner) && target.name().equals("<init>"));
        String key = target.name() + target.descriptor();
        require(!caller.equals(key) && !DexConstructorBridge.hasMarker(key));
        var definition = workspace.definition(owner).orElseThrow(IllegalArgumentException::new);
        // layout 已拒绝重复的擦除原型. 使用同一份字段表和声明表读取终点.
        var layout = definition.layout();
        require(OBJECT.equals(layout.parent()) && !Modifier.isAbstract(layout.flags())
                && layout.header().member() == null && layout.header().signature().isEmpty());
        var from = constructor(layout, caller, code.accessFlags());
        var to = constructor(layout, key, target.accessFlags());
        require(from.offset() != to.offset());
        var body = layout.reader().apply(to);
        require(body.fields().equals(code.fields()) && body.exceptions().isEmpty() && body.signature().isEmpty());

        // 在进入发射器前截断自环和所有中间委托, 终点仍须通过原有的逐指令和 final 校验.
        short[] words = body.units();
        int pc = DexConstructorPairs.firstCall(words);
        require(pc >= 0);
        var parent = body.methods().get(Short.toUnsignedInt(words[pc + 1]));
        require(parent != null && OBJECT.equals(parent.owner()) && parent.name().equals("<init>")
                && parent.descriptor().equals("()V"));
        require(DexFrontend.decodeMethod(body, owner, key, workspace).isPresent());
    }

    // 构造器按完整描述符匹配, 不将合成桥接或可变参数当作普通重载.
    private static DexClassLayout.Method constructor(DexClassLayout layout, String key, int flags) {
        int visibility = Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE;
        require(DexConstructorPairs.validFlags(flags) && (flags & ~visibility) == DexCodeReader.ACC_CONSTRUCTOR);
        return layout.methods().stream().filter(m -> m.key().equals(key) && m.flags() == flags && m.offset() > 0)
                .findFirst().orElseThrow(IllegalArgumentException::new);
    }
}
