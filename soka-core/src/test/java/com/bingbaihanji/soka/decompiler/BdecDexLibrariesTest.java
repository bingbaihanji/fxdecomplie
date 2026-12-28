package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.bdec.dex.DexClassPath;
import com.bingbaihanji.soka.model.android.ApkInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** 不依赖开发机安装的 SDK, 用受控归档验证版本选择和索引失效. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class BdecDexLibrariesTest {
    @Test
    void preferCompilePlatformAndInvalidateChangedLibraries(@TempDir Path root) throws Exception {
        var sdk = System.getProperty("bdec.android.sdk");
        var extra = System.getProperty("bdec.dex.libraries");
        try {
            System.setProperty("bdec.android.sdk", root.toString());
            System.clearProperty("bdec.dex.libraries");
            var jar = Files.createDirectories(root.resolve("platforms/android-91")).resolve("android.jar");
            try (var stream = new ZipOutputStream(Files.newOutputStream(jar))) {
                String name = ApkInfo.class.getName().replace('.', '/') + ".class";
                stream.putNextEntry(new ZipEntry(name));
                try (var input = ApkInfo.class.getResourceAsStream("/" + name)) {
                    input.transferTo(stream);
                }
            }
            var info = Optional.of(new ApkInfo(null, null, 0, null, 90, 91, null, null, null,
                    null, null, null, 0, null, null));
            var first = BdecDexLibraries.resolve(info);
            assertNotSame(DexClassPath.empty(), first);
            assertSame(first, BdecDexLibraries.resolve(info));
            Files.setLastModifiedTime(jar, FileTime.fromMillis(1_000_000));
            var second = BdecDexLibraries.resolve(info);
            assertNotSame(first, second);
            var lib = Files.move(jar, root.resolve("external.jar"));
            assertSame(DexClassPath.empty(), BdecDexLibraries.resolve(info));
            System.setProperty("bdec.dex.libraries", lib.toString());
            assertNotSame(DexClassPath.empty(), BdecDexLibraries.resolve(info));
            Files.writeString(lib, "invalid");
            assertThrows(UncheckedIOException.class, () -> BdecDexLibraries.resolve(info));
            System.setProperty("bdec.dex.libraries", "relative.jar");
            assertThrows(IllegalArgumentException.class, () -> BdecDexLibraries.resolve(info));
        } finally {
            restore("bdec.android.sdk", sdk);
            restore("bdec.dex.libraries", extra);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
