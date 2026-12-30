package com.bingbaihanji.soka.plugins.mcp.tool;

import com.bingbaihanji.soka.api.android.AndroidResourceChain;
import com.bingbaihanji.soka.api.android.AndroidResources.Entry;
import com.bingbaihanji.soka.api.android.AndroidResources.Item;
import com.bingbaihanji.soka.api.android.AndroidResources.Table;
import com.bingbaihanji.soka.api.android.AndroidResources.Variant;
import com.bingbaihanji.soka.service.android.AndroidResourceService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 将工作区资源快照投影为紧凑的 MCP 结果, 不保留跨请求缓存. */
final class AndroidResourceQuery {
    // 单次别名解析的语言数上限.
    static final int MAX_LOCALES = 16;
    // 复合资源按变体分页, 每个变体另有独立的子项窗口.
    private static final int ITEM_LIMIT = 8;

    // 禁止实例化.
    private AndroidResourceQuery() {
        throw new AssertionError();
    }

    // 逐语言跟随别名, 即使未命中也保留请求语言和终止原因.
    static void resolve(AndroidResourcePage page) throws IOException {
        Table table = table(page);
        Entry root = resource(page, table);
        for (String locale : locales(page, List.of("default"))) {
            var row = page.row();
            if (row == null) {
                continue;
            }
            var chain = AndroidResourceChain.follow(table, root, locale, "", false);
            row.put("requestedLocale", locale);
            status(row, chain);
            row.put("chain", chain.steps().stream().map(step -> step.entry().hex()).toList());
            if (!chain.steps().isEmpty()) {
                var last = chain.steps().getLast();
                row.put("target", page.text(last.entry().key()));
                variant(page, row, last.variant());
            }
        }
    }

    // 单个资源只输出第一个匹配配置, 避免多语言词条占满搜索页.
    static void search(AndroidResourcePage page) throws IOException {
        list(page, false);
    }

    // 字符串按语言和配置逐条输出, 保留同名不同配置的值.
    static void strings(AndroidResourcePage page) throws IOException {
        list(page, true);
    }

    // 在资源表原始顺序上过滤和计数, 不为整张表构造中间集合.
    private static void list(AndroidResourcePage page, boolean strings) throws IOException {
        Table table = table(page);
        String type = strings ? "string" : McpArgs.optionalString(page.args, "type", "");
        String token = McpArgs.optionalString(page.args, "query", "");
        String query = token.toLowerCase(Locale.ROOT);
        String config = McpArgs.optionalString(page.args, "config", "");
        List<String> locales = localeFilter(page);
        var exact = table.resolve(token);
        for (Entry entry : table.entries()) {
            if (!type.isEmpty() && !type.equalsIgnoreCase(entry.type())) {
                continue;
            }
            boolean named = query.isEmpty() || (exact.isPresent() && entry.id() == exact.get().id())
                    || contains(entry.name(), query) || (!strings && (contains(entry.key(), query)
                    || contains(entry.packageName(), query) || Integer.toUnsignedString(entry.id()).contains(query)
                    || entry.hex().contains(query)));
            for (Variant variant : entry.variants()) {
                if (excluded(variant, config, locales)) {
                    continue;
                }
                if (!named && !(strings ? contains(variant.value(), query) : matchesText(variant, query))) {
                    continue;
                }
                var row = page.row();
                if (row != null) {
                    identify(page, row, entry);
                    variant(page, row, variant);
                }
                if (!strings) {
                    break;
                }
            }
        }
    }

