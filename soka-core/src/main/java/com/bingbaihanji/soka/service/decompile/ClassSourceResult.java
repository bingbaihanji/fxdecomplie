package com.bingbaihanji.soka.service.decompile;

import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;

import java.util.Map;

/**
 * 类源码加载结果.
 *
 * @param sourceCode   最终展示源码(已应用重命名与可选注释)
 * @param engine       实际使用的引擎(可能因 JD-Core 版本回退而变化)
 * @param cacheHit     是否命中 L2/L3
 * @param failure      是否为反编译失败输出
 * @param displayName  重命名后的显示类名
 * @param workspaceHash 工作区哈希
 * @param options      实际使用的引擎选项
 * @param nativeDex 是否使用原始 DEX 作为输入
 * @param fallback 是否发生输入或引擎回退
 * @author bingbaihanji
 */
public record ClassSourceResult(String sourceCode, DecompilerTypeEnum engine,
                                boolean cacheHit, boolean failure,
                                String displayName, String workspaceHash,
                                Map<String, String> options, boolean nativeDex, boolean fallback) {

    /** 保留旧插件使用的构造签名. */
    public ClassSourceResult(String sourceCode, DecompilerTypeEnum engine, boolean cacheHit, boolean failure,
                             String displayName, String workspaceHash, Map<String, String> options) {
        this(sourceCode, engine, cacheHit, failure, displayName, workspaceHash, options, false, false);
    }

    public ClassSourceResult {
        options = options == null ? Map.of() : Map.copyOf(options);
        displayName = displayName == null ? "" : displayName;
        workspaceHash = workspaceHash == null ? "" : workspaceHash;
    }
}
