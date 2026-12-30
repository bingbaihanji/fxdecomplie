package com.bingbaihanji.soka.ui.android;

import com.bingbaihanji.soka.api.android.AndroidResources.Entry;
import com.bingbaihanji.soka.api.android.AndroidResources.Item;
import com.bingbaihanji.soka.api.android.AndroidResources.Table;
import com.bingbaihanji.soka.api.android.AndroidResources.Variant;

import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 当前窗口的分类计数和样式反查表, 只引用服务已有的条目. */
final class ResourceBrowserData {
    // 工作区资源表
    final Table table;
    // 按名称排序的分类
    final Map<String, Integer> counts = new TreeMap<>();
    // 同一子样式可能在多个配置下声明相同父样式
    private final Map<Integer, Set<Integer>> children = new HashMap<>();

    // 在后台构建分类和直接继承关系
    ResourceBrowserData(Table table) throws InterruptedIOException {
        this.table = table;
        for (Entry entry : table.entries()) {
            checkCancelled();
            counts.merge(entry.type(), 1, Integer::sum);
            if (entry.type().equals("style")) {
                for (Variant variant : entry.variants()) {
                    if (variant.parent() != 0) {
                        children.computeIfAbsent(variant.parent(), key -> new LinkedHashSet<>()).add(entry.id());
                    }
                }
            }
        }
    }

    // 只展开一层, 让用户逐项选择配置并避免循环引用造成递归
    Set<Integer> children(int id) {
        return children.getOrDefault(id, Set.of());
    }

    // 优先复用服务对 Java, Smali 和 XML 符号的判定, 其余按子串查找
    List<Entry> filter(String type, String query) throws InterruptedIOException {
        if (query.isEmpty() && type.isEmpty()) {
            return table.entries();
        }
        var exact = table.resolve(query);
        if (exact.isPresent()) {
            Entry entry = exact.get();
            return type.isEmpty() || entry.type().equals(type) ? List.of(entry) : List.of();
        }
        String needle = query.toLowerCase(Locale.ROOT);
        List<Entry> matches = new ArrayList<>();
        for (Entry entry : table.entries()) {
            checkCancelled();
            if ((type.isEmpty() || type.equals(entry.type())) && (needle.isEmpty() || matches(entry, needle))) {
                matches.add(entry);
            }
        }
        return List.copyOf(matches);
    }

    // 不拼接或常驻保存全表的字符串副本
    private static boolean matches(Entry entry, String needle) {
        if (contains(entry.key(), needle) || contains(entry.packageName(), needle)
                || Integer.toHexString(entry.id()).contains(needle)
                || Integer.toUnsignedString(entry.id()).contains(needle)
                || (needle.startsWith("0x") && entry.hex().startsWith(needle))) {
            return true;
        }
        for (Variant variant : entry.variants()) {
            if (contains(variant.config(), needle) || contains(variant.locale(), needle)
                    || contains(variant.value(), needle) || contains(variant.path(), needle)) {
                return true;
            }
            for (Item item : variant.items()) {
                if (contains(item.key(), needle) || contains(item.value(), needle)) {
                    return true;
                }
            }
        }
        return false;
    }

    // 使用固定区域规则进行大小写无关匹配
    private static boolean contains(String text, String needle) {
        return text.toLowerCase(Locale.ROOT).contains(needle);
    }

    // 在遍历期间响应快速切换或关闭
    private static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("资源浏览已取消");
        }
    }
}