    // 详情不跟随引用, 保留每项的原始标识和复合值.
    static void detail(AndroidResourcePage page) throws IOException {
        Entry entry = resource(page, table(page));
        int start = McpArgs.intValue(page.args, "itemOffset", 0, 0, Integer.MAX_VALUE);
        String config = McpArgs.optionalString(page.args, "config", "");
        List<String> locales = localeFilter(page);
        for (Variant variant : entry.variants()) {
            if (excluded(variant, config, locales)) {
                continue;
            }
            var row = page.row();
            if (row == null) {
                continue;
            }
            variant(page, row, variant);
            var items = variant.items();
            if (!items.isEmpty()) {
                int end = (int) Math.min(items.size(), (long) start + ITEM_LIMIT);
                var values = new ArrayList<Map<String, Object>>();
                for (int i = start; i < end; i++) {
                    var value = new LinkedHashMap<String, Object>();
                    item(page, value, items.get(i));
                    values.add(value);
                }
                row.put("items", values);
                row.put("itemOffset", start);
                row.put("nextItemOffset", end < items.size() ? end : null);
            }
        }
    }

    // 引用索引只在用法工具中触发. 指令序号和 XML 行号均沿用插件原始基数.
    static void usages(AndroidResourcePage page) throws IOException {
        Entry entry = resource(page, table(page));
        for (var usage : AndroidResourceService.usages(page.workspace, entry.id())) {
            var row = page.row();
            if (row != null) {
                row.put("kind", page.text(usage.kind()));
                row.put("candidate", usage.candidate());
                row.put("path", page.text(usage.path()));
                if (usage.instruction() >= 0) {
                    row.put("method", page.text(usage.method()));
                    row.put("instruction", usage.instruction());
                } else if (usage.line() > 0) {
                    row.put("line", usage.line());
                } else if (!usage.method().isEmpty()) {
                    row.put("sourceResource", page.text(usage.method()));
                }
            }
        }
    }

    // 展开父链, 按声明层级保留同一属性的不同值, 不伪造运行时合并结果.
    static void style(AndroidResourcePage page) throws IOException {
        Table table = table(page);
        Entry root = resource(page, table);
        if (!"style".equals(root.type())) {
            throw new McpToolException("INVALID_ARGUMENT", "Expected a style resource", Map.of("id", root.hex()));
        }
        String locale = McpArgs.optionalString(page.args, "locale", "default");
        String config = McpArgs.optionalString(page.args, "config", "");
        var chain = AndroidResourceChain.follow(table, root, locale, config, true);
        status(page.data, chain);
        var sources = new ArrayList<Map<String, Object>>();
        for (var step : chain.steps()) {
            var source = new LinkedHashMap<String, Object>();
            source.put("id", step.entry().hex());
            source.put("key", page.text(step.entry().key()));
            variant(page, source, step.variant());
            sources.add(source);
            for (Item attribute : step.variant().items()) {
                var row = page.row();
                if (row != null) {
                    row.put("owner", step.entry().hex());
                    item(page, row, attribute);
                }
            }
        }
        page.data.put("chain", sources);
    }

    // 清单和组件不调用此入口. 缺少插件与资源名未命中是两种不同错误.
    private static Table table(AndroidResourcePage page) throws IOException {
        if (!AndroidResourceService.available(page.workspace)) {
            throw new McpToolException("ANDROID_RESOURCES_UNAVAILABLE",
                    "No resource table. Enable the Android resources plugin and reopen the APK, "
                            + "or check APK loading warnings.", Map.of("workspaceId", page.data.get("workspaceId")));
        }
        return AndroidResourceService.table(page.workspace);
    }

    // 名称歧义及编号格式只由宿主提供的表判断.
    private static Entry resource(AndroidResourcePage page, Table table) {
        String token = McpArgs.requireString(page.args, "resource");
        Entry entry = table.resolve(token).orElseThrow(() -> new McpToolException("ANDROID_RESOURCE_NOT_FOUND",
                "Unknown or ambiguous resource; try a package-qualified name or ID", Map.of()));
        identify(page, page.data, entry);
        return entry;
    }

