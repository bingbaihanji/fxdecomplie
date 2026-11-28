package com.bingbaihanji.fxdecomplie.service.android;

import com.bingbaihanji.fxdecomplie.util.io.ByteUtils;
import com.googlecode.d2j.Method;
import com.googlecode.d2j.dex.BaseDexExceptionHandler;
import com.googlecode.d2j.dex.Dex2jar;
import com.googlecode.d2j.dex.DexExceptionHandler;
import com.googlecode.d2j.node.DexMethodNode;
import org.objectweb.asm.MethodVisitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 按 DEX 单飞转换：一个 DEX 只生成一个 class 缓存 ZIP.
 *
 * @author bingbaihanji
 */
public final class DexConversionService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(DexConversionService.class);

    private static final int MAX_CONCURRENT = 2;

    private final ExecutorService executor = Executors.newFixedThreadPool(
            MAX_CONCURRENT,
            runnable -> {
                Thread thread = new Thread(runnable, "dex2jar-converter");
                thread.setDaemon(true);
                return thread;
            });

    private final ConcurrentHashMap<String, CompletableFuture<Path>> inFlight =
            new ConcurrentHashMap<>();

    private final DexExceptionHandler exceptionHandler = new LoggingDexExceptionHandler();

    public DexConversionService() {
        DexConversionCache.cleanup();
    }

    /** 同步等待或执行转换；同一 workspace + dex 只转换一次. */
    public Path convert(String workspaceId, DexSource source) throws IOException {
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
        try {
            Path result = convertNow(workspaceId, source);
            future.complete(result);
            return result;
        } catch (IOException | RuntimeException e) {
            future.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(key, future);
        }
    }

    /** 后台预转换，不阻塞调用方. */
    public void prefetch(String workspaceId, DexSource source) {
        executor.execute(() -> {
            try {
                convert(workspaceId, source);
            } catch (IOException | RuntimeException e) {
                log.debug("DEX 预转换失败: {}", source.input().entryName(), e);
            }
        });
    }

    private Path convertNow(String workspaceId, DexSource source) throws IOException {
        Path target = DexConversionCache.path(workspaceId, source.sha256());
        if (Files.isRegularFile(target) && Files.size(target) > 0) {
            return target;
        }
        DexConversionCache.cleanup();
        byte[] bytes = source.input().source().read();
        if (bytes == null || bytes.length == 0) {
            throw new IOException("DEX 内容为空: " + source.input().entryName());
        }
        if (bytes.length > ApkLimits.MAX_DEX_BYTES) {
            throw new IOException("DEX 超过限额: " + source.input().entryName());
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
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return target;
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
    }

    private static Path await(CompletableFuture<Path> future) throws IOException {
        try {
            return future.join();
        } catch (CompletionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof IOException io) {
                throw io;
            }
            throw new IOException(cause.getMessage() == null
                    ? cause.getClass().getSimpleName() : cause.getMessage(), cause);
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
        try {
            executor.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
