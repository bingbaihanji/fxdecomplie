package com.bingbaihanji.soka.ui.android;

import com.bingbaihanji.soka.model.android.ApkComponent;
import com.bingbaihanji.soka.model.android.ApkInfo;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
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
        root.getChildren().add(section(I18nUtil.getString("apk.info.basic"), basic(info, openClass)));
        root.getChildren().add(section(I18nUtil.getString("apk.info.permissions"),
                listOrEmpty(info.permissions(), I18nUtil.getString("apk.info.noData"))));
        root.getChildren().add(section(I18nUtil.getString("apk.info.components"),
                components(info, openClass)));
        root.getChildren().add(section(I18nUtil.getString("apk.info.warnings"),
                listOrEmpty(info.warnings(), I18nUtil.getString("apk.info.noData"))));
        setContent(root);
        setFitToWidth(true);
    }

    /** 仅在当前 APK 的资源表可用时显示浏览入口. */
    public void addResourceBrowser(Runnable open) {
        var button = new javafx.scene.control.Button(I18nUtil.getString("apk.browser.title"));
        button.setOnAction(event -> open.run());
        ((VBox) getContent()).getChildren().add(1, button);
    }

    private static Node title() {
        Label label = new Label(I18nUtil.getString("tab.apkInfo"));
        label.getStyleClass().add("section-title");
        return label;
    }

    private static Node basic(ApkInfo info, Consumer<String> openClass) {
        GridPane grid = new GridPane();
        grid.setHgap(12);
        grid.setVgap(6);
        int row = 0;
        addRow(grid, row++, I18nUtil.getString("apk.info.package"), info.packageName());
        addRow(grid, row++, I18nUtil.getString("apk.info.version"), versionText(info));
        addRow(grid, row++, I18nUtil.getString("apk.info.sdk"), sdkText(info));
        addClassRow(grid, row++, "apk.info.application", info.applicationClass(), openClass);
        addClassRow(grid, row++, "apk.info.mainActivity", info.mainActivity(), openClass);
        addRow(grid, row++, I18nUtil.getString("apk.info.classes"),
                Integer.toString(info.classCount()));
        addRow(grid, row++, I18nUtil.getString("apk.info.dexCount"),
                Integer.toString(info.dexInfos().size()));
        addRow(grid, row++, I18nUtil.getString("apk.info.duplicateClasses"),
                Integer.toString(info.duplicateClasses().size()));
        return grid;
    }

    private static void addClassRow(GridPane grid, int row, String key, String name, Consumer<String> openClass) {
        if (name == null || name.isBlank()) {
            addRow(grid, row, I18nUtil.getString(key), name);
            return;
        }
        Hyperlink link = new Hyperlink(name);
        link.setOnAction(event -> openClass.accept(name));
        grid.add(new Label(I18nUtil.getString(key) + ":"), 0, row);
        grid.add(link, 1, row);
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
            {
                setOnMouseClicked(event -> {
                    if (!isEmpty() && event.getButton() == MouseButton.PRIMARY
                            && (event.getClickCount() == 2 || event.isShortcutDown() && event.getClickCount() == 1)) {
                        navigate(getItem(), openClass);
                    }
                });
            }

            @Override
            protected void updateItem(ApkComponent item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "" : componentText(item));
            }
        });
        list.setOnKeyPressed(event -> {
            if (event.getCode() == KeyCode.ENTER || event.getCode() == KeyCode.B && event.isShortcutDown()) {
                navigate(list.getSelectionModel().getSelectedItem(), openClass);
                event.consume();
            }
        });
        return list;
    }

    private static void navigate(ApkComponent selected, Consumer<String> openClass) {
        if (selected != null && !selected.name().isBlank()) {
            openClass.accept(selected.name());
        }
    }

    private static String componentText(ApkComponent component) {
        String flags = (component.exported()
                ? " " + I18nUtil.getString("apk.info.component.exported") : "")
                + (component.enabled()
                ? "" : " " + I18nUtil.getString("apk.info.component.disabled"));
        String label = component.declaredName();
        if (!component.name().isBlank() && !label.equals(component.name())) {
            label += " → " + component.name();
        }
        return componentType(component.type()) + "  " + label + flags;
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
