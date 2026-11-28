package com.bingbaihanji.fxdecomplie.service.android;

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
}
