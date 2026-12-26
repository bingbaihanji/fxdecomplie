package com.bingbaihanji.soka.model.search;

import java.util.Objects;

/**
 * 字节码级别的用法搜索结果
 *
 * @author bingbaihanji
 * @date 2026-06-18
 */
public record UsageResult(
        String sourcePath,
        int lineNumber,
        UsageType type,
        String displayText,
        Site site
) {

    /** 类名为 JVM 内部名, 空成员名表示类型. */
    public record Member(String owner, String name, String descriptor) { }

    /** 原始调试行号为 0 表示缺失. occurrence 为同一方法中同一符号的零基指令序号. */
    public record Site(Member caller, Member reference, int bytecodeLine, int occurrence, int count) { }

    /** 保留旧构造入口及从 1 开始的 lineNumber. */
    public UsageResult(String path, int line, UsageType type, String text) {
        this(path, line, type, text, null);
    }

    public UsageResult {
        Objects.requireNonNull(sourcePath, "sourcePath");
        Objects.requireNonNull(type, "type");
        displayText = displayText == null ? "" : displayText;
        lineNumber = Math.max(1, lineNumber);
    }

    /** 用法的类型 */
    public enum UsageType {
        /** 类引用 */
        CLASS_REFERENCE,
        /** 方法调用 */
        METHOD_CALL,
        /** 字段访问 */
        FIELD_ACCESS
    }
}
