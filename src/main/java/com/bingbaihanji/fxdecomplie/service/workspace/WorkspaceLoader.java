package com.bingbaihanji.fxdecomplie.service.workspace;

import com.bingbaihanji.fxdecomplie.config.AppConfig;
import com.bingbaihanji.fxdecomplie.model.workspace.FileTreeModel;
import com.bingbaihanji.fxdecomplie.model.workspace.Workspace;
import com.bingbaihanji.fxdecomplie.model.workspace.WorkspaceIndex;
import com.bingbaihanji.fxdecomplie.model.workspace.WorkspaceKind;
import com.bingbaihanji.fxdecomplie.service.android.AndroidInputDetector;
import com.bingbaihanji.fxdecomplie.service.android.ApkWorkspaceLoader;
import com.bingbaihanji.fxdecomplie.service.android.DexWorkspaceLoader;
import com.bingbaihanji.fxdecomplie.service.discovery.ClassDiscoverer;
import com.bingbaihanji.fxdecomplie.service.discovery.FileTreeBuilder;
import com.bingbaihanji.fxdecomplie.service.task.BackgroundTasks;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * 工作区加载器处理文件发现 树构建和工作区创建流水线
 *
 * @author bingbaihanji
 * @date 2026-06-18
 */
public final class WorkspaceLoader {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceLoader.class);

    private WorkspaceLoader() {
        throw new AssertionError("utility class");
    }

    /**
     * 同步加载文件并创建工作区。
     *
     * <p>调用方负责在后台线程执行；本方法不做线程切换。</p>
     *
     * @param file 输入文件/目录
     * @return 已创建但索引为空的工作区
     * @throws IOException 文件不存在、不可读或扫描失败
     */
    public static Workspace load(File file) throws IOException {
        Objects.requireNonNull(file, "file");
        if (!file.exists()) {
            throw new IOException("File not found: " + file.getAbsolutePath());
        }
        if (!file.canRead()) {
            throw new IOException("File is not readable: " + file.getAbsolutePath());
        }
        String name = file.getName();
        long loadStart = System.currentTimeMillis();
        String contentStamp = computeContentStamp(file);
        if (AndroidInputDetector.isDex(file)) {
            Workspace workspace = DexWorkspaceLoader.load(file, contentStamp);
            log.info("DEX 工作区创建完成: {} ({}ms)",
                    name, System.currentTimeMillis() - loadStart);
            return workspace;
        }
        if (AndroidInputDetector.isApk(file)) {
            Workspace workspace = ApkWorkspaceLoader.load(file, contentStamp);
            log.info("APK 工作区创建完成: {} ({}ms)",
                    name, System.currentTimeMillis() - loadStart);
            return workspace;
        }
        var entries = ClassDiscoverer.discover(file);
        FileTreeModel treeRoot = FileTreeBuilder.build(name, entries);
        boolean isArchive = isArchiveFile(file);
        WorkspaceKind kind = isArchive ? WorkspaceKind.ARCHIVE
                : (file.isDirectory() ? WorkspaceKind.DIRECTORY : WorkspaceKind.CLASS_FILE);
        Workspace workspace = new Workspace(name, file, treeRoot, isArchive,
                WorkspaceIndex.EMPTY, contentStamp, kind, null, List.of());
        log.info("工作区创建完成: {} (archive={}, entries={}, {}ms)", name, isArchive,
                entries.size(), System.currentTimeMillis() - loadStart);
        return workspace;
    }

    /**
     * 加载文件并创建工作区(在后台线程上调用)
     *
     * @param file       输入文件/目录
     * @param config     应用配置,用于记录最近文件
     * @param uiExecutor UI 线程执行器(如 Platform::runLater),回调通过它切回 UI 线程
     * @param onSuccess  工作区创建成功回调(在 UI 线程上调用)
     * @param onError    加载失败回调(在 UI 线程上调用)
     */
    public static void loadAsync(File file, AppConfig config, Executor uiExecutor,
                                 Consumer<Workspace> onSuccess,
                                 Consumer<String> onError) {
        if (file == null) {
            notifyError(uiExecutor, onError, "File is null");
            return;
        }
        if (!file.exists()) {
            notifyError(uiExecutor, onError, "File not found: " + file.getAbsolutePath());
            return;
        }
        if (!file.canRead()) {
            notifyError(uiExecutor, onError, "File is not readable: " + file.getAbsolutePath());
            return;
        }
        String name = file.getName();
        log.info("开始加载文件: {} ({}), isDir={}", file.getAbsolutePath(),
                file.length(), file.isDirectory());
        long loadStart = System.currentTimeMillis();
        BackgroundTasks.run(BackgroundTasks.PoolType.IO, "FileLoader-" + name, () -> {
            try {
                // ---- 扫描、建树、创建工作区 ----
                Workspace workspace = load(file);
                long totalElapsed = System.currentTimeMillis() - loadStart;
                log.info("文件加载完成: {} ({}ms)", name, totalElapsed);
                // ---- 在 UI 线程上通知 UI(完整索引由控制器在打开后预热) ----
                uiExecutor.execute(() -> {
                    try {
                        if (onSuccess != null) {
                            onSuccess.accept(workspace);
                        }
                        if (config != null) {
                            config.addRecentFile(file.getAbsolutePath());
                        }
                    } catch (RuntimeException callbackError) {
                        log.error("工作区加载成功回调失败: {}", file.getAbsolutePath(), callbackError);
                        workspace.close();
                        if (onError != null) {
                            onError.accept(callbackError.getMessage() != null
                                    ? callbackError.getMessage()
                                    : callbackError.getClass().getSimpleName());
                        }
                    }
                });
            } catch (Exception e) {
                long totalElapsed = System.currentTimeMillis() - loadStart;
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                log.error("文件加载失败: {} ({}ms): {}", file.getAbsolutePath(), totalElapsed, msg, e);
                notifyError(uiExecutor, onError, msg);
            } catch (Error e) {
                // OOM / StackOverflow 等致命错误:通知 UI 后重新抛出以保留原始语义
                log.error("文件加载致命错误: {}: {}", file.getAbsolutePath(),
                        e.getClass().getSimpleName(), e);
                notifyError(uiExecutor, onError, "Fatal: " + e.getClass().getSimpleName());
                throw e;
            }
        }, rejected -> notifyError(uiExecutor, onError, "Loading queue is full"));
    }

    private static void notifyError(Executor uiExecutor, Consumer<String> onError, String message) {
        if (onError == null) {
            return;
        }
        Executor executor = uiExecutor == null ? Runnable::run : uiExecutor;
        executor.execute(() -> onError.accept(message));
    }

    /** 判断文件是否为归档文件(JAR/ZIP),验证扩展名 + 文件头 ZIP 魔数 */
    private static boolean isArchiveFile(File file) {
        String name = file.getName().toLowerCase();
        if (!name.endsWith(".jar") && !name.endsWith(".zip")
                && !name.endsWith(".apk")) {
            return false;
        }
        // 验证文件头是否为 ZIP 格式(PK\x03\x04),避免把伪装成 .jar 的普通文件当作归档
        try (var in = new java.io.FileInputStream(file)) {
            byte[] header = new byte[4];
            return in.read(header) == 4
                    && header[0] == 0x50 && header[1] == 0x4B
                    && header[2] == 0x03 && header[3] == 0x04;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * 计算文件/目录的内容指纹,用于检测工作区内容是否变更
     * 文件:基于 lastModified + 文件大小 目录:遍历所有文件取最大修改时间 总大小 文件计数
     */
    private static String computeContentStamp(File file) throws IOException {
        if (!file.isDirectory()) {
            return file.lastModified() + "_" + file.length();
        }
        Path root = file.toPath();
        long[] values = new long[3]; // max mtime, total size, file count
        try (Stream<Path> stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile).forEach(path -> {
                try {
                    BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
                    values[0] = Math.max(values[0], attrs.lastModifiedTime().toMillis());
                    values[1] += attrs.size();
                    values[2]++;
                } catch (IOException e) {
                    log.debug("计算工作区内容指纹时跳过文件: {}", path, e);
                }
            });
        }
        return values[0] + "_" + values[1] + "_" + values[2];
    }
}
