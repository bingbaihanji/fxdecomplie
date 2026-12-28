package com.bingbaihanji.soka.service.export;

import com.bingbaihanji.soka.model.export.ExportConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/**
 * 目录导出写入器:逐项写文件,冲突策略由文件系统状态决定.
 *
 * @author bingbaihanji
 * @date 2026-10-29
 */
final class DirExportSink implements ExportSink {

    // OVERWRITE 可覆盖磁盘旧文件, 但不能用同批次的第二份源码静默覆盖第一份.
    private final Set<Path> writtenSources = new HashSet<>();

    private final Path outputDir;

    private final ExportConfig.ConflictPolicy conflictPolicy;

    DirExportSink(Path outputPath, ExportConfig.ConflictPolicy conflictPolicy) throws IOException {
        this.outputDir = outputPath.toAbsolutePath().normalize();
        this.conflictPolicy = conflictPolicy;
        Files.createDirectories(outputDir);
    }

    @Override
    public boolean write(ExportService.ExportContent content) throws IOException {
        Path target;
        try {
            target = ExportWriter.resolveSafeOutputPath(outputDir, content.relativePath());
            target = ExportConflictResolver.applyDirConflictPolicy(target, conflictPolicy);
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw new UnsafeExportPathException(e.getMessage(), e);
        }
        if (target == null) {
            return false;
        }
        boolean track = conflictPolicy == ExportConfig.ConflictPolicy.OVERWRITE
                && ExportConflictResolver.extension(target.getFileName().toString()).equalsIgnoreCase(".java");
        if (track && writtenSources.contains(target)) {
            throw new IOException("同批源码导出路径冲突: " + content.relativePath());
        }
        try {
            Files.write(target, content.bytes());
            if (track) {
                writtenSources.add(target);
            }
        } catch (IOException e) {
            try {
                Files.deleteIfExists(target);
            } catch (IOException ignored) {
            }
            throw e;
        }
        return true;
    }

    @Override
    public void close() {
        // 目录写入无需关闭资源
    }
}
