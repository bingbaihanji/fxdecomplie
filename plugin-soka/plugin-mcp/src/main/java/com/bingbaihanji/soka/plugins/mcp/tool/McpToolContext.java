package com.bingbaihanji.soka.plugins.mcp.tool;

import com.bingbaihanji.soka.config.AppConfig;
import com.bingbaihanji.soka.plugins.mcp.config.McpPluginConfig;
import com.bingbaihanji.soka.plugins.mcp.job.McpJobManager;
import com.bingbaihanji.soka.service.decompile.ClassSourceService;
import com.bingbaihanji.soka.service.cache.DecompileCacheService;
import com.bingbaihanji.soka.service.workspace.WorkspaceSessionRegistry;

import java.util.Objects;

/**
 * 单次 MCP 工具调用的共享依赖.
 *
 * @author bingbaihanji
 */
public record McpToolContext(WorkspaceSessionRegistry sessions,
                             AppConfig config,
                             McpPluginConfig mcpConfig,
                             ClassSourceService classSource,
                             DecompileCacheService decompileCache,
                             McpJobManager jobs,
                             int toolCount,
                             String serverVersion) {

    public McpToolContext {
        Objects.requireNonNull(sessions, "sessions");
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(mcpConfig, "mcpConfig");
        Objects.requireNonNull(classSource, "classSource");
        Objects.requireNonNull(decompileCache, "decompileCache");
        Objects.requireNonNull(jobs, "jobs");
        toolCount = Math.max(0, toolCount);
        serverVersion = serverVersion == null ? "unknown" : serverVersion;
    }
}
