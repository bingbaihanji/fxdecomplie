package com.bingbaihanji.fxdecomplie.service.android;

import com.bingbaihanji.fxdecomplie.service.CacheLayout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * DEX 转换缓存路径与配额清理.
 *
 * @author bingbaihanji
 */
public final class DexConversionCache {

    private static final Logger log = LoggerFactory.getLogger(DexConversionCache.class);

    private static final long MAX_BYTES = 512L * 1024 * 1024;

    private static final long TARGET_BYTES = MAX_BYTES * 7 / 10;

    public static final String CONVERTER_VERSION = "dex2jar-2.4.28-v1";

    private DexConversionCache() {
        throw new AssertionError("utility class");
    }

    public static Path path(String workspaceId, String dexSha256) {
        return CacheLayout.dexPath(CONVERTER_VERSION, workspaceId, dexSha256);
    }

    /** 按 mtime 清理到 70% 配额;失败只记录日志. */
    public static void cleanup() {
        Path root = CacheLayout.dexDir();
        if (!Files.isDirectory(root)) {
            return;
        }
        List<Path> files = new ArrayList<>();
        long total = 0;
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path path : stream.filter(Files::isRegularFile).toList()) {
                files.add(path);
                total += Files.size(path);
            }
        } catch (IOException e) {
            log.debug("统计 DEX 缓存失败: {}", root, e);
            return;
        }
        if (total <= MAX_BYTES) {
            return;
        }
        files.sort(Comparator.comparing(DexConversionCache::lastModified));
        for (Path path : files) {
            if (total <= TARGET_BYTES) {
                break;
            }
            try {
                long size = Files.size(path);
                Files.deleteIfExists(path);
                total -= size;
            } catch (IOException e) {
                log.debug("删除 DEX 缓存失败: {}", path, e);
            }
        }
    }

    private static FileTime lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path);
        } catch (IOException e) {
            return FileTime.fromMillis(0);
        }
    }
}
