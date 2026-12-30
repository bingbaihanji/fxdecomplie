package com.bingbaihanji.soka.plugins.mcp.tool;

import com.bingbaihanji.soka.model.workspace.WorkspaceKind;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** APK 清单和资源的只读 MCP 入口. */
public final class AndroidResourceTools {
    // 禁止实例化.
    private AndroidResourceTools() {
        throw new AssertionError();
    }

    /** 提供独立于资源插件加载状态的工具定义. */
    public static List<McpToolDefinition> definitions() {
        var resource = Map.of("type", List.of("string", "integer"), "description",
                "Resource ID (decimal or 0x...), [package:]type/name, XML reference, Java or Smali R field");
        var query = text("Case-insensitive substring");
        var locale = text("Locale tag, e.g. zh-CN, or default. Use locale or locales, not both.");
        var locales = Map.of("type", "array", "items", locale,
                "minItems", 1, "maxItems", AndroidResourceQuery.MAX_LOCALES);
        var config = text("Configuration qualifier, e.g. default, zh-rCN or night");
        var type = text("Resource type, e.g. string, layout, drawable or style");
        return List.of(
                tool("get_android_manifest",
                        "Read decoded manifest elements in document order, including descendants of selected sections.",
                        Map.of("section", text("all (default), sdk, permissions, features, components, metadata, "
                                + "intent-filters or an XML tag such as application, queries or activity")),
                        AndroidResourceManifest::manifest),
                tool("list_android_components",
                        "List APK components. Aliases retain declaredName; name and classPath point to the target.",
                        Map.of("type", text("activity, activity-alias, service, receiver or provider"), "query", query,
                                "exported", Map.of("type", "boolean"), "enabled", Map.of("type", "boolean")),
                        AndroidResourceManifest::components),
                tool("resolve_android_resource",
                        "Follow resource aliases per requested locale (default: [default]). "
                                + "Try exact locale, language, then default. Reports actual config and chain status.",
                        Map.of("resource", resource, "locales", locales), AndroidResourceQuery::resolve),
                tool("search_android_resources",
                        "Search resource names, IDs, values, paths and bag items. One preview per matching resource.",
                        Map.of("query", query, "type", type, "locale", locale, "locales", locales, "config", config),
                        AndroidResourceQuery::search),
                tool("get_android_strings",
                        "List string variants, optionally filtering by name or value. No locale filter means all.",
                        Map.of("query", query, "locales", locales, "locale", locale, "config", config),
                        AndroidResourceQuery::strings),
                tool("get_android_resource",
                        "Read raw variants including references, paths and up to 8 bag items per variant.",
                        Map.of("resource", resource, "locale", locale, "locales", locales, "config", config,
                                "itemOffset", Map.of("type", "integer", "minimum", 0)), AndroidResourceQuery::detail),
                tool("find_android_resource_usages",
                        "Direct usages. Code: internal/name.class, method=name+descriptor, zero-based instruction. "
                                + "XML: one-based line. candidate=true means unconfirmed.",
                        Map.of("resource", resource), AndroidResourceQuery::usages),
                tool("get_android_style",
                        "Style attributes in child-to-parent order, including aliases and shadowed definitions. "
                                + "Prefers config, then locale, then default. Reports actual config and chain status.",
                        Map.of("resource", resource, "locale", locale, "config", config), AndroidResourceQuery::style));
    }

    // 统一定义字符串参数.
    private static Map<String, Object> text(String description) {
        return Map.of("type", "string", "description", description);
    }

    /** 查询只写入本次请求的结果页, 由入口统一处理读取异常. */
    @FunctionalInterface
    private interface Query {
        /** 在当前请求选定的工作区执行查询. */
        void run(AndroidResourcePage page) throws IOException;
    }

    // 所有资源定位工具都要求 resource, 清单和列表工具不要求.
    private static McpToolDefinition tool(String name, String description, Map<String, Object> fields, Query query) {
        var properties = new LinkedHashMap<>(fields);
        properties.put("workspaceId", text("APK workspace ID; defaults to the active workspace"));
        properties.put("offset", Map.of("type", "integer", "minimum", 0));
        properties.put("limit", Map.of("type", "integer", "minimum", 1, "maximum", AndroidResourcePage.MAX_LIMIT,
                "default", AndroidResourcePage.DEFAULT_LIMIT, "description", "Use nextOffset for continuation"));
        Map<String, Object> schema = Map.of("type", "object", "properties", properties,
                "required", fields.containsKey("resource") ? List.of("resource") : List.of(),
                "additionalProperties", false);
        return new McpToolDefinition(name, description, schema, (context, args) -> {
            var session = ClassResolver.session(context, args);
            var workspace = session.workspace();
            Map<String, Object> details = Map.of("workspaceId", session.id());
            if (workspace.isClosed()) {
                throw new McpToolException("WORKSPACE_CLOSED", "Workspace is closed", details);
            }
            if (workspace.kind() != WorkspaceKind.APK) {
                throw new McpToolException("NOT_APK_WORKSPACE", "An APK workspace is required", details);
            }
            var page = new AndroidResourcePage(session, args);
            try {
                query.run(page);
            } catch (IOException e) {
                var failure = workspace.isClosed()
                        ? new McpToolException("WORKSPACE_CLOSED", "Workspace is closed", details)
                        : new McpToolException("ANDROID_READ_FAILED", "Failed to read APK data", details);
                failure.initCause(e);
                throw failure;
            }
            if (workspace.isClosed()) {
                throw new McpToolException("WORKSPACE_CLOSED", "Workspace is closed", details);
            }
            return page.result();
        });
    }
}
