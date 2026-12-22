package com.bingbaihanji.fxdecomplie.service.android;

import com.bingbaihanji.fxdecomplie.util.io.ByteUtils;
import com.bingbaihanji.fxdecomplie.service.cache.DexConversionCache;
import com.googlecode.d2j.Method;
import com.googlecode.d2j.dex.BaseDexExceptionHandler;
import com.googlecode.d2j.dex.Dex2jar;
import com.googlecode.d2j.dex.DexExceptionHandler;
import com.googlecode.d2j.node.DexMethodNode;
import org.objectweb.asm.MethodVisitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 按 DEX 单飞转换，一个 DEX 只生成一个 class 缓存 ZIP.
 *
 * @author bingbaihanji
 */
public final class DexConversionService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DexConversionService.class);

    private static final int MAX_CONCURRENT = 2;

    /** 进程级转换并发上限，避免多个 APK 工作区同时展开大 DEX. */
    private static final Semaphore PROCESS_CONCURRENCY = new Semaphore(MAX_CONCURRENT, true);

    private static final long ACQUIRE_TIMEOUT_SECONDS = 30;

    private static final long AWAIT_TIMEOUT_MINUTES = 5;

    /** DEX 缓存配额清理的最小间隔(60 秒),避免每次转换都全量遍历缓存目录. */
    private static final long CLEANUP_INTERVAL_MILLIS = 60_000L;

    private static final AtomicLong LAST_CLEANUP_MILLIS = new AtomicLong();

    /** 进程级共享预转换线程池，避免每个 APK 工作区各自创建 2 个线程. */
    private static final ExecutorService PREFETCH_EXECUTOR = Executors.newFixedThreadPool(
            MAX_CONCURRENT,
            runnable -> {
                Thread thread = new Thread(runnable, "dex2jar-prefetch");
                thread.setDaemon(true);
                return thread;
            });

    private final ConcurrentHashMap<String, CompletableFuture<Path>> inFlight =
            new ConcurrentHashMap<>();

    private final DexExceptionHandler exceptionHandler = new LoggingDexExceptionHandler();

    private volatile boolean closed;

    public DexConversionService() {
        DexConversionCache.cleanup();
    }

    /** 同步等待或执行转换，同一 workspace + dex 只转换一次. */
    public Path convert(String workspaceId, DexSource source) throws IOException {
        if (closed) {
            throw new IOException("DEX 转换服务已关闭");
        }
        String key = workspaceId + "|" + source.sha256();
        CompletableFuture<Path> existing = inFlight.get(key);
        if (existing != null) {
            return await(existing);
        }
        CompletableFuture<Path> future = new CompletableFuture<>();
        CompletableFuture<Path> raced = inFlight.putIfAbsent(key, future);
        if (raced != null) {
            return await(raced);
        }
        boolean acquired = false;
        try {
            boolean permit;
            try {
                permit = PROCESS_CONCURRENCY.tryAcquire(
                        ACQUIRE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("等待 DEX 转换许可被中断", e);
            }
            if (!permit) {
                throw new IOException("DEX 转换并发已满，请稍后重试");
            }
            acquired = true;
            Path result = convertNow(workspaceId, source);
            future.complete(result);
            return result;
        } catch (IOException e) {
            future.completeExceptionally(e);
            throw e;
        } catch (RuntimeException | Error e) {
            future.completeExceptionally(e);
            throw e;
        } finally {
            if (acquired) {
                PROCESS_CONCURRENCY.release();
            }
            inFlight.remove(key, future);
        }
    }

    /** 后台预转换，不阻塞调用方. */
    public void prefetch(String workspaceId, DexSource source) {
        if (closed) {
            return;
        }
        try {
            PREFETCH_EXECUTOR.execute(() -> {
                try {
                    convert(workspaceId, source);
                } catch (IOException | RuntimeException e) {
                    log.debug("DEX 预转换失败: {}", source.input().entryName(), e);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.debug("DEX 预转换任务被拒绝: {}", source.input().entryName(), e);
        }
    }

    /** 应用退出时关闭共享预转换线程池. */
    public static void shutdownExecutor() {
        PREFETCH_EXECUTOR.shutdownNow();
    }

    /** 节流执行 DEX 缓存配额清理:首次执行,60 秒内不重复全量遍历;失败同样计入间隔. */
    private static void cleanupCacheThrottled() {
        long now = System.currentTimeMillis();
        long last = LAST_CLEANUP_MILLIS.get();
        if (last != 0 && now - last < CLEANUP_INTERVAL_MILLIS) {
            return;
        }
        if (!LAST_CLEANUP_MILLIS.compareAndSet(last, now)) {
            return;
        }
        DexConversionCache.cleanup();
    }

    private Path convertNow(String workspaceId, DexSource source) throws IOException {
        Path target = DexConversionCache.path(workspaceId, source.sha256());
        if (isUsableCache(target)) {
            return target;
        }
        Files.deleteIfExists(target);
        cleanupCacheThrottled();
        byte[] bytes = source.input().source().read();
        if (bytes == null || bytes.length == 0) {
            throw new IOException("DEX 内容为空: " + source.input().entryName());
        }
        if (bytes.length > ApkLimits.MAX_DEX_BYTES) {
            throw new IOException("DEX 超过限额: " + source.input().entryName()
                    + " (" + bytes.length + " bytes)");
        }
        String actual = ByteUtils.sha256Hex(bytes);
        if (!actual.equals(source.sha256())) {
            throw new IOException("DEX 内容在打开后发生变化: " + source.input().entryName());
        }
        Files.createDirectories(target.getParent());
        Path temp = Files.createTempFile(target.getParent(), "dex-", ".zip");
        try {
            Dex2jar.from(bytes)
                    .skipDebug(false)
                    .dontSanitizeNames(true)
                    .withExceptionHandler(exceptionHandler)
                    .to(temp);
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("DEX 转换被中断: " + source.input().entryName());
            }
            if (!hasClassEntries(temp)) {
                throw new IOException("DEX 转换结果为空: " + source.input().entryName());
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.deleteIfExists(target);
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return target;
        } catch (IOException | RuntimeException | Error e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException deleteError) {
                e.addSuppressed(deleteError);
            }
            throw e;
        }
    }

    private static boolean isUsableCache(Path target) {
        try {
            return Files.isRegularFile(target) && Files.size(target) > 0
                    && hasClassEntries(target);
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean hasClassEntries(Path zipPath) {
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.isDirectory() && entry.getName().endsWith(".class")) {
                    return true;
                }
            }
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    private static Path await(CompletableFuture<Path> future) throws IOException {
        try {
            return future.get(AWAIT_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("等待 DEX 转换被中断", e);
        } catch (TimeoutException e) {
            throw new IOException("等待 DEX 转换超时", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IOException(cause.getMessage() == null
                    ? cause.getClass().getSimpleName() : cause.getMessage(), cause);
        }
    }

    @Override
    public void close() {
        closed = true;
        for (CompletableFuture<Path> future : inFlight.values()) {
            future.completeExceptionally(new IOException("DEX 转换服务已关闭"));
        }
        inFlight.clear();
    }

    private static final class LoggingDexExceptionHandler extends BaseDexExceptionHandler {

        @Override
        public void handleFileException(Exception e) {
            log.warn("DEX 文件转换异常", e);
        }

        @Override
        public void handleMethodTranslateException(Method method, DexMethodNode methodNode,
                                                   MethodVisitor mv, Exception e) {
            log.warn("DEX 方法转换异常: {}{}", method == null ? "" : method.getName(),
                    method == null ? "" : method.getDesc(), e);
            super.handleMethodTranslateException(method, methodNode, mv, e);
        }
    }
}
