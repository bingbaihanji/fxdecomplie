package com.bingbaihanji.soka.plugins.resources;

import com.bingbaihanji.soka.api.android.AndroidResources.Entry;
import com.bingbaihanji.soka.api.android.AndroidResources.Variant;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 按包和完整配置分组输出字符串, 不将同语言的横竖屏或版本变体合并. */
final class ResourceExportStrings {
    // 分组只保存原始快照的引用, 不缓存生成的 XML 或 CSV.
    private final Map<Group, List<Row>> groups = new LinkedHashMap<>();

    // 配置名已包含语言限定符, 缺失时使用语言标记.
    void add(Entry entry, Variant variant) {
        Group group = new Group(entry.packageName(), variant.config(), variant.locale());
        groups.computeIfAbsent(group, key -> new ArrayList<>()).add(new Row(entry, variant));
    }

    // 先记录每组最终的 XML 路径, 再生成统一的翻译清单.
    void write(ResourceExportZip out) throws IOException {
        if (groups.isEmpty()) {
            return;
        }
        Map<Group, String> paths = new LinkedHashMap<>();
        for (var group : groups.entrySet()) {
            paths.put(group.getKey(), out.begin(group.getKey().path()));
            try (Writer xml = out.writer()) {
                xml.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<resources>\n");
                for (Row row : group.getValue()) {
                    xml.write("    <string name=\"");
                    escapeXml(xml, row.entry().name());
                    xml.write("\">");
                    escapeXml(xml, row.variant().value());
                    xml.write("</string>\n");
                }
                xml.write("</resources>\n");
            }
        }
        out.begin("strings.csv");
        try (Writer csv = out.writer()) {
            csv.write("id,packageName,name,locale,config,value,xml\r\n");
            for (var group : groups.entrySet()) {
                for (Row row : group.getValue()) {
                    Entry entry = row.entry();
                    Variant variant = row.variant();
                    writeRow(csv, entry.hex(), entry.packageName(), entry.name(), variant.locale(),
                            variant.config(), variant.value(), paths.get(group.getKey()));
                }
            }
        }
    }

    // 按 XML 1.0 转义内容和属性, 非法字符只在 XML 中替换, 原值仍保存在 JSON 中.
    private static void escapeXml(Writer xml, String text) throws IOException {
        int start = 0;
        for (int i = 0; i < text.length(); ) {
            int code = text.codePointAt(i);
            String escape = switch (code) {
                case '&' -> "&amp;";
                case '<' -> "&lt;";
                case '>' -> "&gt;";
                case '"' -> "&quot;";
                case '\'' -> "&apos;";
                case '\r' -> "&#13;";
                case '\n' -> "&#10;";
                case '\t' -> "&#9;";
                default -> code < 32 || code >= 0xd800 && code <= 0xdfff || code == 0xfffe || code == 0xffff
                        ? "\ufffd" : null;
            };
            if (escape != null) {
                xml.write(text, start, i - start);
                xml.write(escape);
                start = i + 1;
            }
            i += Character.charCount(code);
        }
        xml.write(text, start, text.length() - start);
    }

    // 所有字段均加引号并转义内嵌双引号, 避免电子表格将不可信资源当作公式执行.
    private static void writeRow(Writer csv, String... fields) throws IOException {
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) {
                csv.write(',');
            }
            csv.write('"');
            String field = Objects.toString(fields[i], "");
            String trimmed = field.stripLeading();
            if (!trimmed.isEmpty() && "=+-@".indexOf(trimmed.charAt(0)) >= 0) {
                csv.write('\'');
            }
            int start = 0;
            for (int quote = field.indexOf('"'); quote >= 0; quote = field.indexOf('"', start)) {
                csv.write(field, start, quote - start);
                csv.write("\"\"");
                start = quote + 1;
            }
            csv.write(field, start, field.length() - start);
            csv.write('"');
        }
        csv.write("\r\n");
    }

    /** 同一 XML 中共享包名和限定符的字符串. */
    private record Group(String packageName, String config, String locale) {
        // 路径段独立校验, 防止来自资源表的包名和配置名引入目录跳转.
        private String path() throws IOException {
            String pkg = packageName == null || packageName.isBlank() ? "_default" : packageName;
            String qualifier = config == null || config.isBlank() || "default".equals(config) ? locale : config;
            String folder = qualifier == null || qualifier.isBlank() || "default".equals(qualifier)
                    ? "values" : "values-" + ResourceExportZip.segment(qualifier);
            return "strings/" + ResourceExportZip.segment(pkg) + "/" + folder + "/strings.xml";
        }
    }

    /** 一个资源编号下的单个字符串变体. */
    private record Row(Entry entry, Variant variant) { }
}
