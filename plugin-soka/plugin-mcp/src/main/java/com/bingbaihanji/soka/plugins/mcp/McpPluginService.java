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
    private long lifecycleGeneration;

    public McpPluginService(PluginContext pluginContext) {
        this.workDir = pluginContext.getPluginWorkDir();
        try {
            Files.createDirectories(workDir);
        } catch (IOException e) {
            System.getLogger(McpPluginService.class.getName()).log(System.Logger.Level.WARNING,
                    "Cannot create MCP configuration directory", e);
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
        long request = ++lifecycleGeneration;
        Thread.ofVirtual().name("soka-mcp-apply").start(() -> {
            synchronized (this) {
                if (!closed && lifecycleGeneration == request) {
                    current.applyConfig();
                }
            }
        });
    }

    /** 插件调度启动时保留代数, 防止停止后迟到的启动线程重新监听. */
    public synchronized Runnable startRequest() {
        long request = ++lifecycleGeneration;
        return () -> {
            synchronized (this) {
                if (lifecycleGeneration == request) {
                    startIfEnabled();
                }
            }
        };
    }

    public synchronized void startIfEnabled() {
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

    public synchronized void stop() {
        lifecycleGeneration++;
        McpServerManager current = manager;
        if (current != null) {
            current.stop();
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        stop();
    }
}
