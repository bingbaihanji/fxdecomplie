package com.bingbaihanji.soka.plugins.mcp;

import com.bingbaihanji.soka.app.ApplicationServices;
import com.bingbaihanji.soka.config.AppConfig;
import com.bingbaihanji.soka.context.AppContext;
import com.bingbaihanji.soka.plugins.mcp.config.McpPluginConfig;
import com.bingbaihanji.sunsen.api.PluginContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * MCP 插件服务: 管理独立配置、宿主共享会话与反编译缓存, 以及 MCP 服务生命周期.
 */
public final class McpPluginService implements AutoCloseable {

    private final Path workDir;

    private final McpPluginConfig config;

    private volatile McpServerManager manager;

    private volatile boolean closed;

    public McpPluginService(PluginContext pluginContext) {
        this.workDir = pluginContext.getPluginWorkDir();
        try {
            Files.createDirectories(workDir);
        } catch (IOException ignored) {
        }
        this.config = McpPluginConfig.load(workDir);
    }

    public Path workDir() {
        return workDir;
    }

    public McpPluginConfig config() {
        return config;
    }

    public McpPluginConfig copyConfig() {
        return config.copy();
    }

    public synchronized void applyConfig(McpPluginConfig updated) {
        if (closed || updated == null) {
            return;
        }
        config.copyFrom(updated);
        config.save(workDir);
        McpServerManager current = ensureManager();
        Thread.ofVirtual().name("soka-mcp-apply").start(current::applyConfig);
    }

    public void startIfEnabled() {
        if (closed || !config.enabled()) {
            return;
        }
        McpServerManager current;
        try {
            current = ensureManager();
        } catch (RuntimeException e) {
            System.getLogger(McpPluginService.class.getName()).log(
                    System.Logger.Level.ERROR, "MCP plugin initialization failed", e);
            return;
        }
        current.startIfEnabled();
    }

    private synchronized McpServerManager ensureManager() {
        McpServerManager current = manager;
        if (current != null) {
            return current;
        }
        AppConfig hostConfig = AppContext.getInstance().config();
        ApplicationServices services = ApplicationServices.create();
        current = new McpServerManager(hostConfig, config,
                AppContext.getInstance().workspaceSessions(),
                services.cacheManager().decompileCache());
        manager = current;
        return current;
    }

    public McpServerStatus status() {
        McpServerManager current = manager;
        if (current != null) {
            return current.status();
        }
        return McpServerStatus.stopped(config.bindHost(), config.port(), "stopped");
    }

    public void stop() {
        McpServerManager current = manager;
        if (current != null) {
            current.stop();
        }
    }

    @Override
    public void close() {
        closed = true;
        stop();
    }
}
