package com.bingbaihanji.soka.decompiler;

import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;

import com.bingbaihanji.soka.model.workspace.CodeMetadata;
import java.util.Locale;

/**
 * 结构化反编译结果 — 替代字符串匹配判断.
 *
 * <p>缓存层只缓存 {@link Success},UI 层将 {@link Failure} 转为本地化字符串.</p>
 *
 * @author bingbaihanji
 * @date 2026-07-26
 */
public sealed interface DecompileOutcome {

    /**
     * 将反编译器输出的源码字符串分类为结构化结果.
     *
     * <p>替代 {@code DecompilerRunner.isFailureOutput()} 等字符串匹配方法.
     * 引擎返回的源码文本若匹配已知的失败模式,则返回 {@link Failure};
     * 否则返回 {@link Success}.</p>
     *
     * @param source 反编译器输出的源码字符串
     * @param engine 使用的反编译引擎
     * @return 结构化结果
     */
    public static DecompileOutcome classify(String source, DecompilerTypeEnum engine) {
        if (source == null || source.isBlank()) {
            return new Failure(engine, FailureKind.ENGINE_ERROR, "// Decompile failed: empty output");
        }
        // 兼容旧 JD-Core 插件在错误注释之前输出的包声明. 不在正常源码正文中搜索失败词.
        // 错误约定只出现在前导注释. 限制扫描范围, 避免在大类切换时多次复制整份源码.
        String header = source.substring(0, Math.min(source.length(), 4096)).stripLeading();
        if (header.startsWith("package ")) {
            int end = header.indexOf(';');
            if (end >= 0) {
                header = header.substring(end + 1).stripLeading();
            }
        }
        int end = header.indexOf('\n');
        String first = end < 0 ? header : header.substring(0, end);
        String lower = first.toLowerCase(Locale.ROOT);
        String message = lower.startsWith("//") ? lower.substring(2).stripLeading() : lower;
        if (message.startsWith("decompiler is busy") || message.startsWith("decompiler engine is busy")
                || message.startsWith("反编译器正忙") || message.startsWith("反编译引擎繁忙")
                || (lower.startsWith("//") && message.contains("decompile failed: busy"))) {
            return new Failure(engine, FailureKind.BUSY, source);
        }
        if (message.startsWith("decompilation timed out") || message.startsWith("反编译超时")) {
            return new Failure(engine, FailureKind.TIMEOUT, source);
        }
        if (first.startsWith("// Bdec partial:") || first.startsWith("// JADX partial:")) {
            return new Failure(engine, FailureKind.PARTIAL, source);
        }
        if (lower.startsWith("//") && (message.startsWith("decompile failed") || message.startsWith("反编译失败")
                || message.contains(" error:") || message.contains(" decompile failed"))) {
            return new Failure(engine, FailureKind.ENGINE_ERROR, source);
        }
        return new Success(source, null, engine, false);
    }

    /** 实际执行的引擎 */
    DecompilerTypeEnum engine();

    /** 旧字符串 API 的展示文本 */
    default String text() {
        return this instanceof Success success ? success.source() : ((Failure) this).message();
    }

    /** 仅原引擎的完整结果可写入缓存 */
    default boolean cacheable() {
        return this instanceof Success success && !success.fallback();
    }

    /** 判断是否成功 */
    default boolean isSuccess() {
        return this instanceof Success;
    }

    default boolean isFailure() {
        return this instanceof Failure;
    }

    // ─── 静态工厂:从现有字符串结果分类 ───

    /** 反编译成功 */
    record Success(String source, CodeMetadata metadata, DecompilerTypeEnum engine,
                   boolean fallback) implements DecompileOutcome {

        /** 保留原构造签名 */
        public Success(String source, CodeMetadata metadata) {
            this(source, metadata, null, false);
        }

        public Success(String source) {
            this(source, null);
        }
    }

    /** 反编译失败 */
    record Failure(DecompilerTypeEnum engine, FailureKind kind,
                   String message, Throwable cause) implements DecompileOutcome {

        public Failure(DecompilerTypeEnum engine, FailureKind kind, String message) {
            this(engine, kind, message, null);
        }

        /** 生成便于日志的结构化诊断字符串 */
        public String diagnostic() {
            return String.format("engine=%s kind=%s message=%s", engine, kind, message);
        }
    }
}
