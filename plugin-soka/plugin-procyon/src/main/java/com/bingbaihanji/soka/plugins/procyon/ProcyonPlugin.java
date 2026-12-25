package com.bingbaihanji.soka.plugins.procyon;

import com.bingbaihanji.sunsen.api.annotation.Plugin;
import com.bingbaihanji.sunsen.api.support.AbstractPlugin;

@Plugin(
        id = "com.bingbaihanji.soka.plugin.procyon",
        name = "Procyon Decompiler",
        description = "Procyon 反编译引擎插件",
        version = "1.0.0",
        packagePrefixes = {
                "com.bingbaihanji.soka.plugins.procyon",
                "com.strobel"
        })
public class ProcyonPlugin extends AbstractPlugin {
}
