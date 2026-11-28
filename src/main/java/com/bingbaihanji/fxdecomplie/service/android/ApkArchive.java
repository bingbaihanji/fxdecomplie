package com.bingbaihanji.fxdecomplie.service.android;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Objects;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 共享 ZipFile 的 APK 归档访问入口.
 *
 * @author bingbaihanji
 */
public final class ApkArchive implements AutoCloseable {

    private static final int READ_BUFFER = 8192;

    private final ZipFile zip;

    private final List<EntryInfo> entries;

    public ApkArchive(File apk) throws IOException {
        this.zip = new ZipFile(apk);
        List<EntryInfo> discovered = new ArrayList<>();
        long total = 0;
        try {
            Enumeration<? extends ZipEntry> enumeration = zip.entries();
            while (enumeration.hasMoreElements()) {
                ZipEntry entry = enumeration.nextElement();
                if (discovered.size() >= ApkLimits.MAX_ZIP_ENTRIES) {
                    throw new IOException("APK 条目数超过限额: " + ApkLimits.MAX_ZIP_ENTRIES);
                }
                long size = entry.getSize();
                if (size > 0) {
                    if (size > ApkLimits.MAX_TOTAL_BYTES - total) {
                        throw new IOException("APK 声明解压总大小超过限额: " + total
                                + " + " + size + " > " + ApkLimits.MAX_TOTAL_BYTES);
                    }
                    total += size;
                }
                discovered.add(new EntryInfo(entry.getName(), size, entry.isDirectory()));
            }
        } catch (IOException | RuntimeException e) {
            zip.close();
            throw e;
        }
        this.entries = List.copyOf(discovered);
    }

    public List<EntryInfo> entries() {
        return entries;
    }

    public EntryInfo entry(String name) {
        for (EntryInfo entry : entries) {
            if (entry.name().equals(name)) {
                return entry;
            }
        }
        return null;
    }

    /** 读取条目并强制单条目限额;超过限额抛 IOException. */
    public byte[] read(String name, long maxBytes) throws IOException {
        Objects.requireNonNull(name, "name");
        if (maxBytes < 0 || maxBytes > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("maxBytes 超出 byte[] 上限: " + maxBytes);
        }
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) {
            throw new IOException("APK 条目不存在: " + name);
        }
        if (entry.isDirectory()) {
            throw new IOException("不能读取目录条目: " + name);
        }
        long declared = entry.getSize();
        if (declared > maxBytes) {
            throw new IOException("APK 条目超过限额: " + name + " (" + declared + " bytes)");
        }
        try (InputStream in = zip.getInputStream(entry)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[READ_BUFFER];
            long total = 0;
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                total += read;
                if (total > maxBytes) {
                    throw new IOException("APK 条目实际大小超过限额: " + name);
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    @Override
    public void close() throws IOException {
        zip.close();
    }

    /** APK 中的单个条目摘要. */
    public record EntryInfo(String name, long size, boolean directory) {

        public EntryInfo {
            name = Objects.requireNonNullElse(name, "");
        }
    }
}
