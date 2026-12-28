package com.bingbaihanji.bdec.dex;

import java.util.ArrayList;
import java.util.List;

import static com.bingbaihanji.bdec.dex.DexProtectedPlan.require;

/** D8 直线资源获取与逆序释放. 不假定类实现 AutoCloseable, 保留显式异常抑制协议. */
record DexResourceStack(List<Layer> layers, int body, int result, int ret) {
    /** 资源按构造顺序排列, 每层持有独立的主异常与关闭异常. */
    record Layer(int init, int close, int primary, int failedClose, int jump, int secondary, int suppress, int rethrow) {}

    // 每层为分配和初始化, 正常 close 及六条异常处理指令. 其余为一次取值和返回.
    static DexResourceStack read(DexProtectedPlan plan, DexExceptionGraph graph) {
        var pcs = graph.nodes().stream().map(DexExceptionGraph.Node::pc).toList();
        int count = (pcs.size() - 3) / 9;
        require(count > 0 && count <= 16 && pcs.size() == 9 * count + 3);
        int body = pcs.get(2 * count);
        int result = pcs.get(2 * count + 1);
        int ret = pcs.get(3 * count + 2);
        require(plan.values.call(body) != null && plan.op(result) == 0x0a && plan.op(ret) == 0x0f);
        var layers = new ArrayList<Layer>();
        int outer = -1;
        for (int i = 0; i < count; i++) {
            int allocation = pcs.get(2 * i);
            int init = pcs.get(2 * i + 1);
            int close = pcs.get(3 * count + 1 - i);
            int start = 3 * count + 3 + 6 * (count - 1 - i);
            var layer = new Layer(init, close, pcs.get(start), pcs.get(start + 1), pcs.get(start + 2),
                    pcs.get(start + 3), pcs.get(start + 4), pcs.get(start + 5));
            require(plan.op(allocation) == 0x22 && plan.values.pair(init) != null);
            // 本层构造失败只关闭已成功构造的外层资源.
            dispatch(plan, allocation, outer);
            dispatch(plan, init, outer);
            dispatch(plan, close, outer);
            verifyArm(plan, layer, outer);
            layers.add(layer);
            outer = layer.primary;
        }
        dispatch(plan, body, outer);
        return new DexResourceStack(List.copyOf(layers), body, result, ret);
    }

    // close 成功直接重抛主异常, 失败调用 primary.addSuppressed(secondary) 后仍重抛主异常.
    private static void verifyArm(DexProtectedPlan plan, Layer layer, int outer) {
        var values = plan.values;
        var close = values.call(layer.close);
        require(close != null && close.method().name().equals("close") && close.method().descriptor().equals("()V"));
        require(close.receiver().equals("object" + layer.init) && close.equals(values.call(layer.failedClose)));
        require(plan.op(layer.close) == 0x6e && plan.op(layer.failedClose) == 0x6e);
        require(plan.op(layer.primary) == 0x0d && plan.op(layer.secondary) == 0x0d);
        require(plan.op(layer.jump) >= 0x28 && plan.op(layer.jump) <= 0x2a);
        require(plan.nodes.get(layer.jump).next().equals(List.of(layer.rethrow)));
        var suppress = values.call(layer.suppress);
        require(suppress != null && suppress.method().name().equals("addSuppressed"));
        require(suppress.receiver().equals("caught" + layer.primary));
        require(suppress.arguments().equals(List.of("caught" + layer.secondary)));
        require(plan.op(layer.rethrow) == 0x27 && values.reference(layer.rethrow,
                Short.toUnsignedInt(plan.words[layer.rethrow]) >>> 8).equals(suppress.receiver()));
        dispatch(plan, layer.failedClose, layer.secondary);
        dispatch(plan, layer.suppress, outer);
        dispatch(plan, layer.rethrow, outer);
    }

    private static void dispatch(DexProtectedPlan plan, int pc, int target) {
        var handlers = plan.nodes.get(pc).handlers();
        require(target < 0 ? handlers.isEmpty() : handlers.size() == 1 && handlers.getFirst().target() == target);
    }
}
