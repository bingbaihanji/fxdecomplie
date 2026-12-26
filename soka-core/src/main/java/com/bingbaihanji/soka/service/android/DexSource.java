package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.util.io.ByteUtils;

import java.io.IOException;
import java.util.Objects;

/**
 * 已解析的 DEX 输入摘要.
 *
 * @author bingbaihanji
 */
public record DexSource(DexInput input, String sha256, int dexVersion, int classCount) {

    public DexSource {
        Objects.requireNonNull(input, "input");
        sha256 = Objects.requireNonNull(sha256, "sha256");
    }

    /** 读取与打开工作区时相同的 DEX, 避免文件替换后类索引错位. */
    byte[] readVerified() throws IOException {
        byte[] bytes = input.source().read();
        if (bytes == null || bytes.length == 0 || bytes.length > ApkLimits.MAX_DEX_BYTES) {
            throw new IOException("DEX 大小无效: " + input.entryName());
        }
        if (!sha256.equals(ByteUtils.sha256Hex(bytes))) {
            throw new IOException("DEX 内容在打开后发生变化: " + input.entryName());
        }
        return bytes;
    }
}
