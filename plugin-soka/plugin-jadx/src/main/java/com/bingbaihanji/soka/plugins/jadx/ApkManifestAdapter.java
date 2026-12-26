package com.bingbaihanji.soka.plugins.jadx;

import com.bingbaihanji.soka.constants.AppPaths;
import jadx.api.JadxArgs;
import jadx.api.JadxDecompiler;
import jadx.api.ResourceFile;
import jadx.api.args.GeneratedRenamesMappingFileMode;
import jadx.core.utils.android.AndroidManifestParser;
import jadx.core.xmlgen.ResContainer;

import java.io.File;
import java.io.IOException;
import java.util.Objects;

/**
 * 复用插件 JADX 的 AXML 解析能力,解码 APK 的 AndroidManifest.xml.
 *
 * @author bingbaihanji
 */
public final class ApkManifestAdapter {

    private ApkManifestAdapter() {
        throw new AssertionError("utility class");
    }

    /**
     * 解码 APK 中的 AndroidManifest.xml.
     *
     * @param apk APK 文件
     * @return 解码后的 XML 文本
     * @throws IOException JADX 忙碌、清单缺失或解码失败
     */
    public static String decode(File apk) throws IOException {
        return decodeXml(apk, "AndroidManifest.xml");
    }

    /** 只查找调用方选中的资源, 不展开其他 XML. */
    public static String decodeXml(File apk, String entryName) throws IOException {
        Objects.requireNonNull(apk, "apk");
        boolean manifest = "AndroidManifest.xml".equals(entryName);
        if (!JadxConcurrencyGuard.acquire()) {
            throw new IOException("JADX 正忙,无法解码 XML");
        }
        try {
            JadxArgs args = new JadxArgs();
            args.addInputFile(apk);
            args.setSkipResources(false);
            args.setRootDir(AppPaths.jadxRuntimeDir().toFile());
            args.setGeneratedRenamesMappingFileMode(GeneratedRenamesMappingFileMode.IGNORE);
            args.setThreadsCount(1);
            args.setLoadJadxClsSetFile(false);
            try (JadxDecompiler decompiler = new JadxDecompiler(args)) {
                decompiler.load();
                ResourceFile resource = manifest ? AndroidManifestParser.getAndroidManifest(decompiler.getResources())
                        : decompiler.getResources().stream().filter(file -> entryName.equals(file.getOriginalName()))
                                .findFirst().orElse(null);
                if (resource == null) {
                    throw new IOException("APK 中未找到 " + entryName);
                }
                ResContainer container = resource.loadContent();
                if (container.getDataType() != ResContainer.DataType.TEXT
                        || container.getText() == null) {
                    throw new IOException(entryName + " 不是可解码的文本资源");
                }
                String text = container.getText().getCodeStr();
                if (text == null || text.isBlank() || text.startsWith("Error decode")
                        || !text.contains(manifest ? "<manifest" : "<")) {
                    throw new IOException(entryName + " 解码结果无效");
                }
                return text;
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(entryName + " 解码失败: "
                        + (e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage()), e);
            }
        } finally {
            JadxConcurrencyGuard.release();
        }
    }
}
