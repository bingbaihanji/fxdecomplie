package com.bingbaihanji.soka.plugins.resources;

import com.bingbaihanji.sunsen.api.annotation.Plugin;
import com.bingbaihanji.sunsen.api.support.AbstractPlugin;

/** 隔离安卓资源解析依赖, 不引入其他反编译引擎. */
@Plugin(id = "com.bingbaihanji.soka.plugin.android.resources", name = "Android Resources",
        version = "1.0.0", description = "安卓资源浏览, 交叉引用与导出",
        packagePrefixes = {"com.bingbaihanji.soka.plugins.resources", "com.reandroid", "android", "org.xmlpull"})
public final class ResourcesPlugin extends AbstractPlugin {
}
