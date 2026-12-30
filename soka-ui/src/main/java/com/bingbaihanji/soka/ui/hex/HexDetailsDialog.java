package com.bingbaihanji.soka.ui.hex;

import com.bingbaihanji.soka.ui.DialogHelper;
import com.bingbaihanji.soka.ui.hex.model.PatternModel;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.event.ActionEvent;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.RadioButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Window;

import java.util.Objects;

import static com.bingbaihanji.soka.ui.hex.HexDetailData.COLUMNS;
import static com.bingbaihanji.soka.ui.hex.HexDetailData.offset;
import static com.bingbaihanji.soka.ui.hex.HexDetailData.tr;

/** 字节详情窗口, 摘要和定位信息在切换布局时保持不变 */
public final class HexDetailsDialog {
    // 禁止实例化
    private HexDetailsDialog() {
        throw new AssertionError();
    }

    /** 展示焦点字节的结构和解析结果, 空文件或无效地址不打开窗口 */
    public static void show(Window owner, HexDataProvider provider, PatternModel patterns,
                            long address, long selectionStart, long selectionEnd) {
        HexDetailData.read(provider, patterns, address, selectionStart, selectionEnd)
                .ifPresent(data -> open(owner, data));
    }

    // 仅在当前窗口加载详情样式, 不影响编辑器和其他弹窗
    private static void open(Window owner, HexDetailData data) {
        var dialog = new Dialog<Void>();
        dialog.setTitle(tr("title"));
        if (owner != null) {
            dialog.initOwner(owner);
        }
        DialogHelper.applyNativeStyle(dialog);
        dialog.setResizable(true);
        var pane = dialog.getDialogPane();
        pane.getStyleClass().add("hex-details");
        pane.getStylesheets().add(Objects.requireNonNull(HexDetailsDialog.class.getResource("details.css"))
                .toExternalForm());
        pane.setContent(content(data));
        pane.setPrefSize(852, 638);
        pane.setMinSize(730, 470);

        var copy = new ButtonType(I18nUtil.getString("hex.copy.details"), ButtonBar.ButtonData.LEFT);
        var close = new ButtonType(I18nUtil.getString("tab.close"), ButtonBar.ButtonData.CANCEL_CLOSE);
        pane.getButtonTypes().addAll(copy, close);
        pane.lookupButton(close).getStyleClass().add("close-details");
        // 在 DialogPane 默认关闭处理之前消费复制事件, 可连续切换分类查看
        var copyButton = (Button) pane.lookupButton(copy);
        copyButton.addEventFilter(ActionEvent.ACTION, event -> {
            event.consume();
            var clipboard = new ClipboardContent();
            clipboard.putString(data.plainText());
            Clipboard.getSystemClipboard().setContent(clipboard);
        });
        dialog.show();
    }

    // 保留两个视图实例, 往返切换不重置已选分类或文本选区
    private static VBox content(HexDetailData data) {
        var columns = new RadioButton(tr("columns"));
        var compact = new RadioButton(tr("compact"));
        var modes = new ToggleGroup();
        columns.setToggleGroup(modes);
        compact.setToggleGroup(modes);
        columns.setSelected(true);
        var switcher = new HBox(2, columns, compact);
        switcher.getStyleClass().add("modes");
        var headline = row(label(tr("offset"), "blue"), label(offset(data.address()), "address", "blue"),
                label(tr("decimal"), "green"), label(Long.toString(data.address()), "mono"), spacer(), switcher);
        var selection = row(label(tr("selection"), "blue"), label(data.selection(), "mono"));
        if (data.start() >= 0 && data.end() >= data.start()) {
            selection.getChildren().add(label((data.end() - data.start() + 1) + " B", "badge", "blue"));
        }
        var path = label(data.path().replace(" > ", "  ›  "), "violet");
        path.setMinWidth(0);
        path.setTooltip(new Tooltip(data.path()));
        selection.getChildren().addAll(spacer(), label(tr("region"), "muted"), path);
        String binary = data.binary();
        var values = row(label(tr("byte"), "blue"), label("0x" + data.bytes().getFirst(), "mono", "blue"),
                spacer(), label(tr("decimal"), "green"), label(Integer.toString(data.raw()), "mono"),
                spacer(), label(tr("binary"), "violet"),
                label(binary.substring(0, 4) + " " + binary.substring(4), "mono"),
                spacer(), label("ASCII", "gold"), label("'" + data.ascii().charAt(0) + "'", "mono"));
        values.getStyleClass().add("byte-values");
        var heading = row(label(tr("preview"), "heading"), spacer(),
                label(tr("size", data.bytes().size(), COLUMNS), "muted"));
        var results = HexDetailValues.create(data);
        var table = results.columns();
        var text = results.compact();
        table.visibleProperty().bind(columns.selectedProperty());
        text.visibleProperty().bind(compact.selectedProperty());
        var body = new StackPane(table, text);
        body.setMinSize(0, 0);
        VBox.setVgrow(body, Priority.ALWAYS);
        return new VBox(10, headline, selection, values, heading, preview(data), body);
    }

    // 按十六字节分行, 尾行留空对齐 ASCII, 不将缺失字节误画成 00
    private static VBox preview(HexDetailData data) {
        var box = new VBox(3);
        box.getStyleClass().add("byte-preview");
        for (int i = 0; i < data.bytes().size(); i += COLUMNS) {
            var line = new HBox(4);
            line.setAlignment(Pos.CENTER);
            line.getChildren().add(label("%08X".formatted(data.address() + i), "blue", "preview-offset"));
            int limit = Math.min(i + COLUMNS, data.bytes().size());
            for (int j = i; j < i + COLUMNS; j++) {
                if (j == i + COLUMNS / 2) {
                    line.getChildren().add(new Region());
                }
                String digits = j < limit ? data.bytes().get(j) : "";
                long address = data.address() + j;
                String tone = "00".equals(digits) ? "muted" : "plain";
                if (j < limit && address >= data.start() && address <= data.end()) {
                    tone = "picked";
                }
                line.getChildren().add(label(digits, "octet", j == 0 ? "current" : tone));
            }
            line.getChildren().add(label(data.ascii().substring(i, limit), "gold", "glyphs"));
            box.getChildren().add(line);
        }
        return box;
    }

    // 摘要行按文字基线附近居中, 可变间隔随窗口宽度伸缩
    private static HBox row(Node... nodes) {
        var row = new HBox(12, nodes);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    // 在相邻的标签组之间分配剩余空间
    private static Region spacer() {
        var gap = new Region();
        HBox.setHgrow(gap, Priority.ALWAYS);
        return gap;
    }

    // 标签使用独立样式, 不给数值套用半透明的解析色
    private static Label label(String value, String... styles) {
        var label = new Label(value);
        label.getStyleClass().addAll(styles);
        label.setMinWidth(Region.USE_PREF_SIZE);
        return label;
    }
}
