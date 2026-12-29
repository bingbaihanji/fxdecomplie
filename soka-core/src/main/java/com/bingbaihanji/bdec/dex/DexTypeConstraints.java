package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 按到达定义求解数组, 常量和引用合流约束. 每个方法单独求解, 不保留跨请求状态. */
final class DexTypeConstraints {
    /** 指令执行前某个槽必须满足的类型约束. */
    record Use(int pc, int slot, String type) {}

    /** 仅在使用点定型的常量和返回引用的公共类型. */
    record Result(Set<Integer> sharedNulls, Set<Integer> sharedIntegers, Map<Integer, String> joinedReturns) {}

    // 到达定义及复制来源在求解期间只读.
    private final DexExceptionSsa reaching;
    private final Map<Integer, Integer> moves;
    private final Set<Integer> wideWrites;
    private final Set<Integer> constants;
    // 按定义地址补全擦除类型, 后续泛型分析沿用同一份证据.
    private final Map<Integer, String> types;
    // 同一常量可同时具有空引用和紧凑整数两种使用方式.
    private final Set<Integer> sharedNulls = new HashSet<>();
    private final Set<Integer> sharedIntegers = new HashSet<>();
    private final Map<Integer, String> joinedReturns = new HashMap<>();

    // 只使用当前方法已经建立的到达定义, 不重新建图.
    DexTypeConstraints(DexExceptionSsa reaching, Map<Integer, Integer> moves, Set<Integer> wideWrites,
                       Set<Integer> constants, Map<Integer, String> types) {
        this.reaching = reaching;
        this.moves = moves;
        this.wideWrites = wideWrites;
        this.constants = constants;
        this.types = types;
    }

    // 数组和布尔比较补充的使用点也参与后续活跃分析, 不能提前复制使用点列表.
    Result resolve(DexExceptionGraph graph, short[] words, Map<Integer, DexArrayOp> arrays, DexJoinSources joins,
                   List<Use> uses, Set<Integer> orderedSources, DexWorkspace workspace, String owner) {
        resolveArrays(words, arrays, joins, uses, workspace, owner);
        constrainBooleanChoices(graph, words, uses);
        solve(uses, workspace, owner, words, arrays);
        // 先由实际布尔用途校验 0/1, 再补关系比较的整数约束. 普通布尔变量不参与转换.
        for (int source : orderedSources) {
            if (constants.contains(source) && "Z".equals(types.get(source))) {
                constrainConstant(source, words, "I");
            }
        }
        return new Result(Set.copyOf(sharedNulls), Set.copyOf(sharedIntegers), Map.copyOf(joinedReturns));
    }

    // 所有来源都是共享整数时, 仅使用合流后第一段直线代码中覆盖前的显式布尔约束.
    static boolean hasBooleanUse(DexExceptionGraph graph, Map<Integer, Integer> writes, List<Use> uses,
                                 int pc, int slot) {
        int end = pc;
        for (var node : graph.nodes()) {
            if (node.pc() < pc) {
                continue;
            }
            end = node.pc();
            if (writes.getOrDefault(end, -1) == slot || node.next().size() != 1
                    || node.next().getFirst() != end + node.width()) {
                break;
            }
        }
        for (var use : uses) {
            if (use.pc() >= pc && use.pc() <= end && use.slot() == slot && use.type().equals("Z")) {
                return true;
            }
        }
        return false;
    }

    // 读取和写入都使用执行前的数组定义. 没有唯一分量类型时不猜测 aget 是 int 还是 float.
    private void resolveArrays(short[] words, Map<Integer, DexArrayOp> arrays, DexJoinSources joins,
                               List<Use> uses, DexWorkspace workspace, String owner) {
        for (var entry : arrays.entrySet()) {
            int pc = entry.getKey();
            var op = entry.getValue();
            if (op.op() == 0x23) {
                if (pc + 2 < words.length && (words[pc + 2] & 255) == 0x26) {
                    DexArrayPayload.verifyLength(words, pc, op.index(), reaching);
                }
                continue;
            }
            var descriptors = new HashSet<String>();
            for (int definition : joins.referenceOrigins(pc, op.array())) {
                // 常量不是数组锚点. 下方的 Use 仍覆盖全部来源, 由 solve 校验复制类别, 宽度和零位模式.
                if (constants.contains(definition)) {
                    continue;
                }
                String actual = types.get(definition);
                require(actual != null && actual.startsWith("["));
                descriptors.add(actual);
            }
            require(!descriptors.isEmpty());
            String descriptor;
            if (descriptors.size() == 1) {
                descriptor = descriptors.iterator().next();
            } else {
                // 只有读长度和读引用可使用公共数组类型. 写入和基本类型读取仍要求所有来源完全一致.
                require(op.op() == 0x21 || op.op() == 0x46);
                descriptor = workspace.joinReferences(descriptors, "Ljava/lang/Object;", owner);
                require(descriptor.startsWith("["));
            }
            uses.add(new Use(pc, op.array(), descriptor));
            if (op.store()) {
                uses.add(new Use(pc, op.value(), op.component(descriptor)));
            } else if (op.op() != 0x21) {
                types.put(pc, op.component(descriptor));
            }
        }
    }

