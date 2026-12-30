package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.api.android.AndroidResources.Entry;
import com.bingbaihanji.soka.api.android.AndroidResources.Variant;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.ui.android.ResourcePreview;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.scene.control.Label;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 资源悬浮快照, 后台准备少量配置与一张缩略图, 在 FX 线程创建控件. */
record ResourceHoverPreview(Entry entry, List<Variant> rows, Image thumbnail) {
    // 完整配置列表通过资源浏览器查看.
    private static final int MAX_ROWS = 5;

    // 优先保留当前语言和默认配置, 其余位置先覆盖不同语言, 再补充密度等变体.
    static ResourceHoverPreview load(Workspace workspace, Entry entry, Locale locale) {
        List<Variant> all = entry.variants();
        List<Variant> rows = new ArrayList<>(MAX_ROWS);
        all.stream().filter(v -> "default".equals(v.config())).findFirst().ifPresent(rows::add);
        prefer(all, rows, locale);
        prefer(all, rows, Locale.US);
        prefer(all, rows, Locale.SIMPLIFIED_CHINESE);
        for (Variant variant : all) {
            if (rows.size() >= MAX_ROWS || Thread.currentThread().isInterrupted()) {
                break;
            }
            if (rows.stream().noneMatch(row -> row.locale().equals(variant.locale()))) {
                rows.add(variant);
            }
        }
        for (Variant variant : all) {
            if (rows.size() >= MAX_ROWS || Thread.currentThread().isInterrupted()) {
                break;
            }
            if (!rows.contains(variant)) {
                rows.add(variant);
            }
        }
        Image image = null;
        if (!Thread.currentThread().isInterrupted() && !workspace.isClosed()
                && ("drawable".equals(entry.type()) || "mipmap".equals(entry.type()))) {
            for (Variant row : rows) {
                if (!row.path().isBlank() && !row.path().toLowerCase(Locale.ROOT).endsWith(".xml")) {
                    image = ResourcePreview.readImage(workspace, row.path());
                    break;
                }
            }
        }
        return new ResourceHoverPreview(entry, List.copyOf(rows), image);
    }

    // 精确地区优先, 同一语言不重复占用有限的预览行.
    private static void prefer(List<Variant> all, List<Variant> rows, Locale locale) {
        String language = locale.getLanguage();
        String tag = locale.toLanguageTag();
        if (language.isEmpty() || rows.stream().anyMatch(v -> v.locale().equalsIgnoreCase(tag))) {
            return;
        }
        all.stream().filter(v -> v.locale().equalsIgnoreCase(tag)).findFirst()
                .or(() -> all.stream().filter(v -> v.locale().equalsIgnoreCase(language)).findFirst())
                .filter(v -> !rows.contains(v)).ifPresent(rows::add);
    }

    // 弹窗不抢焦点, 显示编号, 包名, 配置值和可用的操作.
    VBox content(boolean candidate) {
        var card = new VBox(6);
        card.setMouseTransparent(true);
        card.setStyle("-fx-background-color: #20252e; -fx-border-color: #485569; -fx-padding: 12;"
                + "-fx-background-radius: 7; -fx-border-radius: 7;");
        var title = label("@" + entry.key(), "#92ceff");
        title.setStyle("-fx-font-weight: bold; -fx-font-size: 14px;");
        card.getChildren().addAll(title, label(entry.hex() + "    " + entry.packageName(), "#aebed2"));
        if (candidate) {
            card.getChildren().add(label(I18nUtil.getString("apk.hover.candidate"), "#ffcb80"));
        }
        for (Variant row : rows) {
            String config = "default".equals(row.config()) ? I18nUtil.getString("apk.hover.default") : row.config();
            if (!"default".equals(row.locale()) && config.replace("-r", "-").equalsIgnoreCase(row.locale())) {
                config = row.locale();
            }
            String value = row.path().isBlank() ? row.value() : row.path();
            if (!row.items().isEmpty()) {
                value = I18nUtil.getString("apk.hover.items", row.items().size());
            }
            var line = label("[" + config + "]  " + shorten(value), "#e2eaf4");
            if ("color".equals(entry.type())) {
                ResourcePreview.color(value).ifPresent(color -> {
                    var swatch = new Rectangle(22, 14, color);
                    swatch.setStroke(Color.web("#91a1b6"));
                    line.setGraphic(swatch);
                });
            }
            card.getChildren().add(line);
        }
        if (thumbnail != null) {
            card.getChildren().add(new ImageView(thumbnail));
        }
        int remaining = entry.variants().size() - rows.size();
        if (remaining > 0) {
            card.getChildren().add(label(I18nUtil.getString("apk.hover.more", remaining), "#aebed2"));
        }
        card.getChildren().add(label(I18nUtil.getString("apk.hover.actions"), "#87d9c3"));
        return card;
    }

    // 拼接前先截断大字符串, 避免在 FX 线程复制整份资源值.
    private static String shorten(String text) {
        return text.length() > 160 ? text.substring(0, 160) + "..." : text;
    }

    // 限制每行排版开销, 防止多行资源或超长文本撑满屏幕.
    private static Label label(String text, String color) {
        var label = new Label(shorten(text).replace('\n', ' ').replace('\r', ' '));
        label.setTextFill(Color.web(color));
        label.setMaxWidth(390);
        label.setMaxHeight(44);
        label.setWrapText(true);
        return label;
    }
}
