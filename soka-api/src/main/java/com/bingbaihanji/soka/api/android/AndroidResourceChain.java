package com.bingbaihanji.soka.api.android;

import com.bingbaihanji.soka.api.android.AndroidResources.Entry;
import com.bingbaihanji.soka.api.android.AndroidResources.Table;
import com.bingbaihanji.soka.api.android.AndroidResources.Variant;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/** 一次资源解析经过的配置, 终止原因和未继续展开的编号. */
public record AndroidResourceChain(List<Step> steps, String status, int stoppedAt) {
    /** 固化路径以便多个消费者共享. */
    public AndroidResourceChain {
        steps = List.copyOf(steps);
    }

    // 即使没有环也限制单次展开长度.
    private static final int MAX_DEPTH = 32;

    /** 记录每一步实际命中的变体, 区分别名跳转和父样式跳转. */
    public record Step(Entry entry, Variant variant) { }

    /** 以原始请求语言逐层选择, 默认别名仍能指向本地化的目标. */
    public static AndroidResourceChain follow(Table table, Entry root, String locale, String config, boolean style) {
        var visited = new HashSet<Integer>();
        var steps = new ArrayList<Step>();
        Entry entry = root;
        while (true) {
            if (!visited.add(entry.id())) {
                return new AndroidResourceChain(steps, "cycle", entry.id());
            }
            if (steps.size() >= MAX_DEPTH) {
                return new AndroidResourceChain(steps, "depthLimit", entry.id());
            }
            if (style && !"style".equals(entry.type())) {
                return new AndroidResourceChain(steps, "notStyle", entry.id());
            }
            Variant variant = select(entry, locale, config);
            if (variant == null) {
                return new AndroidResourceChain(steps, "noVariant", entry.id());
            }
            steps.add(new Step(entry, variant));
            if (variant.themeAttribute()) {
                return new AndroidResourceChain(steps, "themeRequired", variant.reference());
            }
            int next = variant.reference();
            if (style && next == 0) {
                next = variant.parent();
            }
            if (next == 0) {
                return new AndroidResourceChain(steps, "ok", 0);
            }
            entry = table.find(next).orElse(null);
            if (entry == null) {
                return new AndroidResourceChain(steps, "missingReference", next);
            }
        }
    }

    // 显式配置优先, 否则按语言标签, 基础语言, 默认值回退. 同语言优先无限定符的配置.
    private static Variant select(Entry entry, String locale, String config) {
        String requested = normalize(locale);
        int dash = requested.indexOf('-');
        String language = dash < 0 ? requested : requested.substring(0, dash);
        int best = Integer.MAX_VALUE;
        Variant selected = null;
        for (Variant variant : entry.variants()) {
            if (variant.config().equalsIgnoreCase(config)) {
                return variant;
            }
            String tag = normalize(variant.locale());
            int rank;
            if (tag.equals(requested)) {
                rank = 0;
            } else if (tag.equals(language)) {
                rank = 2;
            } else if ("default".equals(tag)) {
                rank = 4;
            } else {
                continue;
            }
            // 没有设备环境时不能把夜间, 密度或版本专属值当作通用默认值.
            String qualifiers = normalize(variant.config());
            if (!qualifiers.equals(tag) && !qualifiers.replaceFirst("^([a-z]{2,3})-r", "$1-").equals(tag)
                    && !qualifiers.equals("b+" + tag.replace('-', '+'))) {
                continue;
            }
            if (rank < best) {
                selected = variant;
                best = rank;
            }
        }
        return selected;
    }

    /** 输入允许使用区域设置常见的下划线分隔形式. */
    public static String normalize(String tag) {
        return tag.replace('_', '-').toLowerCase(Locale.ROOT);
    }
}
