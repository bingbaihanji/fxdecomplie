package com.bingbaihanji.soka.plugins.mcp.config;

import com.bingbaihanji.utils.json.JSONUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * MCP 插件独立配置,保存于插件工作目录 {@code plugins/<pluginId>/config.json}.
 */
public final class McpPluginConfig {

    private boolean enabled;

    private String bindHost = "127.0.0.1";

    private int port = 8765;

    private boolean streamableHttpEnabled = true;

    private boolean legacySseEnabled;

    private String advertisedHost = "127.0.0.1";

    private boolean exportEnabled;

    public McpPluginConfig() {
    }

    public static McpPluginConfig load(Path workDir) {
        McpPluginConfig config = new McpPluginConfig();
        Path file = workDir.resolve("config.json");
        if (Files.isRegularFile(file)) {
            try {
                McpPluginConfig loaded = JSONUtils.fromJson(Files.readString(file), McpPluginConfig.class);
                if (loaded != null) {
                    config = loaded;
                }
            } catch (IOException | RuntimeException ignored) {
                // 配置损坏时使用默认值
            }
        }
        config.normalize();
        return config;
    }

    public void save(Path workDir) {
        try {
            normalize();
            Files.createDirectories(workDir);
            Files.writeString(workDir.resolve("config.json"), JSONUtils.toPrettyJson(this));
        } catch (IOException e) {
            throw new RuntimeException("保存 MCP 插件配置失败: " + workDir, e);
        }
    }

    public McpPluginConfig copy() {
        McpPluginConfig copy = new McpPluginConfig();
        copy.copyFrom(this);
        return copy;
    }

    public void copyFrom(McpPluginConfig source) {
        if (source == null) {
            return;
        }
        enabled = source.enabled;
        bindHost = source.bindHost;
        port = source.port;
        streamableHttpEnabled = source.streamableHttpEnabled;
        legacySseEnabled = source.legacySseEnabled;
        advertisedHost = source.advertisedHost;
        exportEnabled = source.exportEnabled;
        normalize();
    }

    public void normalize() {
        if (bindHost == null || bindHost.isBlank()) {
            bindHost = "127.0.0.1";
        }
        if (advertisedHost == null || advertisedHost.isBlank()) {
            advertisedHost = "0.0.0.0".equals(bindHost) ? "127.0.0.1" : bindHost;
        }
        port = Math.clamp(port, 1024, 65535);
    }

    public boolean enabled() {
        return enabled;
    }

    public void enabled(boolean v) {
        enabled = v;
    }

    public String bindHost() {
        return bindHost;
    }

    public void bindHost(String v) {
        bindHost = v;
    }

    public int port() {
        return port;
    }

    public void port(int v) {
        port = v;
    }

    public boolean streamableHttpEnabled() {
        return streamableHttpEnabled;
    }

    public void streamableHttpEnabled(boolean v) {
        streamableHttpEnabled = v;
    }

    public boolean legacySseEnabled() {
        return legacySseEnabled;
    }

    public void legacySseEnabled(boolean v) {
        legacySseEnabled = v;
    }


    public String advertisedHost() {
        return advertisedHost;
    }

    public void advertisedHost(String v) {
        advertisedHost = v;
    }

    public boolean exportEnabled() {
        return exportEnabled;
    }

    public void exportEnabled(boolean v) {
        exportEnabled = v;
    }
}
