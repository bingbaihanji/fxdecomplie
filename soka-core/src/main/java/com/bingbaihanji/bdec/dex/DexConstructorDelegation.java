package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

/** 在单次请求内按类验证 this(...) 委托链, 只有完整解码的构造器才能提供实例 final 初始化证明. */
final class DexConstructorDelegation {
    // Object 无参构造器以外的终点必须经工作区证明实际父构造器.
    private static final String OBJECT = "java/lang/Object";
    // 所有跳转共用唯一定义的声明表和读取器.
    private final DexClassAnalysis analysis;
    // 按完整原型定位构造器, 避免逐跳扫描声明表.
    private final Map<String, DexClassLayout.Method> constructors = new HashMap<>();
    // 缺失表示未访问, false 表示正在验证或已拒绝, true 表示整条后缀已通过.
    private final Map<String, Boolean> verified = new HashMap<>();
    // 缓存命中仍须核对调用方和真实方法体的字段表.
    private Map<Integer, DexCode.Field> fields;

    // layout 已拒绝重复的擦除原型, 不接受需要额外绑定的成员类或泛型声明.
    DexConstructorDelegation(DexClassAnalysis analysis) {
        var layout = analysis.layout;
        require((OBJECT.equals(layout.parent()) || DexAndroidParent.supports(layout.parent()))
                && !Modifier.isAbstract(layout.flags())
                && layout.header().member() == null && layout.header().signature().isEmpty());
        this.analysis = analysis;
        for (var method : layout.methods()) {
            if (method.key().startsWith("<init>(")) {
                constructors.put(method.key(), method);
            }
        }
    }

    // 各调用点仍由发射器检查接收者和参数槽, 这里只共享目标方法的证明.
    static void verify(DexWorkspace workspace, String owner, String caller, DexCode code, DexCode.Method target) {
        require(!owner.contains("$") && !OBJECT.equals(owner));
        var chain = workspace.analysis(owner).delegation();
        var from = chain.constructor(caller, code.accessFlags());
        chain.verifyChain(owner, from, target);
        require(code.fields().equals(chain.fields));
    }

    // 先迭代收集未验证的后缀, 再从终点向前解码. 发射中间层时下一跳已命中缓存, 栈深与链长无关.
    private void verifyChain(String owner, DexClassLayout.Method from, DexCode.Method target) {
        var pending = new ArrayDeque<DexClassAnalysis.Body>();
        while (true) {
            require(!Thread.currentThread().isInterrupted());
            require(owner.equals(target.owner()) && "<init>".equals(target.name()));
            String key = target.name() + target.descriptor();
            var to = constructor(key, target.accessFlags());
            require(from.offset() != to.offset());
            // 单条链只有一个后继. 再次遇到待验证节点即为环, 失败前缀也不能被其他入口复用.
            Boolean known = verified.putIfAbsent(key, false);
            if (known != null) {
                require(known);
                break;
            }
            var decoded = analysis.body(to);
            var body = decoded.code;
            require(body.exceptions().isEmpty() && body.signature().isEmpty());
            if (fields == null) {
                fields = body.fields();
            }
            require(fields.equals(body.fields()));
            pending.push(decoded);
            short[] words = body.units();
            int pc = DexConstructorPairs.firstCall(words);
            require(pc >= 0);
            target = body.methods().get(Short.toUnsignedInt(words[pc + 1]));
            require(target != null && "<init>".equals(target.name()));
            if (analysis.layout.parent().equals(target.owner())) {
                // 仅结束收集. 逆序预览仍须核准真实 super 的接收者, 直接父边, 原型和异常.
                require(!OBJECT.equals(target.owner()) || "()V".equals(target.descriptor()));
                break;
            }
            from = to;
        }
        // 终点必须写全 final, 每个中间层也必须通过委托返回后的读写和发布校验.
        for (var step : pending) {
            require(!Thread.currentThread().isInterrupted());
            require(step.preview().isPresent());
            verified.put(step.key, true);
        }
    }

    // 构造器按完整描述符匹配, 不将合成桥接或可变参数当作普通重载.
    private DexClassLayout.Method constructor(String key, int flags) {
        int visibility = Modifier.PUBLIC | Modifier.PROTECTED | Modifier.PRIVATE;
        require(DexConstructorPairs.validFlags(flags) && (flags & ~visibility) == DexMemberFlags.ACC_CONSTRUCTOR);
        var method = constructors.get(key);
        require(method != null && method.flags() == flags && method.offset() > 0
                && !DexConstructorBridge.hasMarker(key));
        return method;
    }
}
