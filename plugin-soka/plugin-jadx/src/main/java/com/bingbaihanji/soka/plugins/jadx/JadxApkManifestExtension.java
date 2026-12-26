package com.bingbaihanji.soka.plugins.jadx;

import com.bingbaihanji.soka.api.decompiler.ApkManifestDecoder;
import com.bingbaihanji.sunsen.api.annotation.Extension;

import java.io.File;
import java.io.IOException;

@Extension(id = "soka.apk.manifest.jadx", order = 10, description = "使用 JADX 解码 AndroidManifest.xml")
public class JadxApkManifestExtension implements ApkManifestDecoder {

    @Override
    public String decodeXml(File apk, String entryName) throws IOException {
        return ApkManifestAdapter.decodeXml(apk, entryName);
    }

    @Override
    public String decode(File apk) throws IOException {
        return ApkManifestAdapter.decode(apk);
    }
}