    // 先检查每个目标的值域, 再合并来源. 高寄存器的零和一也允许在整数与布尔用途之间共享.
    private void constrainConstant(int source, short[] words, String expected) {
        require(wideWrites.contains(source) == (DexTypedRegisters.width(expected) == 2));
        boolean reference = expected.startsWith("L") || expected.startsWith("[");
        boolean compact = (words[source] & 255) == 0x12;
        if (compact) {
            int bits = words[source] >> 12;
            require(!reference || bits == 0);
            require(!expected.equals("Z") || bits == 0 || bits == 1);
            require(!expected.equals("C") || bits >= 0);
        } else if (reference) {
            // 宽常量已由槽宽排除. const 的高低两半和 const/high16 的有效位都必须为零.
            require(words[source + 1] == 0 && ((words[source] & 255) != 0x14 || words[source + 2] == 0));
        } else if (expected.equals("Z")) {
            require(booleanBit(words, source));
        }
        String prior = types.putIfAbsent(source, expected);
        if (prior != null && !prior.equals(expected)) {
            boolean priorReference = prior.startsWith("L") || prior.startsWith("[");
            if (compact) {
                require((reference || "IZBSC".contains(expected)) && (priorReference || "IZBSC".contains(prior)));
            } else {
                require("IZ".contains(prior) && "IZ".contains(expected));
            }
            if (reference || priorReference) {
                sharedNulls.add(source);
            }
            if (!reference || !priorReference) {
                sharedIntegers.add(source);
            }
            types.put(source, sharedIntegers.contains(source) ? "I" : "Ljava/lang/Object;");
        }
    }

    // 校验完整位模式, 防止将 const 的高半字或 const/high16 的移位值误认作一.
    private static boolean booleanBit(short[] words, int pc) {
        return switch (words[pc] & 255) {
            case 0x13 -> Short.toUnsignedInt(words[pc + 1]) <= 1;
            case 0x14 -> Short.toUnsignedInt(words[pc + 1]) <= 1 && words[pc + 2] == 0;
            case 0x15 -> words[pc + 1] == 0;
            default -> false;
        };
    }

    // 与已知布尔定义判等时, 只为完全由紧凑常量组成的 PHI 添加布尔约束. 不改写普通整数比较.
    private void constrainBooleanChoices(DexExceptionGraph graph, short[] words, List<Use> uses) {
        for (var node : graph.nodes()) {
            int pc = node.pc();
            int op = words[pc] & 255;
            if (op != 0x32 && op != 0x33) {
                continue;
            }
            int left = words[pc] >>> 8 & 15;
            int right = Short.toUnsignedInt(words[pc]) >>> 12;
            boolean knownLeft = knownBoolean(pc, left);
            if (!knownLeft && !knownBoolean(pc, right)) {
                continue;
            }
            int slot = knownLeft ? right : left;
            var sources = reaching.sources(pc, slot);
            if (sources.size() > 1
                    && sources.stream().allMatch(s -> constants.contains(s) && (words[s] & 255) == 0x12)) {
                uses.add(new Use(pc, slot, "Z"));
            }
        }
    }

    // 只用原型或已解析的指令类型作为证据, 不根据寄存器号推测类型.
    private boolean knownBoolean(int pc, int slot) {
        var definitions = reaching.sources(pc, slot);
        return definitions.size() == 1 && "Z".equals(types.get(definitions.iterator().next()));
    }

    // 用原始使用点核对索引槽, 不能将 move 的源槽或 new-array 的长度当作元素索引.
    private static boolean booleanIndex(DexArrayOp array, Use root, String actual) {
        if (array == null || array.array() < 0 || array.index() != root.slot()
                || !"I".equals(root.type()) || !"Z".equals(actual)) {
            return false;
        }
        // 同槽写入时只有 aput-boolean 的元素本身也允许布尔值, 不能放宽 int 数组的写入约束.
        return !array.store() || array.value() != root.slot() || array.op() == 0x4e;
    }

    // 各使用点分别穿透 move 链, 不让另一条路径的已访问标记截断 PHI. 所有遍历共享总预算.
    private void solve(List<Use> uses, DexWorkspace workspace, String owner, short[] words,
                       Map<Integer, DexArrayOp> arrays) {
        int budget = 65_536;
        for (Use root : uses) {
            var pending = new ArrayDeque<Use>();
            var seen = new HashSet<Use>();
            var references = new HashSet<String>();
            pending.add(root);
            while (!pending.isEmpty()) {
                var use = pending.removeFirst();
                if (!seen.add(use)) {
                    continue;
                }
                var sources = reaching.sources(use.pc(), use.slot());
                budget -= sources.size();
                require(!sources.isEmpty() && budget >= 0);
                for (int source : sources) {
                    if (moves.containsKey(source)) {
                        // 穿透复制前核对指令类别, 避免窄复制被追溯成完整宽值或异常对象.
                        require(wideWrites.contains(source) == (DexTypedRegisters.width(use.type()) == 2));
                        require(((words[source] & 255) >= 7)
                                == (use.type().startsWith("L") || use.type().startsWith("[")));
                        pending.add(new Use(source, moves.get(source), use.type()));
                    } else if (constants.contains(source)) {
                        constrainConstant(source, words, use.type());
                    } else {
                        String actual = types.get(source);
                        require(actual != null && (workspace.accepts(actual, use.type())
                                || DexCallArguments.booleanByte(words[root.pc()] & 255, actual, use.type())
                                || DexNumeric.acceptsConversion(words[root.pc()] & 255, actual, use.type())
                                || booleanIndex(arrays.get(root.pc()), root, actual)));
                        if (actual.startsWith("L") || actual.startsWith("[")) {
                            references.add(actual);
                        }
                    }
                }
            }
            if (references.size() > 1) {
                String joined = workspace.joinReferences(references, root.type(), owner);
                if ((words[root.pc()] & 255) == 0x11) {
                    joinedReturns.put(root.pc(), joined);
                }
            }
        }
    }
}
