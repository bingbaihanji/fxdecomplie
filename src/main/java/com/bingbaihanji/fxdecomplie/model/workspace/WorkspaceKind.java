package com.bingbaihanji.fxdecomplie.model.workspace;

/**
 * 工作区输入类型.
 *
 * @author bingbaihanji
 */
public enum WorkspaceKind {

    ARCHIVE,
    DIRECTORY,
    CLASS_FILE,
    APK,
    DEX;

    /** 是否为 Android 输入(APK 或独立 DEX). */
    public boolean isAndroid() {
        return this == APK || this == DEX;
    }
}
