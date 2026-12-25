package com.bingbaihanji.soka.plugins.jadx;

import com.bingbaihanji.sunsen.api.annotation.Plugin;
import com.bingbaihanji.sunsen.api.support.AbstractPlugin;

@Plugin(
        id = "com.bingbaihanji.soka.plugin.jadx",
        name = "JADX Decompiler",
        description = "JADX 反编译引擎插件（基于 Maven 依赖 jadx-core）",
        version = "1.0.0",
        packagePrefixes = {
                "com.bingbaihanji.soka.plugins.jadx",
                "jadx",
                "com.google.gson",
                "com.google.errorprone",
                "io.github.skylot.raung"
        })
public class JadxPlugin extends AbstractPlugin {
}
