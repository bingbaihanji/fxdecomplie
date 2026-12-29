package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.bdec.dex.AndroidSdk;
import com.bingbaihanji.bdec.dex.DexClassPath;
import com.bingbaihanji.soka.model.android.ApkInfo;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.regex.Pattern;

/** 只读取本机 SDK 和用户明确指定的外部库. 不从 APK 内容解析文件系统路径. */
final class BdecDexLibraries {
    /** 外部声明的文件身份. */
    record Archive(Path path, long size, FileTime modified) {}
    /** 已经完整解析的类型索引快照. */
    private record Snapshot(List<Archive> archives, DexClassPath index) {}

    // 只保留最近一份声明快照, 不持有工作区, DEX 字节或 ZIP 句柄.
    private static Snapshot recent;

    private BdecDexLibraries() {
        throw new AssertionError();
    }

    // 有编译版本时不向上猜测 API. 没有清单信息的独立 DEX 才选本机最新稳定平台.
    static List<Path> paths(Optional<ApkInfo> info) {
        int api = info.map(ApkInfo::compileSdk).or(() -> info.map(ApkInfo::targetSdk)).orElse(0);
        var paths = new LinkedHashSet<Path>();
        AndroidSdk.platform(api).ifPresent(paths::add);
        String extra = System.getProperty("bdec.dex.libraries", "");
        for (String value : extra.split(Pattern.quote(File.pathSeparator))) {
            if (!value.isBlank()) {
                Path path = Path.of(value.strip());
                if (!path.isAbsolute()) {
                    throw new IllegalArgumentException("外部库必须使用绝对路径");
                }
                paths.add(path.normalize());
            }
        }
        return List.copyOf(paths);
    }

    // 整类与方法片段共用相同的平台及外部库选择规则.
    static DexClassPath resolve(Optional<ApkInfo> info) {
        return resolve(paths(info));
    }

    // 原生分析与复编必须基于同一组选定的路径.
    static DexClassPath resolve(List<Path> paths) {
        try {
            return paths.isEmpty() ? DexClassPath.empty() : load(paths);
        } catch (IOException failure) {
            // 缺少可选 SDK 时沿用原路径, 但已选中的归档损坏时不能绕过成员校验.
            throw new UncheckedIOException(failure);
        }
    }

    // 整类和 CFG 共享首次扫描, 中断或文件变化时不发布半成品.
    private static synchronized DexClassPath load(List<Path> paths) throws IOException {
        var archives = stamps(paths);
        if (recent != null && recent.archives().equals(archives)) {
            return recent.index();
        }
        var index = DexClassPath.of(paths);
        if (!archives.equals(stamps(paths))) {
            throw new IOException("构建 DEX 声明索引时外部库已变化");
        }
        recent = new Snapshot(archives, index);
        return index;
    }

    // 文件时间或大小变化时不再复用旧的声明与源码.
    static List<Archive> stamps(List<Path> paths) throws IOException {
        var result = new ArrayList<Archive>();
        for (Path path : paths) {
            if (Thread.currentThread().isInterrupted()) {
                throw new CancellationException();
            }
            var attributes = Files.readAttributes(path, BasicFileAttributes.class);
            if (!attributes.isRegularFile()) {
                throw new IOException("DEX 外部库不是普通文件: " + path);
            }
            result.add(new Archive(path, attributes.size(), attributes.lastModifiedTime()));
        }
        return List.copyOf(result);
    }
}
