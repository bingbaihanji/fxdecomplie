package com.bingbaihanji.soka.plugins.mcp.tool;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 单份显示源码的行窗口. 行号从 1 开始, 列使用零基 UTF-16 偏移. */
final class CodeSliceText {
    // 与 get_class_source 一样保留结尾空行.
    private final String[] lines;

    // 每份源码仅按行拆分一次, 供多个命中共享.
    CodeSliceText(String source) {
        lines = source.split("\\r\\n?|\\n", -1);
    }

    // 校验外部位置, 防止错误的行号被静默吸附到文件首尾.
    Map<String, Object> around(int line, int column, int before, int after, int maxChars) {
        if (line < 1 || line > lines.length || column < 0 || column > lines[line - 1].length()) {
            throw new McpToolException("INVALID_ARGUMENT", "Position outside source",
                    Map.of("totalLines", lines.length));
        }
        var slice = window(line, line, column, before, after, maxChars);
        var data = slice.data();
        data.put("line", line);
        data.put("column", column);
        data.put("totalLines", lines.length);
        return data;
    }

    // 只收集每行首个字面命中, 多读一行即可判断是否需要续查.
    Map<String, Object> search(Pattern pattern, int startLine, int radius, int limit, int maxChars) {
        List<Integer> hits = new ArrayList<>();
        List<Integer> centers = new ArrayList<>();
        for (int row = startLine - 1; row < lines.length && hits.size() <= limit; row++) {
            var matcher = pattern.matcher(lines[row]);
            if (matcher.find()) {
                hits.add(row + 1);
                centers.add(matcher.start() + (matcher.end() - matcher.start()) / 2);
            }
        }
        // 合并相交或首尾相邻的窗口. 只对实际返回的命中行推进游标.
        List<Map<String, Object>> items = new ArrayList<>();
        int used = 0;
        int count = 0;
        int size = Math.min(limit, hits.size());
        // 为超长行的命中词及两端可能跨越的代理对保留空间.
        int minimum = pattern.pattern().length() + 2;
        while (count < size && maxChars - used >= minimum) {
            int last = count;
            while (last + 1 < size && hits.get(last + 1) - hits.get(last) <= 2 * radius + 1) {
                last++;
            }
            var slice = window(hits.get(count), hits.get(last), centers.get(count), radius, radius, maxChars - used);
            used += slice.content().length();
            var item = slice.data();
            int first = count;
            while (count <= last && hits.get(count) <= slice.endLine()) {
                count++;
            }
            item.put("hitLines", List.copyOf(hits.subList(first, count)));
            items.add(item);
            if (count <= last) {
                break;
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("hitCount", count);
        data.put("totalLines", lines.length);
        data.put("hasMore", count < hits.size());
        data.put("nextStartLine", count < hits.size() ? hits.get(count) : null);
        return data;
    }

    // 优先保留命中行. 遇到超长单行时围绕命中列截取, 而非只返回行首.
    private Slice window(int first, int last, int column, int before, int after, int maxChars) {
        int from = Math.max(1, first - before);
        int to = (int) Math.min(lines.length, (long) last + after);
        String focus = lines[first - 1];
        if (focus.length() > maxChars) {
            int start = Math.clamp(column - maxChars / 2, 0, focus.length() - maxChars);
            if (start > 0 && Character.isLowSurrogate(focus.charAt(start))) {
                start--;
            }
            int end = start + maxChars;
            if (Character.isHighSurrogate(focus.charAt(end - 1))) {
                end--;
            }
            return new Slice(first, first, start, focus.substring(start, end), true);
        }
        // 先向后容纳更多命中, 再交替扩展前后文, 不切断普通行.
        int left = first;
        int right = first;
        int remaining = maxChars - focus.length();
        while (right < last && lines[right].length() < remaining) {
            remaining -= lines[right++].length() + 1;
        }
        for (int i = 0; i < Math.max(before, after); i++) {
            if (left > from && lines[left - 2].length() < remaining) {
                remaining -= lines[left - 2].length() + 1;
                left--;
            }
            if (right < to && lines[right].length() < remaining) {
                remaining -= lines[right++].length() + 1;
            }
        }
        String content = String.join("\n", Arrays.asList(lines).subList(left - 1, right));
        return new Slice(left, right, 0, content, left > from || right < to);
    }

    /** 仅返回实际展示的行列范围, 不把预算外的上下文算入结果. */
    private record Slice(int startLine, int endLine, int startColumn, String content, boolean truncated) {
        // 组装用于源码定位的公共字段.
        private Map<String, Object> data() {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("startLine", startLine);
            data.put("endLine", endLine);
            data.put("startColumn", startColumn);
            data.put("content", content);
            data.put("truncated", truncated);
            return data;
        }
    }
}
