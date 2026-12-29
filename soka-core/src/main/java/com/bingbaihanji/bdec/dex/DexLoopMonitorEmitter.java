package com.bingbaihanji.bdec.dex;

import java.util.Map;
import java.util.function.Consumer;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 发射已核准的同步外壳及其指令定位, 不持有循环布局和递归消费状态. */
record DexLoopMonitorEmitter(short[] words, int registers, DexTypedMethod method, String result, DexLoopOutput output) {
    // 两种外壳均在锁前求值完成后读取锁槽, 进入指令精确定位到 synchronized 行.
    private void open(int enter, int lock, DexTypedRegisters slots) {
        String type = slots.descriptor(lock);
        require(type.startsWith("L") || type.startsWith("["));
        output.mark(enter, false);
        output.open("synchronized (" + slots.read(lock, type) + ") {");
    }

    // 循环在锁内. 异常解锁臂可能含对象复制, 必须按指令宽度定位到闭括号.
    void emitLoop(DexMonitorLoop plan, DexTypedRegisters slots, Map<Integer, DexExceptionGraph.Node> nodes,
                  Runnable body) {
        open(plan.enter(), plan.lock(), slots);
        body.run();
        output.mark(plan.exit(), true);
        for (int pc = plan.handler(); pc <= plan.rethrow(); pc += nodes.get(pc).width()) {
            output.mark(pc, true);
        }
        output.close();
        if (plan.rethrow() + 1 < words.length) {
            require(output.hasLocation(words.length - 1));
        }
        output.mark(plan.exit() + 1, false);
        output.line("return;");
    }

    // 循环在锁外. 在 try 前保存清理调用的寄存器快照, 三条退出路径共用同一 finally.
    void emitFinally(DexMonitorFinally plan, DexTypedRegisters slots, DexRegionJoins joins,
                     Consumer<DexTypedRegisters> body) {
        output.append(method.segment(0, plan.start(), result, slots, false));
        var cleanup = method.segment(plan.cleanup(), plan.cleanup() + 3, result, slots.copy(), false);
        output.open("try {");
        output.append(method.segment(plan.start(), plan.enter(), result, slots, false));
        var outside = lockedPrefix(plan, slots, joins);
        body.accept(outside);
        for (int pc = plan.cleanup() + 3; pc < plan.inner(); pc++) {
            output.mark(pc, true);
        }
        output.close();
        output.mark(plan.inner() + 3, true);
        output.open("finally {");
        output.mark(plan.test() + 3, true);
        output.mark(plan.inner() + 4, true);
        output.append(cleanup);
        output.mark(words.length - 1, true);
        output.close();
    }

    // 锁内提前返回不参与合流. 只将正常解锁边的定义传给锁外循环.
    private DexTypedRegisters lockedPrefix(DexMonitorFinally plan, DexTypedRegisters slots, DexRegionJoins joins) {
        int lock = Short.toUnsignedInt(words[plan.enter()]) >>> 8;
        open(plan.enter(), lock, slots);
        int test = plan.test();
        var condition = DexCondition.readSigned(words, test, registers).orElseThrow(IllegalArgumentException::new);
        int resume = condition.target();
        var inside = slots.copy();
        output.append(method.segment(plan.enter() + 1, test, result, inside, false));
        output.mark(test, false);
        output.open("if (" + DexPureChoice.predicate(inside, condition, true) + ") {");
        output.mark(test + 2, true);
        output.mark(resume - 1, false);
        output.line("return;");
        output.close();
        output.append(method.segment(resume, plan.exit(), result, inside, false));
        int outside = plan.exit() + 1;
        var join = joins.at(plan.enter() + 1, outside, outside, slots);
        join.transfer(inside);
        output.mark(plan.exit(), true);
        for (int pc = plan.inner(); pc < plan.inner() + 3; pc++) {
            output.mark(pc, true);
        }
        output.close();
        return join.state;
    }
}
