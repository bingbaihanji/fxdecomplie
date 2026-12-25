package com.bingbaihanji.soka.plugins.vineflower;

import com.bingbaihanji.sunsen.api.annotation.Plugin;
import com.bingbaihanji.sunsen.api.support.AbstractPlugin;

@Plugin(
        id = "com.bingbaihanji.soka.plugin.vineflower",
        name = "Vineflower Decompiler",
        description = "Vineflower 反编译引擎插件",
        version = "1.0.0",
        packagePrefixes = {
                "com.bingbaihanji.soka.plugins.vineflower",
                "org.jetbrains.java.decompiler",
                "net.fabricmc"
        })
public class VineflowerPlugin extends AbstractPlugin {
}
