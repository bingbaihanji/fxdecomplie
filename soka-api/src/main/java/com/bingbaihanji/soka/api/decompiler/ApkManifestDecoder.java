package com.bingbaihanji.soka.api.decompiler;

import com.bingbaihanji.sunsen.api.annotation.ExtensionPoint;

import java.io.File;
import java.io.IOException;

/**
 * APK AndroidManifest.xml 解码扩展点.
 * <p>由 JADX 插件提供实现; 插件未加载时核心继续以二进制资源方式展示清单.</p>
 */
@ExtensionPoint(id = "soka.apk.manifest", description = "解码 APK 的 AndroidManifest.xml")
public interface ApkManifestDecoder {

    /**
     * 解码 APK 中的 AndroidManifest.xml.
     *
     * @param apk APK 文件
     * @return 解码后的 XML 文本
     * @throws IOException 解码失败
     */
    String decode(File apk) throws IOException;
}
