package com.bingbaihanji.soka.ui.android;

import static com.bingbaihanji.soka.ui.android.ResourceBrowser.column;
import static com.bingbaihanji.soka.ui.android.ResourceBrowser.text;

import com.bingbaihanji.soka.api.android.AndroidResourceChain;
import com.bingbaihanji.soka.api.android.AndroidResources.Entry;
import com.bingbaihanji.soka.api.android.AndroidResources.Item;
import com.bingbaihanji.soka.api.android.AndroidResources.Usage;
import com.bingbaihanji.soka.api.android.AndroidResources.Variant;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.AndroidResourceService;
import com.bingbaihanji.soka.service.task.BackgroundTasks.PoolType;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.css.PseudoClass;
import javafx.geometry.Orientation;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuButton;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.Tooltip;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

import java.util.HashSet;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** 选中资源的配置对照, 关联条目与引用位置. */
final class ResourceBrowserDetails {
    // 工作区只用于后台读取和导航前的状态校验
    private final Workspace workspace;
    // 浏览器内跳转
    private final Consumer<Entry> follow;
    // 主程序导航入口
    private final ResourceBrowser.Navigator navigate;
    // 资源名称
    private final Label name = new Label();
    // 编号和所属包名
    private final Label identity = new Label();
    // 当前资源的变体
    private final TableView<Variant> variants = new TableView<>();
    // 当前配置的完整值
    private final TextArea value = new TextArea();
    // 文件资源导航
    private final Button openFile = new Button(text("openFile"));
    // 文件和颜色预览
    private final ResourceBrowserPreview preview = new ResourceBrowserPreview();
    // 复合值和关联条目
    private final ListView<Item> links = new ListView<>();
    // 用法页
    private final Tab references = new Tab(text("usages"));
    // 已查询到的位置
    private final TableView<Usage> locations = new TableView<>();
    // 最新查询任务
    private final ResourceBrowserJob lookup = new ResourceBrowserJob();
    // 仅可导出当前条目已加载完成的用法
    final SimpleBooleanProperty usagesReady = new SimpleBooleanProperty();
    // 当前窗口数据
    private ResourceBrowserData data;
    // 当前资源
    private Entry entry;

    // 接收窗口和主程序的两个跳转入口
    ResourceBrowserDetails(Workspace workspace, Consumer<Entry> follow, ResourceBrowser.Navigator navigate) {
        this.workspace = workspace;
        this.follow = follow;
        this.navigate = navigate;
    }

    // 创建详情页并按入口选择用法或配置
    Node view(boolean usages) {
        name.getStyleClass().add("browser-heading");
        identity.getStyleClass().add("browser-id");
        VBox title = new VBox(4, name, identity);
        title.setMinWidth(0);
        HBox.setHgrow(title, Priority.ALWAYS);
        HBox header = new HBox(8, title, copyMenu());
        header.getStyleClass().add("browser-header");
        references.setContent(usageView());
        references.setOnSelectionChanged(event -> {
            if (references.isSelected()) {
                loadUsages();
            }
        });
        TabPane tabs = new TabPane(new Tab(text("variants"), variantView()), references);
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        if (usages) {
            tabs.getSelectionModel().select(references);
        }
        VBox.setVgrow(tabs, Priority.ALWAYS);
        VBox panel = new VBox(header, tabs);
        panel.setMinWidth(345);
        return panel;
    }

    // 同步清除上个资源的用法和预览, 防止新选中项导出旧引用
    void select(ResourceBrowserData source, Entry selected) {
        lookup.cancel();
        usagesReady.set(false);
        references.setText(text("usages"));
        locations.getItems().clear();
        locations.setPlaceholder(new Label(text("empty")));
        variants.getSelectionModel().clearSelection();
        variants.getItems().clear();
        data = source;
        entry = selected;
        name.setText(entry == null ? text("select") : entry.key());
        identity.setText(entry == null ? "" : entry.hex() + "   " + entry.packageName());
        name.setTooltip(new Tooltip(name.getText()));
        identity.setTooltip(new Tooltip(identity.getText()));
        if (entry != null) {
            variants.getItems().setAll(entry.variants());
            variants.getSelectionModel().selectFirst();
            variants.scrollTo(0);
            if (references.isSelected()) {
                loadUsages();
            }
        }
    }

    // 返回当前条目的用法快照
    List<Usage> usages() {
        return List.copyOf(locations.getItems());
    }

    // 关闭时取消未完成的用法查询和缩略图读取
    void dispose() {
        lookup.cancel();
        preview.clear();
    }

