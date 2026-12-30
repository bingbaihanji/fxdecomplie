package com.bingbaihanji.soka.plugins.mcp.tool;

import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.workspace.WorkspaceSession;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 单次 APK 查询的分页结果, 只为当前页构造明细. */
final class AndroidResourcePage {
    // 限制记录数和文本量, 长记录提前结束本页但不跳过下一条.
    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 50;
    private static final int MAX_TEXT = 24_000;
    private static final int MAX_FIELD = 512;

    // 在请求开始时固定工作区, 不随界面切换.
    final Workspace workspace;
    // 原始参数和查询特有的结果字段.
    final Map<String, Object> args;
    final Map<String, Object> data = new LinkedHashMap<>();
    // 分页窗口和实际命中数.
    private final int offset;
    private final int limit;
    private final List<Map<String, Object>> items = new ArrayList<>();
    private int total;
    // 当前页已经输出的文本长度.
    private int chars;

    // 在读取资源前校验分页参数.
    AndroidResourcePage(WorkspaceSession session, Map<String, Object> args) {
        this.workspace = session.workspace();
        this.args = args;
        data.put("workspaceId", session.id());
        offset = McpArgs.intValue(args, "offset", 0, 0, Integer.MAX_VALUE);
        limit = McpArgs.intValue(args, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT);
    }

    // 每条匹配记录计数一次, 页外返回 null 以跳过字段转换.
    Map<String, Object> row() {
        if (total++ < offset || items.size() >= limit || (!items.isEmpty() && chars >= MAX_TEXT)) {
            return null;
        }
        var item = new LinkedHashMap<String, Object>();
        items.add(item);
        return item;
    }

    // 控制来自 APK 的文本长度, 不切断代理对.
    String text(String value) {
        if (value.length() > MAX_FIELD) {
            int end = Character.isHighSurrogate(value.charAt(MAX_FIELD - 1)) ? MAX_FIELD - 1 : MAX_FIELD;
            value = value.substring(0, end) + "...";
            data.put("truncated", true);
        }
        chars += value.length();
        return value;
    }

    // 使用实际输出条数计算下一页, 避免按请求上限跨过未返回的记录.
    McpToolResult result() {
        int end = offset + items.size();
        data.put("items", items);
        data.put("total", total);
        data.put("offset", offset);
        data.put("limit", limit);
        data.put("hasMore", end < total);
        data.put("nextOffset", end < total ? end : null);
        return McpToolResult.ok(data);
    }
}
