package com.bingbaihanji.soka.plugins.mcp.tool;

import com.bingbaihanji.soka.model.workspace.WorkspaceKind;
import com.bingbaihanji.soka.model.android.ApkComponent;
import com.bingbaihanji.soka.model.android.ApkInfo;
import com.bingbaihanji.soka.model.android.DexInfo;
import com.bingbaihanji.soka.service.workspace.WorkspaceSession;
import com.bingbaihanji.soka.service.android.AndroidXmlLinks;
import com.bingbaihanji.soka.model.workspace.Workspace;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Android (APK) 相关 MCP 工具:只读读取 APK 元数据.
 *
 * @author bingbaihanji
 */
public final class AndroidTools {

    private static final int MAX_ANDROID_LIST_ITEMS = 200;

    private AndroidTools() {
        throw new AssertionError("utility class");
    }

    public static List<McpToolDefinition> definitions() {
        return List.of(androidInfo());
    }

    private static McpToolDefinition androidInfo() {
        Map<String, Object> schema = Map.of(
                "type", "object",
                "properties", Map.of(
                        "workspaceId", Map.of("type", "string",
                                "description", "Optional APK/DEX workspace id; active workspace is used when omitted")),
                "additionalProperties", false);
        return new McpToolDefinition(
                "get_android_info",
                "APK/DEX summary: package/version/SDK/permissions/components/dex metadata. "
                        + "Conversion diagnostics describe JVM class conversion, not native DEX input. "
                        + "List fields are capped; total/truncated fields report actual sizes.",
                schema,
                (context, args) -> {
                    WorkspaceSession session = ClassResolver.session(context, args);
                    if (session.workspace().isClosed()) {
                        throw new McpToolException("WORKSPACE_CLOSED",
                                "Workspace is closed", Map.of("workspaceId", session.id()));
                    }
                    if (!session.workspace().kind().isAndroid()) {
                        throw new McpToolException("NOT_ANDROID_WORKSPACE",
                                "Workspace is not an APK or DEX", Map.of("workspaceId", session.id()));
                    }
                    Workspace workspace = session.workspace();
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("workspaceId", session.id());
                    data.put("kind", workspace.kind().name());
                    data.put("conversion", "dex2jar");
                    data.put("conversionWarnings", limit(workspace.conversionWarnings()));
                    if (workspace.kind() == WorkspaceKind.DEX) {
                        data.put("dex", dexMaps(limit(workspace.dexInfos())));
                        data.put("dexTotal", workspace.dexInfos().size());
                        data.put("classCount", workspace.androidClasses().size());
                        return McpToolResult.ok(data);
                    }
                    ApkInfo info = session.workspace().androidInfo().orElseThrow(
                            () -> new McpToolException("NO_ANDROID_INFO",
                                    "APK info is unavailable", Map.of("workspaceId", session.id())));
                    data.put("packageName", info.packageName());
                    data.put("versionName", info.versionName());
                    data.put("versionCode", info.versionCode());
                    data.put("minSdk", info.minSdk());
                    data.put("targetSdk", info.targetSdk());
                    data.put("compileSdk", info.compileSdk());
                    data.put("applicationLabel", info.applicationLabel());
                    data.put("applicationClass", info.applicationClass());
                    data.put("mainActivity", info.mainActivity());
                    putPath(data, "applicationClassPath", workspace, info.applicationClass());
                    putPath(data, "mainActivityClassPath", workspace, info.mainActivity());
                    data.put("permissions", limit(info.permissions()));
                    data.put("permissionsTotal", info.permissions().size());
                    data.put("components", componentMaps(workspace, limit(info.components())));
                    data.put("componentsTotal", info.components().size());
                    data.put("dex", dexMaps(limit(info.dexInfos())));
                    data.put("dexTotal", info.dexInfos().size());
                    data.put("classCount", info.classCount());
                    data.put("duplicateClasses", limit(info.duplicateClasses()));
                    data.put("duplicateClassesTotal", info.duplicateClasses().size());
                    data.put("warnings", limit(info.warnings()));
                    data.put("warningsTotal", info.warnings().size());
                    return McpToolResult.ok(data);
                });
    }

    private static <T> List<T> limit(List<T> values) {
        if (values == null || values.size() <= MAX_ANDROID_LIST_ITEMS) {
            return values == null ? List.of() : values;
        }
        return List.copyOf(values.subList(0, MAX_ANDROID_LIST_ITEMS));
    }

    private static void putPath(Map<String, Object> data, String key, Workspace workspace, String name) {
        var node = AndroidXmlLinks.findClass(workspace, name);
        if (node != null) {
            data.put(key, node.getFullPath());
        }
    }

    private static List<Map<String, Object>> componentMaps(Workspace workspace, List<ApkComponent> components) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (ApkComponent component : components) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", component.type().name());
            item.put("name", component.name());
            item.put("declaredName", component.declaredName());
            putPath(item, "classPath", workspace, component.name());
            item.put("exported", component.exported());
            item.put("enabled", component.enabled());
            items.add(item);
        }
        return items;
    }

    private static List<Map<String, Object>> dexMaps(List<DexInfo> dexInfos) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (DexInfo dex : dexInfos) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("entryName", dex.entryName());
            item.put("dexVersion", dex.dexVersion());
            item.put("classCount", dex.classCount());
            item.put("size", dex.size());
            item.put("sha256", dex.sha256());
            items.add(item);
        }
        return items;
    }
}
