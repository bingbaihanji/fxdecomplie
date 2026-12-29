package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 类型化 switch 的独立终止臂. 不复制共享路径, 不让字节码排列顺序代替控制流. */
final class DexSwitchRegion {
    // 原始指令及其到达定义, 所有片段沿用同一套求值和成员解析规则.
    private final DexCode code;
    private final short[] words;
    private final DexTypedSsa ssa;
    private final DexTypedMethod method;
    private final String result;
    private final DexSwitchDispatch dispatch;
    // 输出器校验每个可执行 PC 恰好消费一次.
    private final DexLoopOutput output;
    private final Map<Integer, DexExceptionGraph.Node> nodes = new HashMap<>();
    // 单个闭合的循环臂可以与其他返回臂在物理地址上交错.
    private int loopHead = -1;

    // 保留图的地址空间, 不能将片段切成独立方法重新推断输入寄存器.
    DexSwitchRegion(DexCode code, DexTypedSsa ssa, DexTypedMethod method, DexTypedHeader header) {
        this.code = code;
        words = code.units();
        this.ssa = ssa;
        this.method = method;
        result = header.result();
        dispatch = ssa.dispatch();
        output = new DexLoopOutput(header.source(), header.reserved());
    }

    // 同入口标签合并, 每个入口均使用选择器求值后的独立快照.
    DexFrontend.Preview emit(DexTypedRegisters slots) {
        index();
        String selector = selector(slots);
        output.open("switch (" + selector + ") {");
        var labels = new LinkedHashMap<Integer, List<String>>();
        dispatch.targets().forEach((key, target) -> {
            String label = dispatch.mapping() == null ? key.toString() : dispatch.mapping().labels().get(key);
            labels.computeIfAbsent(target, ignored -> new ArrayList<>()).add("case " + label + ":");
        });
        labels.computeIfAbsent(dispatch.fall(), ignored -> new ArrayList<>()).add("default:");
        for (var entry : labels.entrySet()) {
            var group = entry.getValue();
            group.subList(0, group.size() - 1).forEach(output::line);
            output.open(group.getLast() + " {");
            arm(entry.getKey(), slots.copy());
            output.close();
        }
        output.close();
        return output.finish(nodes.keySet(), List.of());
    }

    // 分派前缀只允许顺序求值. 分派之后不能再进入任何前缀或比较指令.
    private void index() {
        require(code.handlers().isEmpty());
        for (var node : ssa.graph().nodes()) {
            int pc = node.pc();
            nodes.put(pc, node);
            if (pc < dispatch.start()) {
                require(linear(node));
            }
            for (int next : node.next()) {
                require(next >= dispatch.fall() || next == pc + node.width());
                if (next <= pc) {
                    require(loopHead < 0 && next < pc);
                    loopHead = next;
                }
            }
        }
    }

    // 选择器只求值一次. ordinal 与 move-result 共用 switch 精确行, 隐去的表操作只作结构定位.
    private String selector(DexTypedRegisters slots) {
        var mapping = dispatch.mapping();
        if (mapping == null) {
            segment(0, dispatch.start(), slots, false);
            output.mark(dispatch.start(), false);
            return slots.read(dispatch.selector(), "I");
        }
        dispatch.verifyLabels();
        segment(2, mapping.ordinalPc(), slots, false);
        output.mark(0, true);
        output.mark(mapping.ordinalPc(), false);
        output.mark(mapping.ordinalPc() + 3, false);
        output.mark(mapping.arrayPc(), true);
        for (int pc = dispatch.start(); pc < dispatch.fall(); pc += nodes.get(pc).width()) {
            output.mark(pc, true);
        }
        return slots.read(mapping.receiver(), mapping.enumType());
    }

    // 跟随直线段和前向跳转直到返回, 回边只能由已核准的循环区间消费.
    private void arm(int pc, DexTypedRegisters slots) {
        if (dispatch.mapping() != null) {
            dispatch.prepareArm(ssa, words, pc, slots);
        }
        int start = pc;
        while (pc != loopHead) {
            var node = nodes.get(pc);
            require(node != null && !output.hasLocation(pc));
            int op = words[pc] & 255;
            if (DexLoopCatch.isReturn(op) || op == 0x27) {
                segment(start, pc + 1, slots, true);
                return;
            }
            if (DexCondition.supports(op)) {
                segment(start, pc, slots, false);
                pc = diamond(node, slots);
                start = pc;
            } else if (op >= 0x28 && op <= 0x2a) {
                segment(start, pc, slots, false);
                output.mark(pc, true);
                start = node.next().getFirst();
                require(start > pc);
                pc = start;
            } else {
                require(linear(node));
                pc += node.width();
            }
        }
        segment(start, pc, slots, false);
        loop(slots);
    }

    // 顺序臂以 goto 越过另一直线臂. 合流后只保留两条路径均未改写的定义.
    private int diamond(DexExceptionGraph.Node branch, DexTypedRegisters slots) {
        int pc = branch.pc();
        var test = DexCondition.read(words, pc, code.registers()).orElseThrow(IllegalArgumentException::new);
        int first = branch.next().getFirst();
        int jump = first;
        while (jump < test.target() && linear(nodes.get(jump))) {
            jump += nodes.get(jump).width();
        }
        int op = words[jump] & 255;
        require(op >= 0x28 && op <= 0x2a && jump + nodes.get(jump).width() == test.target());
        int join = nodes.get(jump).next().getFirst();
        require(join > test.target());
        for (int at = test.target(); at < join; at += nodes.get(at).width()) {
            require(linear(nodes.get(at)));
        }
        output.mark(pc, false);
        output.open("if (" + DexPureChoice.predicate(slots, test, true) + ") {");
        var left = slots.copy();
        segment(first, jump, left, false);
        output.mark(jump, true);
        output.nextArm("else");
        segment(test.target(), join, slots, false);
        output.close();
        slots.retain(left);
        return join;
    }

    // 循环段截止于下一个独立的 case 或最后一条可执行指令之后. 只允许一个外部入口且无流出边.
    private void loop(DexTypedRegisters slots) {
        var last = ssa.graph().nodes().getLast();
        int end = last.pc() + last.width();
        for (int target : dispatch.targets().values()) {
            if (target > loopHead) {
                end = Math.min(end, target);
            }
        }
        int incoming = 0;
        for (var node : nodes.values()) {
            boolean inside = node.pc() >= loopHead && node.pc() < end;
            for (int next : node.next()) {
                if (inside) {
                    require(next >= loopHead && next < end);
                } else if (next >= loopHead && next < end) {
                    require(next == loopHead);
                    incoming++;
                }
            }
        }
        require(incoming == 1 && DexLoopCatch.isReturn(words[end - 1] & 255));
        DexSearchLoop.emit(code, ssa, method, slots, result, loopHead, end, output);
    }

    // 无条件跳转即使恰好指向顺序后继也必须独立定位.
    private boolean linear(DexExceptionGraph.Node node) {
        int op = words[node.pc()] & 255;
        return DexEffects.of(op) != DexEffects.CONTROL && node.next().size() == 1
                && node.next().getFirst() == node.pc() + node.width();
    }

    // 保留片段内调用和结果的相同行号, 空前缀不触发额外发射.
    private void segment(int start, int end, DexTypedRegisters slots, boolean returning) {
        if (start < end) {
            output.append(method.segment(start, end, result, slots, returning));
        }
    }
}
