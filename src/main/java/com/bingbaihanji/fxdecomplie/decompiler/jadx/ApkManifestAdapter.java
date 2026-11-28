package com.bingbaihanji.fxdecomplie.decompiler.jadx;

import com.bingbaihanji.fxdecomplie.constants.AppPaths;
import com.bingbaihanji.fxdecomplie.core.jadx.api.JadxArgs;
import com.bingbaihanji.fxdecomplie.core.jadx.api.JadxDecompiler;
import com.bingbaihanji.fxdecomplie.core.jadx.api.ResourceFile;
import com.bingbaihanji.fxdecomplie.core.jadx.api.args.GeneratedRenamesMappingFileMode;
import com.bingbaihanji.fxdecomplie.core.jadx.core.utils.android.AndroidManifestParser;
import com.bingbaihanji.fxdecomplie.core.jadx.core.xmlgen.ResContainer;

import java.io.File;
import java.io.IOException;

/**
 * 复用内置 JADX 的 AXML 解析能力，解码 APK 的 AndroidManifest.xml.
 *
 * @author bingbaihanji
 */
public final class ApkManifestAdapter {

    private ApkManifestAdapter() {
        throw new AssertionError("utility class");
    }

    public static String decode(File apk) throws IOException {
        JadxArgs args = new JadxArgs();
        args.addInputFile(apk);
        args.setSkipResources(false);
        args.setRootDir(AppPaths.jadxRuntimeDir().toFile());
        args.setGeneratedRenamesMappingFileMode(GeneratedRenamesMappingFileMode.IGNORE);
        args.setThreadsCount(1);
        try (JadxDecompiler decompiler = new JadxDecompiler(args)) {
            decompiler.load();
            ResourceFile manifest = AndroidManifestParser.getAndroidManifest(
                    decompiler.getResources());
            if (manifest == null) {
                throw new IOException("APK 中未找到 AndroidManifest.xml");
            }
            ResContainer container = manifest.loadContent();
            if (container.getDataType() != ResContainer.DataType.TEXT
                    || container.getText() == null) {
                throw new IOException("AndroidManifest.xml 不是可解码的文本资源");
            }
            return container.getText().getCodeStr();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("AndroidManifest.xml 解码失败: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e);
        }
    }
}
