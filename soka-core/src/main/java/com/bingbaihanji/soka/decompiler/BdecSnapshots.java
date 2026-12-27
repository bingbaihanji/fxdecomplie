package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.bdec.BdecResult;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.util.io.ByteUtils;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/** 按生命周期令牌隔离 Bdec 快照, 同键请求共享一次加载. */
final class BdecSnapshots {

    // 令牌按对象身份分组, 所有共享状态均由当前实例的监视器保护.
    private final Map<Object, Scope> scopes = new IdentityHashMap<>();
    // 按访问顺序排列, 队首是最久未使用的快照.
    private final LinkedHashMap<Key, Entry> cache = new LinkedHashMap<>(16, 0.75f, true);
    // 驻留数量上限.
    private final int maxEntries;
    // 驻留权重上限, 单位为估算字节数.
    private final long maxWeight;
    // 当前驻留快照的总权重.
    private long weight;

    // 默认最多保留 256 个快照和 64 MiB 数据.
    BdecSnapshots() {
        this(256, 64L * 1024 * 1024);
    }

    // 设置数量和权重上限, 任一为零时只合并在途请求.
    BdecSnapshots(int maxEntries, long maxWeight) {
        if (maxEntries < 0 || maxWeight < 0) {
            throw new IllegalArgumentException("快照容量不能为负数");
        }
        this.maxEntries = maxEntries;
        this.maxWeight = maxWeight;
    }

    /** 获取不可变快照, 指纹计算, 加载和等待均在锁外执行. */
    BdecResult get(Object scope, String type, byte[] bytes, Map<String, String> options, Supplier<BdecResult> loader) {
        Objects.requireNonNull(scope, "scope");
        if (Thread.currentThread().isInterrupted()) {
            return BdecResult.error(new InterruptedException());
        }
        Scope generation;
        synchronized (this) {
            // 在计算指纹前登记代次, 避免计算期间失效的请求加入新代次.
            generation = scopes.computeIfAbsent(scope, Scope::new);
            generation.references++;
        }
        try {
            Key key = new Key(generation, type, ByteUtils.sha256Hex(bytes), Map.copyOf(options),
                    DecompilerTypeEnum.BDEC.version());
            CompletableFuture<BdecResult> pending;
            boolean owner;
            synchronized (this) {
                Entry hit = cache.get(key);
                if (hit != null) {
                    return hit.result();
                }
                pending = generation.inFlight.get(key);
                owner = pending == null;
                if (owner) {
                    pending = new CompletableFuture<>();
                    generation.inFlight.put(key, pending);
                }
            }
            return owner ? load(key, pending, loader) : await(pending);
        } finally {
            synchronized (this) {
                release(generation);
            }
        }
    }

    /** 摘除当前代次及其快照, 不取消已有调用方的加载或等待. */
    synchronized void invalidate(Object scope) {
        Scope removed = scopes.remove(scope);
        if (removed != null) {
            cache.entrySet().removeIf(entry -> {
                if (entry.getKey().scope() != removed) {
                    return false;
                }
                weight -= entry.getValue().weight();
                removed.references--;
                return true;
            });
        }
    }

    // 加载方负责复制可变集合, 仅在原代次仍有效时发布完整快照.
    private BdecResult load(Key key, CompletableFuture<BdecResult> pending, Supplier<BdecResult> loader) {
        Scope scope = key.scope();
        try {
            BdecResult result = loader.get();
            if (cacheable(result)) {
                result = new BdecResult(true, result.decompiledCode(), null, List.copyOf(result.warnings()),
                        Map.copyOf(result.sourceLineToBytecodeOffset()), result.positions());
                long size = estimateWeight(key, result);
                synchronized (this) {
                    if (scopes.get(scope.token) == scope && !Thread.currentThread().isInterrupted()) {
                        store(key, result, size);
                    }
                }
            }
            // 先摘除在途记录, 保证等待方收到失败后可以立即重试.
            synchronized (this) {
                scope.inFlight.remove(key);
            }
            pending.complete(result);
            return result;
        } catch (Throwable failure) {
            synchronized (this) {
                scope.inFlight.remove(key, pending);
            }
            pending.completeExceptionally(failure);
            throw failure;
        }
    }

    // 等待方只恢复自己的中断标记, 不取消共享加载.
    private static BdecResult await(CompletableFuture<BdecResult> pending) {
        try {
            return pending.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return BdecResult.error(interrupted);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new CompletionException(cause);
        }
    }

    // 缺少依赖时引擎仍可报告成功, 此类源码不能作为完整快照复用.
    private static boolean cacheable(BdecResult result) {
        return result != null && result.success() && result.cause() == null && !Thread.currentThread().isInterrupted()
                && result.decompiledCode() != null && !result.decompiledCode().isBlank()
                && !result.decompiledCode().startsWith("// Bdec partial:");
    }

    // 超大快照不挤占已有缓存, 其余按访问顺序淘汰至满足两项上限.
    private void store(Key key, BdecResult result, long size) {
        if (maxEntries == 0 || size > maxWeight) {
            return;
        }
        while (cache.size() >= maxEntries || weight > maxWeight - size) {
            var oldest = cache.pollFirstEntry();
            weight -= oldest.getValue().weight();
            release(oldest.getKey().scope());
        }
        key.scope().references++;
        cache.put(key, new Entry(result, size));
        weight += size;
    }

    // 最后一个调用退出或快照被淘汰时回收令牌, 不影响同令牌的新代次.
    private void release(Scope scope) {
        if (--scope.references == 0) {
            scopes.remove(scope.token, scope);
        }
    }

    // 按双字节字符和集合条目开销估算权重, 包含源码以外的位置和诊断数据.
    private static long estimateWeight(Key key, BdecResult result) {
        long size = 384L + 2L * key.type().length() + 2L * result.decompiledCode().length()
                + 64L * result.sourceLineToBytecodeOffset().size();
        for (var option : key.options().entrySet()) {
            size += 96L + 2L * option.getKey().length() + 2L * option.getValue().length();
        }
        for (String warning : result.warnings()) {
            size += 48L + 2L * warning.length();
        }
        for (var position : result.positions()) {
            size += 48L + 2L * position.owner().length() + 2L * position.method().length();
        }
        return size;
    }

    /** 每次失效后重新创建, 对象身份即代次. */
    private static final class Scope {
        // 独立生命周期令牌.
        private final Object token;
        // 仅保存共享结果通道, 不持有加载函数.
        private final Map<Key, CompletableFuture<BdecResult>> inFlight = new HashMap<>();
        // 当前调用和驻留快照各占一个引用.
        private int references;

        // 绑定当前代次的令牌.
        private Scope(Object token) {
            this.token = token;
        }
    }

    /** 以完整类指纹和不可变选项区分同名类的不同输出. */
    private record Key(Scope scope, String type, String fingerprint, Map<String, String> options, String version) { }

    /** 保存快照及其入库时的权重. */
    private record Entry(BdecResult result, long weight) { }
}
