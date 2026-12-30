package com.bingbaihanji.soka.ui.hex;

import com.bingbaihanji.soka.ui.hex.analyzer.DataAnalyzer.Result;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.canvas.Canvas;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import jfx.incubator.scene.control.richtext.RichTextArea;
import jfx.incubator.scene.control.richtext.model.SimpleViewOnlyStyledModel;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static com.bingbaihanji.soka.ui.hex.HexDetailData.tr;

/** 将分析器结果整理成有序的展示行, 分栏和紧凑文本使用相同的分类和字节序 */
record HexDetailValues(List<Section> sections) {
    /** 未配对的值跨列显示, 色值仅用作色块 */
    private record Row(String name, String tone, String value, String bigEndian, Color sample) {
    }

    /** 每个分类同时对应一个页签和一段可选择文本 */
    private record Section(String title, List<Row> rows) {
    }

    // 只合并相邻且名称一致的 LE 和 BE, 独立结果保留原始标签和值
    static HexDetailValues create(HexDetailData data) {
        var numbers = new ArrayList<Row>();
        var strings = new ArrayList<Row>();
        var times = new ArrayList<Row>();
        var structures = new ArrayList<Row>();
        List<Result> results = data.results();
        for (int i = 0; i < results.size(); i++) {
            Result result = results.get(i);
            String name = result.label();
            String bigEndian = null;
            if (name.endsWith(" LE") && i + 1 < results.size()) {
                String base = name.substring(0, name.length() - 3);
                if (results.get(i + 1).label().equals(base + " BE")) {
                    name = base;
                    bigEndian = results.get(++i).value();
                }
            }
            String value = result.value();
            switch (name) {
                case "ASCII", "UTF-8", "UTF-16LE", "UTF-16BE" ->
                        strings.add(new Row(name, "gold", value, bigEndian, null));
                case "UUID", "Windows GUID" -> strings.add(new Row(name, "violet", value, bigEndian, null));
                case "Unix s", "Unix ms" -> times.add(new Row(name, "blue", value, bigEndian, null));
                case "RGBA", "ARGB" -> times.add(new Row(name, "violet", value, bigEndian, result.color()));
                case "Float", "Double" -> numbers.add(new Row(name, "gold", value, bigEndian, null));
                case "Binary" -> numbers.add(new Row(name, "violet", value, bigEndian, null));
                case "Raw Byte" -> numbers.add(new Row(name, "blue", value, bigEndian, null));
                default -> numbers.add(new Row(name, "green", value, bigEndian, null));
            }
        }
        // 成对的数据排在前面, 单字节结果不混入大小端对照区
        numbers.sort(Comparator.comparing(row -> row.bigEndian() == null));
        for (var region : data.regions()) {
            structures.add(new Row(region.name(), "violet", HexDetailData.describe(region), null, null));
        }
        return new HexDetailValues(List.of(new Section(tr("numbers"), numbers), new Section(tr("strings"), strings),
                new Section(tr("timeColors"), times), new Section(tr("regions"), structures)));
    }

    // 分类独立滚动, 切换时保留各自阅读位置
    TabPane columns() {
        var tabs = new TabPane();
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        tabs.setMinSize(0, 0);
        for (Section section : sections) {
            tabs.getTabs().add(new Tab(section.title(), table(section)));
        }
        return tabs;
    }

    // 当列含义改变时另起表头, 避免把单值误认为小端数据
    private static ScrollPane table(Section section) {
        var rows = new VBox();
        if (section.rows().isEmpty()) {
            rows.getChildren().add(cell(tr("none"), "muted"));
        }
        boolean paired = false;
        for (Row row : section.rows()) {
            boolean hasPair = row.bigEndian() != null;
            if (rows.getChildren().isEmpty() || paired != hasPair) {
                paired = hasPair;
                rows.getChildren().add(header(paired));
            }
            var line = grid();
            line.getStyleClass().add("value-row");
            line.add(cell(row.name(), row.tone()), 0, 0);
            if (paired) {
                line.add(number(row.value()), 1, 0);
                line.add(number(row.bigEndian()), 2, 0);
            } else {
                var value = cell(row.value(), "plain");
                if (row.sample() != null) {
                    value.setGraphic(swatch(row.sample()));
                    value.setGraphicTextGap(10);
                }
                line.add(value, 1, 0, 2, 1);
            }
            rows.getChildren().add(line);
        }
        var scroller = new ScrollPane(rows);
        scroller.setFitToWidth(true);
        scroller.setMinSize(0, 0);
        return scroller;
    }

