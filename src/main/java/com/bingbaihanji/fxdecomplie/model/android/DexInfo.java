package com.bingbaihanji.fxdecomplie.model.android;

import java.util.Objects;

/**
 * APK 中单个 DEX 的摘要信息.
 *
 * @author bingbaihanji
 */
public record DexInfo(String entryName, int dexVersion, int classCount,
                      long size, String sha256) {

    public DexInfo {
        entryName = Objects.requireNonNullElse(entryName, "");
        sha256 = Objects.requireNonNullElse(sha256, "");
    }
}
