package com.bingbaihanji.soka.api.decompiler;

import java.io.IOException;
import java.util.Objects;

/** 可选的原始 DEX 输入能力. 普通 Decompiler 始终只接收 JVM class 字节. */
public interface DexDecompiler extends Decompiler {

    /** 使用目标类所在的原始 DEX 反编译, classFilePath 是工作区虚拟类路径. */
    String decompileDex(String classFilePath, Input input, DecompilerContext context);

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
