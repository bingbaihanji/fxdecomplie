package com.bingbaihanji.bdec.dex;

import static com.bingbaihanji.bdec.dex.DexChecks.require;

import java.util.HashSet;
import java.util.Set;

/** 用声明方直线静态块的唯一写入区分空白 final 与可内联的默认值常量. */
final class DexFieldInitializers {
    // 不持有工作区或解码结果.
    private DexFieldInitializers() {
        throw new AssertionError();
    }

    // 只消费指令图中的实际指令, 不递归解析其他类的静态初始化器.
    static Set<DexCode.FieldRef> read(String owner, DexCodeReader.Definition definition) {
        var code = definition.read(owner, "<clinit>()V").orElseThrow(IllegalArgumentException::new);
        require(code.handlers().isEmpty());
        var words = code.units();
        var assigned = new HashSet<DexCode.FieldRef>();
        for (var node : DexExceptionGraph.read(code).nodes()) {
            int pc = node.pc();
            int op = words[pc] & 255;
            // 仅接受顺序执行到唯一 return-void 的静态块, 不让不可达写入提供证明.
            if (pc == words.length - 1) {
                require(op == 0x0e);
                continue;
            }
            require(node.next().size() == 1 && node.next().getFirst() == pc + node.width());
            if (op < 0x60 || op > 0x6d) {
                continue;
            }
            // 对照声明方自己的字段表和符号引用, 拒绝无法排除别名的外部访问.
            int index = Short.toUnsignedInt(words[pc + 1]);
            var field = code.fields().get(index);
            require(field != null);
            DexStaticAccess.verifyOpcode(field, op);
            var ref = new DexCode.FieldRef(owner, field.name(), field.descriptor());
            require(ref.equals(code.fieldRefs().get(index)));
            if (!field.isFinal()) {
                continue;
            }
            if (op >= 0x67) {
                require(!field.encoded() && assigned.add(ref));
            } else {
                // 未编码的 final 只能在唯一赋值后读取, 与直线静态块的发射限制一致.
                require(field.encoded() || assigned.contains(ref));
            }
        }
        return Set.copyOf(assigned);
    }
}
