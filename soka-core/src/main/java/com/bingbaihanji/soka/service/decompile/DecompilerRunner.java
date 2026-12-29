package com.bingbaihanji.soka.service.decompile;

import com.bingbaihanji.soka.api.decompiler.DecompilerContext;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.bytecode.MethodFlow;
import com.bingbaihanji.soka.decompiler.BdecDecompiler;
import com.bingbaihanji.soka.decompiler.DecompileOutcome;
import com.bingbaihanji.soka.decompiler.DecompilerFactory;
import com.bingbaihanji.soka.decompiler.FailureKind;
import com.bingbaihanji.soka.model.comment.CommentScope;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.DexInstructionOrigins;
import com.bingbaihanji.soka.service.archive.WorkspaceByteReader;
import com.bingbaihanji.soka.service.task.BackgroundTasks;
import com.bingbaihanji.soka.util.cache.LruCache;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * 共享的带保护的反编译运行器,用于标签页 全文搜索和导出
 *
 * <h3>整体流水线</h3>
 * <ol>
 *   <li><b>提交</b> — 调用方通过 {@link #decompileWithTimeout} 提交反编译请求</li>
 *   <li><b>执行</b> — 在线程池中运行 {@link #decompileWithFallback}:
 *     <ol type="a">
 *       <li>首选引擎反编译 → 成功则返回</li>
 *       <li>引擎抛异常或返回失败文本 → 按 VF→CFR→Procyon→JD 顺序回退</li>
 *     </ol>
 *   </li>
 *   <li><b>超时保护</b> — 30s 超时中断,连续超时 3 次重建线程池丢弃僵死线程</li>
 *   <li><b>上下文清理</b> — finally 块或异常路径中关闭 DecompilerContext</li>
 * </ol>
 *
 * <h3>线程模型</h3>
 * 使用独立线程池(并发数为 CPU 核数的一半,限制在 2-8,队列容量为并发数的 4 倍),
 * 与 BackgroundTasks 主线程池隔离,避免反编译任务(CPU/IO 密集)阻塞索引和搜索等短任务
 */
public final class DecompilerRunner {

    private static final Logger log = LoggerFactory.getLogger(DecompilerRunner.class);

    private static final int TIMEOUT_SECONDS = 30;

    /** 连续超时阈值:超过后重建线程池以丢弃可能僵死的线程 */
    private static final int CONSECUTIVE_TIMEOUT_THRESHOLD = 3;

    private static final int MAX_DECOMPILER_THREADS = Math.max(2, Math.min(8,
            Runtime.getRuntime().availableProcessors() / 2));

    private static final AtomicInteger THREAD_ID = new AtomicInteger();

    private static final AtomicInteger consecutiveTimeouts = new AtomicInteger();

    private static volatile ThreadPoolExecutor executor = createExecutor();

    private DecompilerRunner() {
        throw new AssertionError("utility class");
    }

    private static ThreadPoolExecutor createExecutor() {
        ThreadPoolExecutor ex = new ThreadPoolExecutor(
                MAX_DECOMPILER_THREADS,
                MAX_DECOMPILER_THREADS,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(MAX_DECOMPILER_THREADS * 4),
                r -> {
                    Thread t = new Thread(r,
                            "decompiler-" + THREAD_ID.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
        ex.allowCoreThreadTimeOut(true);
        return ex;
    }

    /** @return 当前反编译线程池的并发数 */
    public static int decompilerThreads() {
        return MAX_DECOMPILER_THREADS;
    }

    /** 反编译成功时重置超时计数器(与 maybeRebuildExecutor 互斥) */
    static synchronized void resetTimeoutCounter() {
        consecutiveTimeouts.set(0);
    }

    /**
     * 条件性重建线程池仅在连续超时计数达到阈值时执行,检查和重置均在内
     * 部锁保护下原子完成,避免多线程竞态导致双重重建或阈值检查被绕过
     *
     * @return true 表示线程池已被重建
     */
    static synchronized boolean maybeRebuildExecutor() {
        int timeouts = consecutiveTimeouts.incrementAndGet();
        if (timeouts < CONSECUTIVE_TIMEOUT_THRESHOLD) {
            return false;
        }
        ThreadPoolExecutor old = executor;
        executor = createExecutor();
        old.shutdownNow();
        consecutiveTimeouts.set(0);
        log.info("检测到 {} 次连续超时,已重建反编译线程池", CONSECUTIVE_TIMEOUT_THRESHOLD);
        return true;
    }

    public static String decompileWithTimeout(String classFilePath, byte[] classBytes,
                                              DecompilerTypeEnum engine,
                                              DecompilerContext context) {
        return decompileWithTimeout(classFilePath, classBytes, engine, context, () -> true);
    }

    public static String decompileWithTimeout(String classFilePath, byte[] classBytes,
                                              DecompilerTypeEnum engine,
                                              DecompilerContext context,
                                              BooleanSupplier active) {
        return decompileWithTimeout(classFilePath, classBytes, engine, context,
                active, TIMEOUT_SECONDS);
    }

    /**
     * 批量反编译专用:不关闭 context,由调用方管理生命周期
     */
    public static String decompileWithTimeoutNoClose(String classFilePath, byte[] classBytes,
                                                     DecompilerTypeEnum engine,
                                                     DecompilerContext context,
                                                     BooleanSupplier active) {
        return decompileWithTimeout(classFilePath, classBytes, engine, context,
                active, TIMEOUT_SECONDS, false);
    }

    public static String decompileWithTimeout(String classFilePath, byte[] classBytes,
                                              DecompilerTypeEnum engine,
                                              DecompilerContext context,
                                              BooleanSupplier active,
                                              int timeoutSeconds) {
        return decompileWithTimeout(classFilePath, classBytes, engine, context,
                active, timeoutSeconds, true);
    }

    /**
     * 带上下文生命周期控制的反编译方法
     *
     * @param closeContext 若为 false,调用方负责关闭 context(用于导出等批量场景)
     */
    public static String decompileWithTimeout(String classFilePath, byte[] classBytes,
                                              DecompilerTypeEnum engine,
                                              DecompilerContext context,
                                              BooleanSupplier active,
                                              int timeoutSeconds,
                                              boolean closeContext) {
        return run(classFilePath, classBytes, engine, context, active, timeoutSeconds, closeContext, false).text();
    }

    /** 统一执行反编译并保留真实引擎. 严格模式用于禁止跨引擎回退的对比任务. */
    public static DecompileOutcome run(String classFilePath, byte[] classBytes, DecompilerTypeEnum engine,
                                       DecompilerContext context, BooleanSupplier active, int timeoutSeconds,
                                       boolean closeContext, boolean strict) {
        return run(classFilePath, classBytes, engine, context, active, timeoutSeconds, closeContext, strict, null);
    }

    /** 原生 DEX 也使用同一超时, 取消和上下文关闭逻辑. */
    public static DecompileOutcome run(String classFilePath, byte[] classBytes, DecompilerTypeEnum engine,
                                        DecompilerContext context, BooleanSupplier active, int timeoutSeconds,
                                        boolean closeContext, boolean strict, DexDecompiler.Input dex) {
        if (strict && engine == null) {
            if (closeContext) {
                closeContext(context);
            }
            throw new IllegalArgumentException("严格反编译必须指定引擎");
        }
        if (classBytes == null && dex == null) {
            if (closeContext) {
                closeContext(context);
            }
            return new DecompileOutcome.Failure(engine, FailureKind.CLASS_NOT_FOUND,
                    failureOutput(classFilePath, "类字节码未找到"));
        }
        BooleanSupplier requestActive = active == null ? () -> true : active;
        if (!requestActive.getAsBoolean()) {
            if (closeContext) {
                closeContext(context);
            }
            throw new CancellationException("反编译请求已被替换");
        }

        log.debug("反编译开始: {} engine={}, timeout={}s", classFilePath, engine, timeoutSeconds);
        long decompileStart = System.currentTimeMillis();
        Future<DecompileOutcome> future = null;
        int timeout = Math.max(1, timeoutSeconds);
        // 排队期间取消时由调用方关闭, 已开始的任务只由工作线程关闭, 避免并发释放字节提供器.
        AtomicBoolean claimed = new AtomicBoolean();
        try {
            future = executor.submit(() -> {
                if (!claimed.compareAndSet(false, true)) {
                    throw new CancellationException("反编译请求已取消");
                }
                try {
                    if (dex != null) {
                        return decompileDex(classFilePath, classBytes, engine, context, strict, dex);
                    }
                    return decompileWithFallback(classFilePath, classBytes, engine, context, strict);
                } finally {
                    if (closeContext) {
                        closeContext(context);
                    }
                }
            });
            DecompileOutcome outcome = future.get(timeout, TimeUnit.SECONDS);
            if (!requestActive.getAsBoolean()) {
                throw new CancellationException("反编译请求已被替换");
            }
            // 反编译成功,重置连续超时计数器
            resetTimeoutCounter();
            long elapsed = System.currentTimeMillis() - decompileStart;
            boolean isFailure = outcome.isFailure();
            log.debug("反编译完成: {} engine={} ({}ms) failure={}", classFilePath, engine, elapsed, isFailure);
            return outcome;
        } catch (RejectedExecutionException e) {
            if (closeContext) {
                closeContext(context);
            }
            log.warn("反编译被拒绝(队列满): {} engine={}", classFilePath, engine);
            return new DecompileOutcome.Failure(engine, FailureKind.BUSY,
                    I18nUtil.getString("decompile.busy", classFilePath));
        } catch (TimeoutException e) {
            long elapsed = System.currentTimeMillis() - decompileStart;
            log.warn("反编译超时: {} engine={} ({}ms, timeout={}s)", classFilePath, engine,
                    elapsed, timeoutSeconds);
            future.cancel(true);
            if (closeContext && claimed.compareAndSet(false, true)) {
                closeContext(context);
            }
            // 连续超时超过阈值时重建线程池,丢弃可能僵死的守护线程
            boolean rebuilt = maybeRebuildExecutor();
            String message = I18nUtil.getString("decompile.timeout", classFilePath, timeout)
                    + "\n" + I18nUtil.getString("decompile.timeoutHint");
            if (rebuilt) {
                message += "\n" + I18nUtil.getString("decompile.busyRecovered");
            }
            return new DecompileOutcome.Failure(engine, FailureKind.TIMEOUT, message, e);
        } catch (InterruptedException e) {
            future.cancel(true);
            if (closeContext && claimed.compareAndSet(false, true)) {
                closeContext(context);
            }
            Thread.currentThread().interrupt();
            throw new RuntimeException("反编译被中断: " + classFilePath, e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof CancellationException || isInterruptRelated(cause)) {
                throw new CancellationException("反编译被取消: " + classFilePath);
            }
            return new DecompileOutcome.Failure(engine, FailureKind.ENGINE_ERROR,
                    failureOutput(classFilePath, cause.getMessage()), cause);
        }
    }

    public static DecompilerContext contextForWorkspace(Workspace workspace,
                                                        Map<String, String> options) {
        return contextForWorkspace(workspace, options, true);
    }

    // 严格对比不得读取或写入浏览快照.
    static DecompilerContext contextForWorkspace(Workspace workspace, Map<String, String> options, boolean cache) {
        if (workspace == null) {
            return DecompilerContext.withOptions(options);
        }
        WorkspaceClassPath classPath = new WorkspaceClassPath(workspace);
        var context = DecompilerContext.of(classPath::getClassBytes, options, classPath,
                CommentScope.workspaceHash(workspace));
        BdecDecompiler.bind(context, workspace, cache);
        return context;
    }

    /**
     * 瞬时失败(繁忙/超时),此类输出不应缓存,但提示用户可重试
     */
    public static boolean isTransientFailureOutput(String source) {
        if (source == null || source.isBlank()) {
            return true;
        }
        return DecompileOutcome.classify(source, null) instanceof DecompileOutcome.Failure failure
                && (failure.kind() == FailureKind.BUSY || failure.kind() == FailureKind.TIMEOUT);
    }

    /** 兼容仅持有展示文本的调用方 */
    public static boolean isFailureOutput(String source) {
        return DecompileOutcome.classify(source, null).isFailure();
    }

    /** 没有指定方法时只查询原生位置, 不触发转换. */
    public static Optional<DexDecompiler.SourceMap> dexSourceMap(Workspace workspace, String path,
                                                               DecompilerTypeEnum engine, Map<String, String> options) {
        return dexSourceMap(workspace, path, engine, options, null, null, null);
    }

    /** bdec 优先使用已验证的原生整类行表, 仅在回退路径重放 class 转换. */
    public static Optional<DexDecompiler.SourceMap> dexSourceMap(Workspace workspace, String path,
            DecompilerTypeEnum engine, Map<String, String> options, String owner, String key, MethodFlow flow) {
        Future<Optional<DexDecompiler.SourceMap>> work = null;
        try {
            if (DecompilerTypeEnum.BDEC.equals(engine) && workspace.kind().isAndroid()) {
                work = executor.submit(() -> {
                    // 与浏览使用同一查找顺序, 避免索引和虚拟节点返回不同依赖.
                    try (var context = contextForWorkspace(workspace, options)) {
                        var original = workspace.dexInput(path).orElseThrow();
                        var plugin = (DexDecompiler) DecompilerFactory.getDecompiler(engine);
                        var positions = plugin.sourceMap(path, original, context);
                        if (positions.isPresent() || flow == null) {
                            return positions;
                        }
                        var input = workspace.dexInput(owner).orElseThrow();
                        byte[] bytes = context.getClassBytes(owner);
                        var trace = DexInstructionOrigins.traceWithHandlers(input, owner, key, flow, bytes);
                        return BdecDecompiler.sourceMap(path, context, owner, key, trace.offsets()).map(trace::expand);
                    }
                });
            } else if (ClassSourceService.usesDex(workspace, engine)) {
                var input = workspace.dexInput(path).orElseThrow();
                var context = DecompilerContext.withOptions(options, CommentScope.workspaceHash(workspace));
                work = executor.submit(() -> {
                    var plugin = (DexDecompiler) DecompilerFactory.getDecompiler(engine);
                    return plugin.sourceMap(path, input, context);
                });
            } else {
                return Optional.empty();
            }
            return work.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception | LinkageError e) {
            log.debug("DEX 源码位置不可用: {}", path, e);
        } finally {
            if (work != null && !work.isDone()) {
                work.cancel(true);
            }
        }
        return Optional.empty();
    }

    // 原生失败时普通浏览可尝试转换后的 class. 严格对比与取消请求均禁止切换输入.
    private static DecompileOutcome decompileDex(String path, byte[] bytes, DecompilerTypeEnum engine,
                                                 DecompilerContext context, boolean strict, DexDecompiler.Input dex) {
        DecompilerContext input = context == null ? DecompilerContext.EMPTY : context;
        DecompileOutcome original;
        try {
            DexDecompiler plugin = (DexDecompiler) DecompilerFactory.getDecompiler(engine);
            original = DecompileOutcome.classify(plugin.decompileDex(path, dex, input), engine);
        } catch (RuntimeException | LinkageError ex) {
            if (isInterruptRelated(ex)) {
                throw new CancellationException("DEX 反编译已取消");
            }
            original = new DecompileOutcome.Failure(engine, FailureKind.ENGINE_ERROR,
                    failureOutput(path, ex.getMessage()), ex);
        }
        if (strict || original.isSuccess() || Thread.currentThread().isInterrupted()
                || isTransientFailureOutput(original.text())) {
            return original;
        }
        byte[] converted = bytes != null ? bytes : input.getClassBytes(path);
        if (converted == null || converted.length == 0) {
            return original;
        }
        var result = decompileWithFallback(path, converted, engine, input, false);
        if (result instanceof DecompileOutcome.Success success) {
            // bdec 的 JVM 回退沿用原始文本, 保持 CFG 重放位置与主编辑器行号一致.
            if (DecompilerTypeEnum.BDEC.equals(engine) && engine.equals(success.engine())) {
                return new DecompileOutcome.Success(success.text(), success.metadata(), engine, true);
            }
            String notice = I18nUtil.getString("decompile.dexFallback", engine.name(), success.engine().name());
            return new DecompileOutcome.Success(notice + "\n" + success.text(), null, success.engine(), true);
        }
        return original;
    }

    // 对比模式只调用指定引擎. 普通模式失败后逐个尝试其他可用插件.
    private static DecompileOutcome decompileWithFallback(String path, byte[] bytes, DecompilerTypeEnum requested,
                                                          DecompilerContext context, boolean strict) {
        DecompilerTypeEnum canonical = requested == null ? null
                : DecompilerFactory.findByName(requested.name()).orElse(requested);
        DecompilerTypeEnum selected = strict ? canonical : ClassSourceService.effectiveEngine(bytes, canonical);
        DecompilerContext input = context == null ? DecompilerContext.EMPTY : context;
        if (canonical != null && !selected.equals(canonical)) {
            input = DecompilerContext.of(input::getClassBytes, Map.of(), null, input.workspaceHash());
        }
        DecompileOutcome primary = attempt(path, bytes, selected, input);
        if (!strict && primary instanceof DecompileOutcome.Success success && canonical != null
                && !selected.equals(canonical)) {
            return new DecompileOutcome.Success(success.source(), success.metadata(), selected, true);
        }
        if (strict || primary.isSuccess()) {
            return primary;
        }
        String reason = extractFailureReason(primary.text());
        for (DecompilerTypeEnum fallback : DecompilerFactory.availableTypes()) {
            if (fallback.equals(selected) || !fallback.equals(ClassSourceService.effectiveEngine(bytes, fallback))) {
                continue;
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new CancellationException("反编译回退被取消");
            }
            // 不将主引擎的私有参数传给另一个插件. 字节提供器的生命周期仍归外层请求所有.
            DecompilerContext alternative = DecompilerContext.of(input::getClassBytes, Map.of(), null,
                    input.workspaceHash());
            DecompileOutcome candidate = attempt(path, bytes, fallback, alternative);
            if (candidate.isSuccess()) {
                log.warn("{} 反编译 {} 失败, 使用 {} 回退: {}", selected, path, fallback, reason);
                return new DecompileOutcome.Success(withFallbackNotice(candidate.text(), selected, fallback, reason),
                        null, fallback, true);
            }
        }
        return primary;
    }

    // 在旧插件的字符串边界处完成错误分类, 取消异常不能触发其他引擎.
    private static DecompileOutcome attempt(String path, byte[] bytes, DecompilerTypeEnum engine,
                                             DecompilerContext context) {
        try {
            return DecompileOutcome.classify(decompileWithEngine(path, bytes, engine, context), engine);
        } catch (RuntimeException e) {
            if (isInterruptRelated(e)) {
                throw new CancellationException("反编译被取消: " + engine);
            }
            log.warn("{} 反编译 {} 失败", engine, path, e);
            return new DecompileOutcome.Failure(engine, FailureKind.ENGINE_ERROR,
                    failureOutput(path, e.getMessage()), e);
        }
    }

    private static String decompileWithEngine(String classFilePath, byte[] classBytes,
                                              DecompilerTypeEnum engine,
                                              DecompilerContext context) {
        return DecompilerFactory.getDecompiler(engine)
                .decompile(classFilePath, classBytes, context);
    }

    private static void closeContext(DecompilerContext context) {
        if (context == null) {
            return;
        }
        try {
            context.close();
        } catch (Exception e) {
            log.debug("关闭反编译上下文失败", e);
        }
    }

    private static String failureOutput(String classFilePath, String reason) {
        return "// 反编译失败: " + classFilePath
                + "\n// " + (reason == null || reason.isBlank() ? "未知错误" : reason);
    }

    private static String extractFailureReason(String source) {
        if (source == null || source.isBlank()) {
            return "未知错误";
        }
        String normalized = source.replace("\r\n", "\n");
        int errorIndex = findFirst(normalized,
                "Vineflower Error:", "CFR Error:", "Procyon Error:",
                "JD-Core Error:", "JD-Core decompile failed",
                "jadx Error:", "jadx decompile failed",
                "CFR decompile failed", "Procyon decompile failed",
                "Vineflower decompile failed", "Decompile failed", "反编译失败");
        String reason = errorIndex >= 0 ? normalized.substring(errorIndex) : normalized;
        int lineEnd = reason.indexOf('\n');
        if (lineEnd >= 0) {
            reason = reason.substring(0, lineEnd);
        }
        reason = reason.replace("*/", "* /").trim();
        return reason.length() > 220 ? reason.substring(0, 220) + "..." : reason;
    }

    private static int findFirst(String haystack, String... needles) {
        int best = -1;
        for (String n : needles) {
            int idx = haystack.indexOf(n);
            if (idx >= 0 && (best < 0 || idx < best)) {
                best = idx;
            }
        }
        return best;
    }

    private static String withFallbackNotice(String source, DecompilerTypeEnum selected,
                                             DecompilerTypeEnum fallback,
                                             String reason) {
        String notice = I18nUtil.getString("decompile.fallback", selected.name(), fallback.name()) + "\n"
                + I18nUtil.getString("decompile.jdFallbackReason", reason) + "\n\n";
        String normalized = source.replace("\r\n", "\n");
        if (normalized.startsWith("package ")) {
            int packageEnd = normalized.indexOf(";\n");
            if (packageEnd > 0) {
                int insertAt = packageEnd + 2;
                return normalized.substring(0, insertAt) + "\n" + notice + normalized.substring(insertAt);
            }
        }
        return notice + source;
    }

    public static void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** 判断异常是否由线程中断/取消引起 */
    private static boolean isInterruptRelated(Throwable ex) {
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof InterruptedException
                    || cause instanceof CancellationException
                    || (cause instanceof RuntimeException
                    && "Thread interrupted".equalsIgnoreCase(cause.getMessage()))) {
                return true;
            }
            cause = cause.getCause();
        }
        return Thread.currentThread().isInterrupted();
    }

    /**
     * 单次反编译使用的工作区 classpath归档输入复用工作区级共享归档句柄,
     * 避免大 JAR 依赖解析时为每个引用类重复打开归档导致交互打开变慢
     */
    private static final class WorkspaceClassPath implements AutoCloseable {

        private static final int MAX_HIT_CACHE = 256;

        private final Workspace workspace;

        private final LruCache<String, byte[]> hitCache = new LruCache<>(MAX_HIT_CACHE);

        private final Set<String> missCache = Collections.synchronizedSet(new HashSet<>());

        private WorkspaceClassPath(Workspace workspace) {
            this.workspace = workspace;
        }

        private byte[] getClassBytes(String internalName) {
            String normalized = DecompilerContext.normalizeInternalName(internalName);
            byte[] cached = hitCache.get(normalized);
            if (cached != null) {
                return cached;
            }
            if (missCache.contains(normalized)) {
                return null;
            }

            byte[] bytes = readClassBytes(normalized);
            if (bytes != null) {
                hitCache.put(normalized, bytes);
            } else {
                missCache.add(normalized);
            }
            return bytes;
        }

        private byte[] readClassBytes(String normalized) {
            // Android 以原始 DEX 对应的虚拟节点为准, 不因异步索引发布改变依赖顺序.
            if (!workspace.kind().isAndroid() && workspace.isIndexReady()) {
                byte[] bytes = workspace.getIndex().getClassBytes(normalized);
                if (bytes != null) {
                    return bytes;
                }
            }

            String path = normalized + ".class";
            FileTreeNode node = workspace.findNodeByPath(path);
            byte[] cached = node == null ? null : node.getCachedBytes();
            if (cached != null) {
                return cached;
            }

            try {
                // APK 与嵌套归档的虚拟类必须优先通过节点加载.
                if (node != null) {
                    return WorkspaceByteReader.readNodeBytes(workspace, node, false);
                }
                return WorkspaceByteReader.readClassBytes(workspace, normalized, false);
            } catch (IOException e) {
                log.debug("读取依赖类失败: {}", normalized, e);
                return null;
            }
        }

        @Override
        public synchronized void close() throws IOException {
            hitCache.evictAll();
            missCache.clear();
        }
    }
}
