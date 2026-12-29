package com.bingbaihanji.bdec.dex;

import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

/** 将匿名迭代器的私有状态和构造器直线尾部还原为字段声明及实例初始化块. */
final class DexAnonymousState {
    // 创建点已核准 iput-object 和 Object.<init> 两条指令.
    private static final int BODY_START = 5;

    // 只提供无状态的渲染入口.
    private DexAnonymousState() {
        throw new AssertionError();
    }

    /** 保持原始写入顺序和数组读取时机, 任何未核准的指令都拒绝整个匿名体. */
    static String render(String owner, DexCode init, DexHierarchy.Node node, DexWorkspace child) {
        require(DexTypes.validOwner(owner) && init != null && node != null && child != null);
        require(init.inputs() == 2 && init.registers() >= 2 && init.registers() <= 16
                && init.handlers().isEmpty() && init.exceptions().isEmpty());
        short[] words = init.units();
        require(words.length > BODY_START + 1 && words.length <= 512 && words[words.length - 1] == 0x0e);
        var outer = init.fieldRefs().get(Short.toUnsignedInt(words[1]));
        require(outer != null && owner.equals(outer.owner()) && "this$0".equals(outer.name())
                && child.captured(outer) != null && !child.captured(outer).isEmpty());

        require(node.fields().size() <= words.length / 2);
        var source = new StringBuilder();
        var pending = new HashSet<DexCode.FieldRef>();
        var names = new HashSet<String>();
        for (var member : node.fields()) {
            String name = member.name();
            String type = member.descriptor();
            require(owner.equals(member.owner()) && DexTypes.validName(name) && names.add(name));
            if (outer.name().equals(name)) {
                require(outer.descriptor().equals(type));
                continue;
            }
            require(member.flags() == Modifier.PRIVATE && !member.runtimeValue()
                    && ("I".equals(type) || "F".equals(type)));
            pending.add(new DexCode.FieldRef(owner, name, type));
            source.append("private ").append(DexTypedMethod.type(type)).append(' ').append(name).append(";\n");
        }
        require(names.contains(outer.name()) && !pending.isEmpty() && pending.size() == init.fields().size());

        // 保留原始形参槽位. 优化后的构造器可能直接读取外围参数, 随后将其复用为局部变量.
        var tail = new DexCode(0, init.registers(), init.inputs(), Arrays.copyOfRange(words, BODY_START, words.length),
                init.fields(), init.methods(), init.outputs(), List.of(), Map.of(), List.of(), Map.of(),
                init.fieldRefs(), List.of());
        var analysis = new DexMethodAnalysis(tail);
        verifyTail(analysis, outer, pending);
        return source.append(DexTypedMethod.initializer(analysis, owner, child, outer)).toString().indent(8);
    }

    // 仅允许从外围取值, 读取数组, 浮点相加和向当前实例逐字段写入一次.
    private static void verifyTail(DexMethodAnalysis analysis, DexCode.FieldRef outer, Set<DexCode.FieldRef> pending) {
        var tail = analysis.code;
        short[] words = tail.units();
        int self = tail.registers() - tail.inputs();
        for (var instruction : analysis.graph().nodes()) {
            int pc = instruction.pc();
            int word = Short.toUnsignedInt(words[pc]);
            switch (word & 255) {
                case 0x0e -> require(pc == words.length - 1);
                case 0x54 -> {
                    int index = Short.toUnsignedInt(words[pc + 1]);
                    require(word >>> 12 == self && outer.equals(tail.fieldRefs().get(index))
                            && !tail.fields().containsKey(index));
                }
                case 0x59 -> {
                    int index = Short.toUnsignedInt(words[pc + 1]);
                    var ref = tail.fieldRefs().get(index);
                    require(word >>> 12 == self && ref != null && pending.remove(ref)
                            && new DexCode.Field(ref.name(), ref.descriptor()).equals(tail.fields().get(index)));
                }
                case 0x71 -> {
                    var call = DexTypedCall.read(tail, words, pc);
                    require(call.method().name() != null && DexNestAccessor.fieldRead(call.method().name())
                            && call.arguments().size() == 1
                            && outer.descriptor().equals(call.arguments().getFirst().type()));
                }
                case 0x0a, 0x0c, 0x12, 0x44, 0xc6 -> {
                    // move-result, const/4, aget, add-float/2addr 的寄存器类型由直线解码器验证.
                }
                default -> throw new IllegalArgumentException();
            }
        }
        require(pending.isEmpty());
    }
}
