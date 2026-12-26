package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.soka.api.decompiler.Decompiler;
import com.bingbaihanji.soka.api.decompiler.DecompilerExtension;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.api.decompiler.DexDecompiler;
import com.bingbaihanji.soka.plugin.SokaPlugins;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 反编译引擎工厂: 内置 bdec 引擎始终可用, 其余引擎由插件通过 {@link DecompilerExtension} 提供.
 */
public final class DecompilerFactory {

    private static final ConcurrentHashMap<DecompilerTypeEnum, Decompiler> CACHE = new ConcurrentHashMap<>();

    private static final Logger log = LoggerFactory.getLogger(DecompilerFactory.class);

    private DecompilerFactory() {
        throw new AssertionError("utility class");
    }

    /** 查找提供指定引擎的插件扩展. */
    public static Optional<DecompilerExtension> extensionFor(DecompilerTypeEnum type) {
        if (type == null || DecompilerTypeEnum.BDEC.equals(type)) {
            return Optional.empty();
        }
        for (DecompilerExtension extension : SokaPlugins.extensions(DecompilerExtension.class)) {
            DecompilerTypeEnum extensionType = extension.type();
            if (extensionType != null && extensionType.equals(type)) {
                return Optional.of(extension);
            }
        }
        return Optional.empty();
    }

    /**
     * 当前可用的引擎类型: 内置 bdec 排在首位, 其后按插件扩展声明顺序排列.
     */
    public static List<DecompilerTypeEnum> availableTypes() {
        List<DecompilerTypeEnum> result = new ArrayList<>();
        result.add(DecompilerTypeEnum.BDEC);
        for (DecompilerExtension extension : SokaPlugins.extensions(DecompilerExtension.class)) {
            DecompilerTypeEnum type = extension.type();
            if (type == null) {
                continue;
            }
            boolean duplicate = result.stream().anyMatch(item -> item.name().equalsIgnoreCase(type.name()));
            if (!duplicate) {
                result.add(type);
            }
        }
        return List.copyOf(result);
    }

    /**
     * 按引擎名称查找当前可用引擎(忽略大小写).
     *
     * @param value 引擎名称
     * @return 匹配到的引擎类型
     */
    public static Optional<DecompilerTypeEnum> findByName(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        String candidate = value.trim();
        // 精确名称优先, 仅在未命中时兼容历史配置和插件使用的 JD 名称.
        DecompilerTypeEnum alias = null;
        for (DecompilerTypeEnum type : availableTypes()) {
            if (type.matchesName(candidate)) {
                return Optional.of(type);
            }
            if ((candidate.equalsIgnoreCase("jd") && type.matchesName("JD-Core"))
                    || (candidate.equalsIgnoreCase("JD-Core") && type.matchesName("jd"))) {
                alias = type;
            }
        }
        return Optional.ofNullable(alias);
    }

    /** 判断引擎是否可用: bdec 始终可用,其余需要对应插件扩展. */
    public static boolean isAvailable(DecompilerTypeEnum type) {
        return type != null && findByName(type.name()).isPresent();
    }

    /** 仅在后台处理 Android 输入时探测可选接口, 不依赖具体插件名称. */
    public static boolean supportsNativeDex(DecompilerTypeEnum engine) {
        if (engine == null || DecompilerTypeEnum.BDEC.equals(engine) || !isAvailable(engine)) {
            return false;
        }
        try {
            return getDecompiler(engine) instanceof DexDecompiler;
        } catch (RuntimeException | LinkageError e) {
            log.warn("引擎原生 DEX 能力探测失败: {}", engine, e);
            return false;
        }
    }

    /** 将不可用或空的引擎请求回退到内置 bdec. */
    public static DecompilerTypeEnum resolveAvailable(DecompilerTypeEnum requested) {
        if (requested == null) {
            return DecompilerTypeEnum.BDEC;
        }
        return findByName(requested.name()).orElse(DecompilerTypeEnum.BDEC);
    }

    /**
     * 获取指定类型的反编译引擎实例(单例缓存)
     *
     * @param type 引擎类型
     * @return 引擎实例
     */
    public static Decompiler getDecompiler(DecompilerTypeEnum type) {
        Objects.requireNonNull(type, "type");
        DecompilerTypeEnum canonical = findByName(type.name()).orElseThrow(() ->
                new IllegalStateException("反编译引擎插件未加载: " + type.name()));
        return CACHE.computeIfAbsent(canonical, t -> {
            log.info("创建反编译引擎实例: {}", t);
            Decompiler engine;
            if (DecompilerTypeEnum.BDEC.equals(t)) {
                engine = new BdecDecompiler();
            } else {
                DecompilerExtension extension = extensionFor(t).orElseThrow(() ->
                        new IllegalStateException("反编译引擎插件未加载: " + t.name()));
                engine = Objects.requireNonNull(extension.createDecompiler(),
                        "插件返回了空的引擎实例: " + t.name());
            }
            try {
                engine.initialize();
            } catch (Exception e) {
                try {
                    engine.cleanup();
                } catch (Exception cleanupEx) {
                    log.warn("Cleanup failed for engine", cleanupEx);
                }
                throw e;
            }
            log.info("反编译引擎初始化完成: {} ({} v{})", t, engine.getName(), t.version());
            return engine;
        });
    }

    /**
     * 清理所有引擎实例,释放资源
     * 单个引擎清理失败不影响其余引擎的清理(异常被捕获并记录日志)
     * 清理后清空缓存
     */
    public static void cleanup() {
        CACHE.values().forEach(engine -> {
            try {
                engine.cleanup();
            } catch (Exception e) {
                log.warn("清理反编译引擎失败: {}", engine.getType(), e);
            }
        });
        CACHE.clear();
    }
}
