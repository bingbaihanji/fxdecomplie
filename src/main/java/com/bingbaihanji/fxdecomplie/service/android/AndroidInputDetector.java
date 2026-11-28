package com.bingbaihanji.fxdecomplie.service.android;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * APK/DEX 输入识别.
 *
 * @author bingbaihanji
 */
public final class AndroidInputDetector {

    private static final Pattern DEX_ENTRY =
            Pattern.compile("classes(?:[0-9]+)?\\.dex");

    private AndroidInputDetector() {
        throw new AssertionError("utility class");
    }

    /** 扩展名 .dex + dex\n 魔数. */
    public static boolean isDex(File file) {
        if (file == null || !file.isFile()) {
            return false;
        }
        if (!file.getName().toLowerCase().endsWith(".dex")) {
            return false;
        }
        try (InputStream in = new FileInputStream(file)) {
            byte[] header = in.readNBytes(4);
            return header.length == 4
                    && header[0] == 'd' && header[1] == 'e'
                    && header[2] == 'x' && header[3] == '\n';
        } catch (IOException e) {
            return false;
        }
    }

    /** .apk + ZIP 魔数 + 存在 AndroidManifest.xml 或 classes*.dex. */
    public static boolean isApk(File file) {
        if (file == null || !file.isFile()) {
            return false;
        }
        if (!file.getName().toLowerCase().endsWith(".apk")) {
            return false;
        }
        if (!hasZipMagic(file)) {
            return false;
        }
        try (ZipFile zip = new ZipFile(file)) {
            boolean hasDex = false;
            boolean hasManifest = false;
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.equals("AndroidManifest.xml")) {
                    hasManifest = true;
                } else if (DEX_ENTRY.matcher(name).matches()) {
                    hasDex = true;
                }
                if (hasDex && hasManifest) {
                    return true;
                }
            }
            return hasDex || hasManifest;
        } catch (IOException e) {
            return false;
        }
    }

    /** 是否为 APK 内的 classes*.dex 条目名. */
    public static boolean isDexEntryName(String name) {
        return name != null && DEX_ENTRY.matcher(name).matches();
    }

    private static boolean hasZipMagic(File file) {
        try (InputStream in = new FileInputStream(file)) {
            byte[] header = in.readNBytes(4);
            return header.length == 4
                    && header[0] == 0x50 && header[1] == 0x4B
                    && header[2] == 0x03 && header[3] == 0x04;
        } catch (IOException e) {
            return false;
        }
    }
}
