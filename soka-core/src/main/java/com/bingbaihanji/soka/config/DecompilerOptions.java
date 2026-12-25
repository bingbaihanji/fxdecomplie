package com.bingbaihanji.soka.config;

import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.util.io.ByteUtils;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 解析反编译器特定选项和缓存键的共享辅助方法
 *
 * @author bingbaihanji
 * @date 2026-07-07
 */
public final class DecompilerOptions {

    /**
     * Vineflower 选项别名映射(缩写 → 规范名称),同时供 VineflowerDecompiler 和本类使用
     * 允许用户在配置中使用简短别名(如 {@code rbr})代替完整的选项键名(如 {@code deobfuscate-bridge-methods}),
     * 在 normalize 阶段统一转换为规范名称以确保选项识别一致
     */
    public static final Map<String, String> VINEFLOWER_OPTION_ALIASES = Map.ofEntries(
            Map.entry("rbr", "remove-bridge"),
            Map.entry("rsy", "remove-synthetic"),
            Map.entry("din", "decompile-inner"),
            Map.entry("dc4", "decompile-java4"),
            Map.entry("das", "decompile-assert"),
            Map.entry("hes", "hide-empty-super"),
            Map.entry("hdc", "hide-default-constructor"),
            Map.entry("dgs", "decompile-generics"),
            Map.entry("ner", "incorporate-returns"),
            Map.entry("esm", "ensure-synchronized-monitors"),
            Map.entry("den", "decompile-enums"),
            Map.entry("dec", "decompile-preview"),
            Map.entry("rgn", "remove-getclass"),
            Map.entry("lit", "keep-literals"),
            Map.entry("bto", "boolean-as-int"),
            Map.entry("asc", "ascii-strings"),
            Map.entry("sns", "synthetic-not-set"),
            Map.entry("uto", "undefined-as-object"),
            Map.entry("udv", "use-lvt-names"),
            Map.entry("ump", "use-method-parameters"),
            Map.entry("rer", "remove-empty-try-catch"),
            Map.entry("fdi", "decompile-finally"),
            Map.entry("lac", "lambda-to-anonymous-class"),
            Map.entry("bsm", "bytecode-source-mapping"),
            Map.entry("dcl", "__dump_original_lines__"),
            Map.entry("dump-code-lines", "__dump_original_lines__"),
            Map.entry("iib", "ignore-invalid-bytecode"),
            Map.entry("vac", "verify-anonymous-classes"),
            Map.entry("tcs", "ternary-constant-simplification"),
            Map.entry("pam", "pattern-matching"),
            Map.entry("tlf", "try-loop-fix"),
            Map.entry("tco", "ternary-in-if"),
            Map.entry("swi", "decompile-switch-expressions"),
            Map.entry("shs", "show-hidden-statements"),
            Map.entry("ovr", "override-annotation"),
            Map.entry("sst", "simplify-stack"),
            Map.entry("vvm", "verify-merges"),
            Map.entry("ega", "explicit-generics"),
            Map.entry("isl", "inline-simple-lambdas"),
            Map.entry("log", "log-level"),
            Map.entry("mpm", "max-time-per-method"),
            Map.entry("pll", "preferred-line-length"),
            Map.entry("ind", "indent-string"),
            Map.entry("sef", "skip-extra-files"),
            Map.entry("wia", "warn-inconsistent-inner-attributes"),
            Map.entry("dbe", "dump-bytecode-on-error"),
            Map.entry("dee", "dump-exception-on-error"),
            Map.entry("dcc", "decompiler-comments"),
            Map.entry("sfc", "sourcefile-comments"),
            Map.entry("ccd", "decompile-complex-constant-dynamic"),
            Map.entry("fji", "force-jsr-inline")
    );

    private DecompilerOptions() {
        throw new AssertionError("utility class");
    }

    /**
     * 从应用配置中提取指定引擎的选项,并做大小写不敏感查找和 Vineflower 别名归一化
     *
     * @param appConfig 应用配置
     * @param engine    目标反编译引擎
     * @return 归一化后的引擎选项,未找到则返回空 Map
     */
    public static Map<String, String> forEngine(AppConfig appConfig,
                                                DecompilerTypeEnum engine) {
        if (appConfig == null || appConfig.decompiler().engineOptions() == null || engine == null) {
            return Map.of();
        }
        var options = findEngineOptions(appConfig.decompiler().engineOptions(), engine);
        return options == null ? Map.of() : normalize(engine, options);
    }

    /**
     * 合并应用配置中的引擎选项与单次调用覆盖值
     *
     * @param appConfig 应用配置
     * @param engine    目标反编译引擎
     * @param overrides 单次调用覆盖值,可为 null
     * @return 合并后的选项,配置与覆盖值均为空时返回空 Map
     */
    public static Map<String, String> merge(AppConfig appConfig, DecompilerTypeEnum engine,
                                            Map<String, String> overrides) {
        Map<String, String> base = forEngine(appConfig, engine);
        if (overrides == null || overrides.isEmpty()) {
            return base;
        }
        Map<String, String> merged = new LinkedHashMap<>(base);
        merged.putAll(overrides);
        return Map.copyOf(merged);
    }

    /** 大小写不敏感地从所有引擎选项中查找指定引擎的配置 */
    private static Map<String, String> findEngineOptions(Map<String, Map<String, String>> allOptions,
                                                         DecompilerTypeEnum engine) {
        Map<String, String> exact = allOptions.get(engine.name());
        if (exact != null) {
            return exact;
        }
        String expected = engine.name().toLowerCase(Locale.ROOT);
        for (var entry : allOptions.entrySet()) {
            if (entry.getKey() != null
                    && entry.getKey().toLowerCase(Locale.ROOT).equals(expected)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * 对选项键名进行归一化:Vineflower 引擎将缩写别名替换为规范名称,其他引擎直接复制
     * 跳过 null 和空白键名的条目
     */
    private static Map<String, String> normalize(DecompilerTypeEnum engine,
                                                 Map<String, String> options) {
        if (options == null || options.isEmpty()) {
            return Map.of();
        }
        if (!"vineflower".equalsIgnoreCase(engine.name())) {
            return Map.copyOf(options);
        }

        Map<String, String> normalized = new LinkedHashMap<>();
        for (var entry : options.entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isBlank()) {
                continue;
            }
            String canonicalKey = VINEFLOWER_OPTION_ALIASES.getOrDefault(key, key);
            normalized.put(canonicalKey, entry.getValue());
        }
        return Map.copyOf(normalized);
    }

    /**
     * 为选项 Map 生成稳定的内容哈希
     * 使用 SHA-256 避免特殊字符(= ,)导致的键值碰撞
     *
     * @param options 引擎选项键值对
     * @return 选项哈希,空选项返回 "default"
     */
    public static String hash(Map<String, String> options) {
        if (options == null || options.isEmpty()) {
            return "default";
        }
        String canonical = options.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(java.util.stream.Collectors.joining(","));
        return ByteUtils.sha256Hex(canonical).substring(0, 16);
    }
}
