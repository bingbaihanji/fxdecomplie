package com.bingbaihanji.fxdecomplie.mcp.tool;

import com.bingbaihanji.fxdecomplie.model.workspace.WorkspaceKind;
import com.bingbaihanji.fxdecomplie.model.android.ApkComponent;
import com.bingbaihanji.fxdecomplie.model.android.ApkInfo;
import com.bingbaihanji.fxdecomplie.model.android.DexInfo;
import com.bingbaihanji.fxdecomplie.service.workspace.WorkspaceSession;
import com.bingbaihanji.fxdecomplie.model.workspace.Workspace;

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
                                "description", "Optional APK workspace id; active workspace is used when omitted")),
                "additionalProperties", false);
        return new McpToolDefinition(
                "get_android_info",
                "Read-only APK summary: package/version/SDK/permissions/components/dex metadata. "
                        + "List fields are capped; total/truncated fields report actual sizes.",
                schema,
                (context, args) -> {
                    WorkspaceSession session = ClassResolver.session(context, args);
                    if (session.workspace().isClosed()) {
                        throw new McpToolException("WORKSPACE_CLOSED",
                                "Workspace is closed", Map.of("workspaceId", session.id()));
                    }
                    if (session.workspace().kind() != WorkspaceKind.APK) {
                        throw new McpToolException("NOT_ANDROID_WORKSPACE",
                                "Workspace is not an APK", Map.of("workspaceId", session.id()));
                    }
                    ApkInfo info = session.workspace().androidInfo().orElseThrow(
                            () -> new McpToolException("NO_ANDROID_INFO",
                                    "APK info is unavailable", Map.of("workspaceId", session.id())));
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("workspaceId", session.id());
                    data.put("packageName", info.packageName());
                    data.put("versionName", info.versionName());
                    data.put("versionCode", info.versionCode());
                    data.put("minSdk", info.minSdk());
                    data.put("targetSdk", info.targetSdk());
                    data.put("compileSdk", info.compileSdk());
                    data.put("applicationLabel", info.applicationLabel());
                    data.put("applicationClass", info.applicationClass());
                    data.put("mainActivity", info.mainActivity());
                    data.put("permissions", limit(info.permissions()));
                    data.put("permissionsTotal", info.permissions().size());
                    data.put("components", componentMaps(limit(info.components())));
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

    private static List<Map<String, Object>> componentMaps(List<ApkComponent> components) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (ApkComponent component : components) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", component.type().name());
            item.put("name", component.name());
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
