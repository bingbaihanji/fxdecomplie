package com.bingbaihanji.soka.plugins.cfr;

import com.bingbaihanji.sunsen.api.annotation.Plugin;
import com.bingbaihanji.sunsen.api.support.AbstractPlugin;

@Plugin(
        id = "com.bingbaihanji.soka.plugin.cfr",
        name = "CFR Decompiler",
        description = "CFR 反编译引擎插件",
        version = "1.0.0",
        packagePrefixes = {
                "com.bingbaihanji.soka.plugins.cfr",
                "org.benf"
        })
public class CfrPlugin extends AbstractPlugin {
}
