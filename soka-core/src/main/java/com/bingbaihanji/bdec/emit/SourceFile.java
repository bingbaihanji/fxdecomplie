package com.bingbaihanji.bdec.emit;

import java.util.List;
import java.util.Map;

/**
 * 表示反编译生成的 Java 源文件.
 *
 * @param qualifiedName              类的全限定名
 * @param source                     生成的源代码文本
 * @param positions 精确的原始指令来源, 不包含组首回填位置
 * @param sourceLineToBytecodeOffset 源代码行号到字节码偏移量的映射表
 */
public record SourceFile(
        String qualifiedName,
        String source,
        Map<Integer, Integer> sourceLineToBytecodeOffset,
        List<SourcePosition> positions
) {
    /** 固化发射时的来源快照. */
    public SourceFile {
        positions = List.copyOf(positions);
    }

    /** 兼容旧调用方的单行单偏移构造方式. */
    public SourceFile(String qualifiedName, String source,
                      Map<Integer, Integer> sourceLineToBytecodeOffset) {
        this(qualifiedName, source, sourceLineToBytecodeOffset, List.of());
    }
}