    // 按所选配置复制真实值, 不复制界面的截断文本
    private MenuButton copyMenu() {
        MenuButton menu = new MenuButton(text("copy"));
        MenuItem key = new MenuItem(text("name"));
        key.setOnAction(event -> copy(entry.key()));
        MenuItem id = new MenuItem(text("id"));
        id.setOnAction(event -> copy(entry.hex()));
        MenuItem content = new MenuItem(text("value"));
        content.setOnAction(event -> {
            Variant variant = variants.getSelectionModel().getSelectedItem();
            copy(variant.items().isEmpty() ? variant.value() : variant.items().stream()
                    .map(item -> item.key() + " = " + item.value()).collect(Collectors.joining("\n")));
        });
        MenuItem path = new MenuItem(text("path"));
        path.disableProperty().bind(openFile.disableProperty());
        path.setOnAction(event -> copy(variants.getSelectionModel().getSelectedItem().path()));
        menu.getItems().addAll(key, id, content, path);
        menu.disableProperty().bind(variants.getSelectionModel().selectedItemProperty().isNull());
        return menu;
    }

    // 写入纯文本剪贴板
    private static void copy(String text) {
        ClipboardContent content = new ClipboardContent();
        content.putString(text);
        Clipboard.getSystemClipboard().setContent(content);
    }