    // 同一表头和数据行共享列宽, 滚动条不影响对齐
    private static GridPane header(boolean paired) {
        var header = grid();
        header.getStyleClass().add("values-header");
        header.add(cell(tr("type"), "muted"), 0, 0);
        if (paired) {
            header.add(cell(tr("little"), "blue"), 1, 0);
            header.add(cell(tr("big"), "violet"), 2, 0);
        } else {
            header.add(cell(tr("value"), "muted"), 1, 0, 2, 1);
        }
        return header;
    }

    // 十六进制附注弱化显示, 不改动原值及复制精度
    private static Node number(String value) {
        int pos = value.indexOf(" (0x");
        if (pos < 0) {
            return cell(value, "plain");
        }
        var decimal = new Text(value.substring(0, pos));
        var hex = new Text(value.substring(pos));
        decimal.getStyleClass().add("plain");
        hex.getStyleClass().addAll("muted", "hex-suffix");
        var flow = new TextFlow(decimal, hex);
        flow.getStyleClass().add("value-cell");
        flow.setMinWidth(0);
        return flow;
    }

    // 棋盘底纹显示真实透明度, 全透明样本不会看起来像空白
    private static Canvas swatch(Color color) {
        var canvas = new Canvas(40, 16);
        var gc = canvas.getGraphicsContext2D();
        for (int y = 0; y < 16; y += 4) {
            for (int x = 0; x < 40; x += 4) {
                gc.setFill((x + y) % 8 == 0 ? Color.LIGHTGRAY : Color.GRAY);
                gc.fillRect(x, y, 4, 4);
            }
        }
        gc.setFill(color);
        gc.fillRect(0, 0, 40, 16);
        return canvas;
    }

    // 类型列固定比例, 两种字节序均分其余宽度
    private static GridPane grid() {
        var grid = new GridPane();
        for (int percent : new int[]{20, 40, 40}) {
            var column = new ColumnConstraints();
            column.setPercentWidth(percent);
            grid.getColumnConstraints().add(column);
        }
        return grid;
    }

    // 长整数, 方法签名和常量池字符串允许换行
    private static Label cell(String text, String tone) {
        var label = new Label(text);
        label.setWrapText(true);
        label.setMinWidth(0);
        label.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
        label.setAlignment(Pos.CENTER_LEFT);
        label.getStyleClass().addAll("value-cell", tone);
        return label;
    }

    // 使用只读富文本模型保留跨行选择和复制, 不通过正则重新猜测字段含义
    RichTextArea compact() {
        var model = new SimpleViewOnlyStyledModel();
        for (Section section : sections) {
            model.addWithStyleNames(section.title(), "section-title").nl();
            if (section.rows().isEmpty()) {
                model.addWithStyleNames(tr("none"), "muted").nl();
            }
            for (Row row : section.rows()) {
                boolean paired = row.bigEndian() != null;
                append(model, row, paired ? "LE" : "", row.value());
                if (paired) {
                    append(model, row, "BE", row.bigEndian());
                }
            }
            model.nl();
        }
        var area = new RichTextArea(model);
        area.getStyleClass().add("compact-values");
        area.setEditable(false);
        area.setWrapText(false);
        area.setMinSize(0, 0);
        return area;
    }

    // 标签, 字节序和值分别着色, 等宽字符对齐
    private static void append(SimpleViewOnlyStyledModel model, Row row, String order, String value) {
        model.addWithStyleNames("%-18s ".formatted(row.name()), row.tone())
                .addWithStyleNames("%-4s".formatted(order), "LE".equals(order) ? "blue" : "violet")
                .addWithStyleNames(value, "plain").nl();
    }
}
