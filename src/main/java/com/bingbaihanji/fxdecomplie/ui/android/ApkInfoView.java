package com.bingbaihanji.fxdecomplie.ui.android;

import com.bingbaihanji.fxdecomplie.model.android.ApkComponent;
import com.bingbaihanji.fxdecomplie.model.android.ApkInfo;
import com.bingbaihanji.fxdecomplie.util.i18n.I18nUtil;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.VBox;

import java.util.function.Consumer;

/**
 * APK 基本信息、权限、组件与警告展示.
 *
 * @author bingbaihanji
 */
public final class ApkInfoView extends ScrollPane {

    public ApkInfoView(ApkInfo info, Consumer<String> openClass) {
        VBox root = new VBox(12);
        root.setPadding(new Insets(16));
        root.getChildren().add(title());
        root.getChildren().add(section(I18nUtil.getString("apk.info.basic"), basic(info)));
        root.getChildren().add(section(I18nUtil.getString("apk.info.permissions"),
                listOrEmpty(info.permissions(), I18nUtil.getString("apk.info.noData"))));
        root.getChildren().add(section(I18nUtil.getString("apk.info.components"),
                components(info, openClass)));
        root.getChildren().add(section(I18nUtil.getString("apk.info.warnings"),
                listOrEmpty(info.warnings(), I18nUtil.getString("apk.info.noData"))));
        setContent(root);
        setFitToWidth(true);
    }

    private static Node title() {
        Label label = new Label(I18nUtil.getString("tab.apkInfo"));
        label.getStyleClass().add("section-title");
        return label;
    }

    private static Node basic(ApkInfo info) {
        GridPane grid = new GridPane();
        grid.setHgap(12);
        grid.setVgap(6);
        int row = 0;
        addRow(grid, row++, I18nUtil.getString("apk.info.package"), info.packageName());
        addRow(grid, row++, I18nUtil.getString("apk.info.version"), versionText(info));
        addRow(grid, row++, I18nUtil.getString("apk.info.sdk"), sdkText(info));
        addRow(grid, row++, I18nUtil.getString("apk.info.application"), info.applicationClass());
        addRow(grid, row++, I18nUtil.getString("apk.info.mainActivity"), info.mainActivity());
        addRow(grid, row++, I18nUtil.getString("apk.info.classes"),
                Integer.toString(info.classCount()));
        addRow(grid, row++, I18nUtil.getString("apk.info.dexCount"),
                Integer.toString(info.dexInfos().size()));
        addRow(grid, row++, I18nUtil.getString("apk.info.duplicateClasses"),
                Integer.toString(info.duplicateClasses().size()));
        return grid;
    }

    private static String versionText(ApkInfo info) {
        if (info.versionName().isBlank() && info.versionCode() == 0L) {
            return "-";
        }
        return info.versionName() + " (" + info.versionCode() + ")";
    }

    private static String sdkText(ApkInfo info) {
        return I18nUtil.getString("apk.info.sdkValue", value(info.minSdk()),
                value(info.targetSdk()), value(info.compileSdk()));
    }

    private static String value(Integer value) {
        return value == null ? "-" : value.toString();
    }

    private static Node components(ApkInfo info, Consumer<String> openClass) {
        ListView<ApkComponent> list = new ListView<>();
        list.getItems().addAll(info.components());
        list.setPrefHeight(180);
        list.setCellFactory(view -> new ListCell<>() {
            @Override
            protected void updateItem(ApkComponent item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "" : componentText(item));
            }
        });
        list.setOnMouseClicked(event -> {
            if (event.getClickCount() == 2) {
                ApkComponent selected = list.getSelectionModel().getSelectedItem();
                if (selected != null && !selected.name().isBlank()) {
                    openClass.accept(selected.name());
                }
            }
        });
        return list;
    }

    private static String componentText(ApkComponent component) {
        String flags = (component.exported()
                ? " " + I18nUtil.getString("apk.info.component.exported") : "")
                + (component.enabled()
                ? "" : " " + I18nUtil.getString("apk.info.component.disabled"));
        return componentType(component.type()) + "  " + component.name() + flags;
    }

    private static String componentType(ApkComponent.ComponentType type) {
        return I18nUtil.getString(switch (type) {
            case ACTIVITY -> "apk.info.component.activity";
            case ACTIVITY_ALIAS -> "apk.info.component.activityAlias";
            case SERVICE -> "apk.info.component.service";
            case RECEIVER -> "apk.info.component.receiver";
            case PROVIDER -> "apk.info.component.provider";
        });
    }

    private static Node listOrEmpty(java.util.List<String> items, String emptyText) {
        if (items.isEmpty()) {
            return new Label(emptyText);
        }
        ListView<String> list = new ListView<>();
        list.getItems().addAll(items);
        list.setPrefHeight(Math.min(180, 28 + items.size() * 24));
        return list;
    }

    private static Node section(String titleText, Node content) {
        Label title = new Label(titleText);
        title.getStyleClass().add("section-subtitle");
        VBox box = new VBox(6, title, content);
        return box;
    }

    private static void addRow(GridPane grid, int row, String key, String value) {
        Label keyLabel = new Label(key + ":");
        Label valueLabel = new Label(value == null || value.isBlank() ? "-" : value);
        valueLabel.setWrapText(true);
        grid.add(keyLabel, 0, row);
        grid.add(valueLabel, 1, row);
    }
}
