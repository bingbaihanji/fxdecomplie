package com.bingbaihanji.soka.plugins.jd;

import com.bingbaihanji.sunsen.api.annotation.Plugin;
import com.bingbaihanji.sunsen.api.support.AbstractPlugin;

@Plugin(
        id = "com.bingbaihanji.soka.plugin.jd",
        name = "JD-Core Decompiler",
        description = "JD-Core 反编译引擎插件",
        version = "1.0.0",
        packagePrefixes = {
                "com.bingbaihanji.soka.plugins.jd",
                "org.jd"
        })
public class JdPlugin extends AbstractPlugin {
}
