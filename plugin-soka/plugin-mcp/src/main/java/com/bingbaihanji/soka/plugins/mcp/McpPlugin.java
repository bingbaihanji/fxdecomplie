package com.bingbaihanji.soka.plugins.mcp;

import com.bingbaihanji.sunsen.api.annotation.Plugin;
import com.bingbaihanji.sunsen.api.support.AbstractPlugin;

/**
 * Soka MCP 插件入口: 将 MCP 服务(Jetty + MCP SDK)作为可插拔能力接入 Soka.
 */
@Plugin(
        id = "com.bingbaihanji.soka.plugin.mcp",
        name = "Soka MCP Service",
        description = "通过 MCP 工具让 Claude 等 Agent 查询、反编译、对比、搜索和导出 Soka 工作区",
        version = McpPlugin.VERSION,
        packagePrefixes = {
                "com.bingbaihanji.soka.plugins.mcp",
                "io.modelcontextprotocol",
                "org.eclipse.jetty",
                "jakarta.servlet",
                "com.github.difflib",
                "tools.jackson",
                "com.networknt",
                "com.ethlo",
                "org.jspecify",
                "org.reactivestreams",
                "org.snakeyaml",
                "reactor"
        })
public class McpPlugin extends AbstractPlugin {

    public static final String VERSION = "1.0.0";

    private static volatile McpPluginService service;

    public static McpPluginService service() {
        McpPluginService current = service;
        if (current == null) {
            throw new IllegalStateException("Soka MCP plugin is not initialized");
        }
        return current;
    }

    @Override
    protected void onInitialized() {
        service = new McpPluginService(context());
    }

    @Override
    public void onStart() {
        McpPluginService current = service;
        if (current != null) {
            context().getThreadFactory().newThread(current::startIfEnabled).start();
        }
    }

    @Override
    public void onStop() {
        McpPluginService current = service;
        if (current != null) {
            current.stop();
        }
    }

    @Override
    public void onDestroy() {
        McpPluginService current = service;
        service = null;
        if (current != null) {
            current.close();
        }
        super.onDestroy();
    }
}
