package com.bingbaihanji.soka.plugins.mcp.ui;

import com.bingbaihanji.soka.plugins.mcp.McpPlugin;
import com.bingbaihanji.soka.plugins.mcp.McpPluginService;
import com.bingbaihanji.soka.plugins.mcp.config.McpPluginConfig;
import com.bingbaihanji.soka.ui.plugin.SettingsExtension;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import com.bingbaihanji.sunsen.api.annotation.Extension;
import javafx.scene.Node;

/**
 * 将 MCP 设置页作为插件扩展接入 Soka 设置对话框.
 */
@Extension(id = "com.bingbaihanji.soka.plugin.mcp.settings",
        description = "MCP 服务设置页", order = 100)
public class McpSettingsExtension implements SettingsExtension {

    private McpPluginService service;

    private McpPluginConfig draft;

    private McpSettingsPane pane;

    @Override
    public String getId() {
        return "mcp";
    }

    @Override
    public String getTitle() {
        return I18nUtil.getStringOrDefault("settings.mcp", "MCP 服务");
    }

    @Override
    public Node createContent() {
        service = McpPlugin.service();
        draft = service.copyConfig();
        pane = new McpSettingsPane(draft, service);
        return pane;
    }

    @Override
    public void apply() {
        if (pane == null || draft == null || service == null) {
            return;
        }
        pane.applyTo(draft);
        service.applyConfig(draft);
    }

    @Override
    public void close() {
        if (pane != null) {
            pane.stopPolling();
        }
    }
}