    // 上方逐配置对照, 下方显示选中配置的完整值和可导航的关系
    private Node variantView() {
        variants.setPlaceholder(new Label(text("empty")));
        variants.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        variants.setFixedCellSize(32);
        column(variants, "locale", 90, variant -> qualifier(variant.locale()));
        column(variants, "config", 130, variant -> qualifier(variant.config()));
        column(variants, "value", 300, variant -> variant.items().isEmpty()
                ? variant.value() : text("items", variant.items().size()));
        variants.getSelectionModel().selectedItemProperty()
                .addListener((observable, old, variant) -> showValue(variant));
        openFile.setDisable(true);
        openFile.setOnAction(event -> {
            String path = variants.getSelectionModel().getSelectedItem().path();
            if (!workspace.isClosed()) {
                navigate.open(new Usage(entry.id(), path, "", -1, 0, "file", false), false);
            }
        });
        value.setEditable(false);
        value.setWrapText(true);
        value.setPrefRowCount(3);
        HBox.setHgrow(value, Priority.ALWAYS);
        HBox body = new HBox(10, preview, value);
        Label caption = new Label(text("relations"));
        caption.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(caption, Priority.ALWAYS);
        HBox actions = new HBox(8, caption, openFile);
        actions.getStyleClass().add("browser-actions");
        links.setFixedCellSize(32);
        links.setPlaceholder(new Label(text("noLinks")));
        // 大型数组只在复制时拼接完整内容, 浏览时显示选中的子项
        links.getSelectionModel().selectedItemProperty().addListener((observable, old, item) -> {
            Variant variant = variants.getSelectionModel().getSelectedItem();
            if (item != null && variant != null && !variant.items().isEmpty()) {
                value.setText(item.key() + " = " + item.value());
            }
        });
        links.setCellFactory(list -> new ListCell<>() {
            // 键和内容可能分别指向两个不同的资源
            @Override
            protected void updateItem(Item item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setGraphic(null);
                } else {
                    Node key = target(item.key(), item.keyId());
                    Node content = target(item.value(), item.reference());
                    setGraphic(new HBox(12, key, content));
                }
            }
        });
        VBox.setVgrow(links, Priority.ALWAYS);
        VBox lower = new VBox(8, body, actions, links);
        lower.getStyleClass().add("browser-section");
        SplitPane split = new SplitPane(variants, lower);
        split.setOrientation(Orientation.VERTICAL);
        split.setDividerPositions(0.47);
        return split;
    }

    // 仅本地化默认标识, 保留其他限定符原文
    private static String qualifier(String raw) {
        return "default".equals(raw) ? text("default") : raw;
    }

    // 填充当前配置的父样式, 别名, 属性和所有直接子样式
    private void showValue(Variant variant) {
        links.getItems().clear();
        openFile.setDisable(variant == null || variant.path().isEmpty());
        preview.clear();
        value.clear();
        if (variant == null) {
            return;
        }
        value.setText(variant.value());
        addLink("parent", variant.parent());
        addLink(variant.themeAttribute() ? "themeAttribute" : "alias", variant.reference());
        int firstItem = links.getItems().size();
        links.getItems().addAll(variant.items());
        if (!variant.items().isEmpty()) {
            links.getSelectionModel().select(firstItem);
        }
        if ("style".equals(entry.type())) {
            inherited(variant);
        }
        for (int id : data.children(entry.id())) {
            addLink("child", id);
        }
        links.scrollTo(0);
        preview.show(workspace, entry.type(), variant);
    }

    // 从子到父收集属性, 保留最近的定义和其来源, 不推测框架主题.
    private void inherited(Variant variant) {
        var chain = AndroidResourceChain.follow(data.table, entry, variant.locale(), variant.config(), true);
        var keys = new HashSet<Integer>();
        for (var step : chain.steps()) {
            for (var item : step.variant().items()) {
                if (keys.add(item.keyId()) && step.entry().id() != entry.id()) {
                    String label = item.key() + " · " + step.entry().name();
                    links.getItems().add(new Item(item.keyId(), label, item.value(), item.reference()));
                }
            }
        }
        if (!"ok".equals(chain.status())) {
            String key = switch (chain.status()) {
                case "cycle" -> "cycle";
                case "themeRequired" -> "themeAttribute";
                default -> "incomplete";
            };
            addLink(key, chain.stoppedAt());
        }
    }

    // 在复合值列表内复用相同的行结构, 未收录的外部引用保留编号
    private void addLink(String key, int id) {
        if (id != 0) {
            String label = data.table.find(id).map(Entry::key).orElseGet(() -> "0x%08x".formatted(id));
            links.getItems().add(new Item(0, text(key), label, id));
        }
    }

    // 仅对本表真实存在的资源提供跳转
    private Node target(String label, int id) {
        if (id != 0) {
            var match = data.table.find(id);
            if (match.isPresent()) {
                Entry linked = match.get();
                Hyperlink link = new Hyperlink(label.isBlank() ? linked.key() : label);
                link.setTooltip(new Tooltip(linked.hex() + "  " + linked.key()));
                link.setOnAction(event -> follow.accept(linked));
                return link;
            }
        }
        return new Label(label);
    }

    // 用法表保留引用来源和可信度, 双击或回车跳转
    private Node usageView() {
        locations.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        locations.setFixedCellSize(32);
        column(locations, "evidence", 98, usage -> text(usage.candidate() ? "candidate" : "direct"));
        column(locations, "type", 100, Usage::kind);
        column(locations, "path", 300, this::source);
        locations.setRowFactory(table -> {
            TableRow<Usage> row = new TableRow<>();
            row.itemProperty().addListener((observable, old, item) -> row.pseudoClassStateChanged(
                    PseudoClass.getPseudoClass("candidate"), item != null && item.candidate()));
            row.setOnMouseClicked(event -> {
                if (!row.isEmpty() && event.getButton() == MouseButton.PRIMARY && event.getClickCount() == 2) {
                    jump(row.getItem());
                }
            });
            return row;
        });
        locations.setOnKeyPressed(event -> {
            if (event.getCode() == KeyCode.ENTER) {
                jump(locations.getSelectionModel().getSelectedItem());
            }
        });
        TextArea site = new TextArea();
        site.setEditable(false);
        site.setWrapText(true);
        site.setPrefRowCount(4);
        var selection = locations.getSelectionModel();
        selection.selectedItemProperty().addListener((observable, old, usage) -> site.setText(usage == null ? ""
                : usage.path() + "\n" + usage.method()
                + (usage.instruction() < 0 ? "" : "  " + text("instruction", String.valueOf(usage.instruction())))
                + (usage.line() <= 0 ? "" : "  " + text("line", String.valueOf(usage.line())))));
        Button open = new Button(I18nUtil.getString("context.open"));
        open.disableProperty().bind(selection.selectedItemProperty().isNull());
        open.setOnAction(event -> jump(selection.getSelectedItem()));
        Label note = new Label(text("warning"));
        note.setWrapText(true);
        note.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(note, Priority.ALWAYS);
        Button smali = new Button("Smali");
        smali.disableProperty().bind(selection.selectedItemProperty().map(hit -> hit.instruction() < 0).orElse(true));
        smali.setOnAction(event -> {
            Usage usage = selection.getSelectedItem();
            if (usage != null && usage.instruction() >= 0 && !workspace.isClosed()) {
                navigate.open(usage, true);
            }
        });
        HBox actions = new HBox(8, note, smali, open);
        actions.getStyleClass().add("browser-actions");
        VBox.setVgrow(locations, Priority.ALWAYS);
        VBox panel = new VBox(8, locations, site, actions);
        panel.getStyleClass().add("browser-section");
        return panel;
    }

    // 表内引用显示来源名, 原始编号仍保留在位置详情和回调中
    private String source(Usage usage) {
        if ("resources.arsc".equals(usage.path())) {
            return data.table.resolve(usage.method()).map(source -> source.key() + "  " + source.hex())
                    .orElse(usage.method());
        }
        return usage.path();
    }

    // 不转换指令和行号的基数
    private void jump(Usage usage) {
        if (usage != null && !workspace.isClosed()) {
            navigate.open(usage, false);
        }
    }

    // 第一次查看用法时才触发服务索引
    private void loadUsages() {
        if (entry == null || usagesReady.get()) {
            return;
        }
        int id = entry.id();
        locations.setPlaceholder(new Label(text("loading")));
        lookup.run(PoolType.IO, () -> AndroidResourceService.usages(workspace, id), results -> {
            references.setText(text("usages") + " (" + results.size() + ")");
            locations.getItems().setAll(results);
            locations.setPlaceholder(new Label(text("noUsages")));
            locations.getSelectionModel().selectFirst();
            locations.scrollTo(0);
            usagesReady.set(true);
        }, error -> locations.setPlaceholder(new Label(text("error", error.getMessage()))));
    }
}
