package com.bingbaihanji.fxdecomplie.service.android;

import java.io.IOException;
import java.util.Objects;

/**
 * 一个待处理的 DEX 输入.
 *
 * @author bingbaihanji
 */
public record DexInput(String entryName, long size, DexByteSource source) {

    public DexInput {
        entryName = Objects.requireNonNullElse(entryName, "");
        source = Objects.requireNonNull(source, "source");
    }

    /** 按需读取 DEX 字节. */
    @FunctionalInterface
    public interface DexByteSource {
        byte[] read() throws IOException;
    }
}
