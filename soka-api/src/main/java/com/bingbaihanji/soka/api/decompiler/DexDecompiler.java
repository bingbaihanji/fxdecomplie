package com.bingbaihanji.soka.api.decompiler;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** 可选的原始 DEX 输入能力. 普通 Decompiler 始终只接收 JVM class 字节. */
public interface DexDecompiler extends Decompiler {

    /** 使用目标类所在的原始 DEX 反编译, classFilePath 是工作区虚拟类路径. */
    String decompileDex(String classFilePath, Input input, DecompilerContext context);

    /** 可选的源码位置能力. 旧插件默认不提供, 不改变原来的反编译结果和缓存格式. */
    default Optional<SourceMap> sourceMap(String classFilePath, Input input, DecompilerContext context) {
        return Optional.empty();
    }

    /** 位置只适用于同一次生成的源码, 不能直接套用到不同选项或不同引擎的输出. */
    record SourceMap(String source, List<Position> positions) {
        /** 不保留插件的模型或可变集合. */
        public SourceMap {
            Objects.requireNonNull(source);
            positions = List.copyOf(positions);
        }
    }

    /** 原始内部类名, 方法名与描述符组成的签名, DEX 代码单元偏移, 零基反编译行号. */
    record Position(String owner, String method, int offset, int row) { }

    /** 按需读取, 避免等待引擎许可或命中缓存时持有整份 DEX. */
    record Input(String entryName, String sha256, Source source) {
        /** 只允许使用已验证身份的 DEX. */
        public Input {
            Objects.requireNonNull(entryName);
            Objects.requireNonNull(sha256);
            Objects.requireNonNull(source);
        }
    }

    /** 读取器只在当前反编译调用期间有效. */
    @FunctionalInterface
    interface Source {
        /** 读取只读字节, 工作区关闭或文件发生变化时抛出异常. */
        byte[] read() throws IOException;
    }
}
