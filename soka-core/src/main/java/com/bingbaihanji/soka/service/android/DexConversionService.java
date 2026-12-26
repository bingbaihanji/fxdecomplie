package com.bingbaihanji.soka.service.android;

import com.bingbaihanji.soka.service.cache.DexConversionCache;
import com.googlecode.d2j.Method;
import com.googlecode.d2j.dex.BaseDexExceptionHandler;
import com.googlecode.d2j.dex.Dex2jar;
import com.bingbaihanji.soka.service.cache.CacheLayout;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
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

    /** 不完整产物只在当前工作区复用, 关闭时删除, 不写入持久化转换缓存. */
    private final Map<String, Partial> partials = new ConcurrentHashMap<>();

    // 失败信息只保留到下一次成功重试或工作区关闭.
    private final Map<String, String> failures = new ConcurrentHashMap<>();

    private record Partial(Path path, Set<String> failedClasses, String warning) { }

    /** 返回当前工作区内按 DEX 隔离的转换诊断. */
    public java.util.List<String> warnings() {
        return java.util.stream.Stream.concat(partials.values().stream().map(Partial::warning),
                failures.values().stream()).sorted().toList();
    }

    /** 不把 dex2jar 为失败方法写入的占位抛异常代码当成真实源码. */
    void checkClass(String workspaceId, DexSource source, String name) throws IOException {
        Partial partial = partials.get(workspaceId + "|" + source.sha256());
        if (partial != null && partial.failedClasses().contains("L" + name + ";")) {
            throw new IOException(partial.warning() + ": " + name);
        }
    }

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
            if (closed) {
                throw new IOException("DEX 转换服务已关闭");
            }
            Path result = convertNow(workspaceId, source);
            failures.remove(key);
            future.complete(result);
            return result;
        } catch (IOException | RuntimeException e) {
            synchronized (this) {
                if (!closed && !Thread.currentThread().isInterrupted()) {
                    failures.put(key, "DEX conversion failed: " + source.input().entryName()
                            + " (" + e.getClass().getSimpleName() + ")");
                }
            }
            future.completeExceptionally(e);
            throw e;
        } catch (Error e) {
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
        String key = workspaceId + "|" + source.sha256();
        Partial partial = partials.get(key);
        if (partial != null) {
            return partial.path();
        }
        Path target = DexConversionCache.path(workspaceId, source.sha256());
        if (isUsableCache(target, source.classCount())) {
            return target;
        }
        Files.deleteIfExists(target);
        cleanupCacheThrottled();
        byte[] bytes = source.readVerified();
        Files.createDirectories(target.getParent());
        Path temporary = CacheLayout.cacheRoot().resolve("tmp");
        Files.createDirectories(temporary);
        Path temp = Files.createTempFile(temporary, "dex-", ".zip");
        var exceptionHandler = new LoggingDexExceptionHandler();
        try {
            Dex2jar.from(bytes)
                    .skipDebug(false)
                    .dontSanitizeNames(true)
                    .withExceptionHandler(exceptionHandler)
                    .to(temp);
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("DEX 转换被中断: " + source.input().entryName());
            }
            int converted = countClasses(temp);
            if (converted == 0) {
                throw new IOException("DEX 转换结果为空: " + source.input().entryName());
            }
            if (converted != source.classCount() || exceptionHandler.errors.get() != 0) {
                String warning = "DEX partial: " + source.input().entryName() + ", classes=" + converted + "/"
                        + source.classCount() + ", errors=" + exceptionHandler.errors.get();
                log.warn("{}", warning);
                synchronized (this) {
                    if (closed) {
                        throw new IOException("DEX 转换服务已关闭");
                    }
                    partials.put(key, new Partial(temp, Set.copyOf(exceptionHandler.failedClasses), warning));
                }
                return temp;
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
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

    /** 完整转换必须覆盖该 DEX 的全部类. */
    private static boolean isUsableCache(Path target, int expected) {
        try {
            return expected > 0 && Files.isRegularFile(target) && countClasses(target) == expected;
        } catch (IOException e) {
            log.debug("DEX 缓存不可读: {}", target, e);
            return false;
        }
    }

    private static int countClasses(Path zipPath) throws IOException {
        try (ZipFile zip = new ZipFile(zipPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            int count = 0;
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.isDirectory() && entry.getName().endsWith(".class") && entry.getSize() > 0) {
                    count++;
                }
            }
            return count;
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
    public synchronized void close() {
        closed = true;
        for (CompletableFuture<Path> future : inFlight.values()) {
            future.completeExceptionally(new IOException("DEX 转换服务已关闭"));
        }
        inFlight.clear();
        for (var partial : partials.values()) {
            try {
                Files.deleteIfExists(partial.path());
            } catch (IOException e) {
                log.warn("删除临时 DEX 转换产物失败: {}", partial.path(), e);
            }
        }
        partials.clear();
        failures.clear();
    }

    private static final class LoggingDexExceptionHandler extends BaseDexExceptionHandler {

        private final AtomicInteger errors = new AtomicInteger();
        private final Set<String> failedClasses = ConcurrentHashMap.newKeySet();

        @Override
        public void handleFileException(Exception e) {
            errors.incrementAndGet();
            log.warn("DEX 文件转换异常", e);
        }

        @Override
        public void handleMethodTranslateException(Method method, DexMethodNode methodNode,
                                                   MethodVisitor mv, Exception e) {
            errors.incrementAndGet();
            if (method != null && method.getOwner() != null) {
                failedClasses.add(method.getOwner());
            }
            log.warn("DEX 方法转换异常: {}{}", method == null ? "" : method.getName(),
                    method == null ? "" : method.getDesc(), e);
            super.handleMethodTranslateException(method, methodNode, mv, e);
        }
    }
}