    // 校验语言列表, 单语言过滤条件与列表不能同时指定.
    private static List<String> locales(AndroidResourcePage page, List<String> fallback) {
        Object value = page.args.get("locales");
        if (page.args.containsKey("locale")) {
            if (value != null) {
                throw new McpToolException("INVALID_ARGUMENT", "Use either locale or locales", Map.of());
            }
            value = List.of(McpArgs.requireString(page.args, "locale"));
        }
        if (value == null) {
            return fallback;
        }
        if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > MAX_LOCALES) {
            throw new McpToolException("INVALID_ARGUMENT", "Expected 1 to " + MAX_LOCALES + " locales", Map.of());
        }
        var tags = new ArrayList<String>();
        for (Object tag : list) {
            if (!(tag instanceof String text) || text.isBlank() || text.length() > 64) {
                throw new McpToolException("INVALID_ARGUMENT", "Expected a non-empty locale tag", Map.of());
            }
            tags.add(text.strip());
        }
        return tags;
    }

    // 列表查询只需归一化一次, 解析查询则保留原始请求语言用于回显.
    private static List<String> localeFilter(AndroidResourcePage page) {
        return locales(page, List.of()).stream().map(AndroidResourceChain::normalize).toList();
    }

    // 列表过滤必须精确命中, 不使用解析工具的语言回退策略.
    private static boolean excluded(Variant variant, String config, List<String> locales) {
        return (!config.isEmpty() && !config.equalsIgnoreCase(variant.config()))
                || (!locales.isEmpty() && !locales.contains(AndroidResourceChain.normalize(variant.locale())));
    }

    // 除文本和文件路径外也允许按复合项的键和值搜索.
    private static boolean matchesText(Variant variant, String query) {
        if (contains(variant.value(), query) || contains(variant.path(), query)
                || contains(variant.locale(), query) || contains(variant.config(), query)) {
            return true;
        }
        for (Item item : variant.items()) {
            if (contains(item.key(), query) || contains(item.value(), query)) {
                return true;
            }
        }
        return false;
    }

    // 使用固定区域规则进行子串匹配.
    private static boolean contains(String value, String query) {
        return value.toLowerCase(Locale.ROOT).contains(query);
    }

    // 资源编号始终以八位十六进制表示, 避免负数编号歧义.
    private static void identify(AndroidResourcePage page, Map<String, Object> row, Entry entry) {
        row.put("id", entry.hex());
        row.put("packageName", page.text(entry.packageName()));
        row.put("type", page.text(entry.type()));
        row.put("name", page.text(entry.name()));
        row.put("variantCount", entry.variants().size());
    }

    // 只输出适用字段, 文件值不重复输出相同路径.
    private static void variant(AndroidResourcePage page, Map<String, Object> row, Variant variant) {
        row.put("locale", page.text(variant.locale()));
        row.put("config", page.text(variant.config()));
        if (!variant.path().isEmpty()) {
            row.put("path", page.text(variant.path()));
        } else if (variant.items().isEmpty() || !variant.value().isEmpty()) {
            row.put("value", page.text(variant.value()));
        }
        putId(row, "reference", variant.reference());
        if (variant.themeAttribute()) {
            row.put("themeAttribute", true);
        }
        putId(row, "parent", variant.parent());
        if (!variant.items().isEmpty()) {
            row.put("itemCount", variant.items().size());
        }
    }

    // 保留属性原始键和可能存在的值引用.
    private static void item(AndroidResourcePage page, Map<String, Object> row, Item item) {
        row.put("key", page.text(item.key()));
        putId(row, "keyId", item.keyId());
        row.put("value", page.text(item.value()));
        putId(row, "reference", item.reference());
    }

    // 区分正常结束, 环, 外部引用与深度限制.
    private static void status(Map<String, Object> row, AndroidResourceChain chain) {
        row.put("status", chain.status());
        putId(row, "stoppedAt", chain.stoppedAt());
    }

    // 零值表示没有引用, 不写入结果.
    private static void putId(Map<String, Object> row, String name, int id) {
        if (id != 0) {
            row.put(name, "0x%08x".formatted(id));
        }
    }
}
