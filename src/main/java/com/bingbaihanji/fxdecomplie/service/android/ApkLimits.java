package com.bingbaihanji.fxdecomplie.service.android;

/**
 * APK/DEX 解析限额,集中管理避免各处硬编码.
 *
 * @author bingbaihanji
 */
public final class ApkLimits {

    public static final int MAX_ZIP_ENTRIES = 200_000;

    public static final long MAX_DEX_BYTES = 256L * 1024 * 1024;

    public static final long MAX_RESOURCE_BYTES = 64L * 1024 * 1024;

    public static final long MAX_TOTAL_BYTES = 4L * 1024 * 1024 * 1024;

    public static final long MAX_MANIFEST_BYTES = 16L * 1024 * 1024;

    public static final int MAX_DEX_COUNT = 64;

    private ApkLimits() {
        throw new AssertionError("utility class");
    }
}
