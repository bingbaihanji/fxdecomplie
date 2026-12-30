package com.bingbaihanji.soka.ui.android;

import com.bingbaihanji.soka.api.android.AndroidResources.Entry;
import com.bingbaihanji.soka.api.android.AndroidResources.Usage;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.AndroidResourceService;
import com.bingbaihanji.soka.service.task.BackgroundTasks.PoolType;
import com.bingbaihanji.soka.ui.IconHelper;
import com.bingbaihanji.soka.ui.theme.AppTheme;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import com.bingbaihanji.windows.jfx.DefaultWindowTheme;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.InvalidationListener;
import javafx.beans.binding.Bindings;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.MenuButton;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** 当前 APK 的非模态资源浏览器. */
public final class ResourceBrowser {
    /** 显式选择原始指令时不再尝试源码定位. */
    @FunctionalInterface
    public interface Navigator {
        /** 将当前引用交还发起浏览的编辑器. */
        void open(Usage usage, boolean smali);
    }

    // 循环引用也不会无限累积历史
    private static final int HISTORY_LIMIT = 64;
    // 资源表所属的工作区
    private final Workspace workspace;
    // 独立窗口
    private final Stage window = new Stage();
    // 资源类型, 空串代表全部
    private final ListView<String> types = new ListView<>();
    // 名称和内容查询
    private final TextField query = new TextField();
    // 连续输入时只查询最后一次
    private final PauseTransition debounce = new PauseTransition(Duration.millis(200));
    // 资源主列表
    private final TableView<Entry> entries = new TableView<>();
    // 结果与选中计数
    private final Label count = new Label();
    // 加载和导出状态
    private final Label status = new Label();
    // 导出操作
    private final MenuButton export = new MenuButton(text("export"));
    // 资源关系导航历史
    private final ArrayDeque<Entry> history = new ArrayDeque<>();
    // 返回关系跳转前的条目
    private final Button back = new Button(I18nUtil.getString("context.back"));
    // 版本隔离的加载和筛选请求
    private final ResourceBrowserJob search = new ResourceBrowserJob();
    // 导出不受切换条目的影响
    private final ResourceBrowserJob writing = new ResourceBrowserJob();
    // 详情面板
    private final ResourceBrowserDetails details;
    // 加载完成后才启用筛选
    private ResourceBrowserData data;

    // 为每次打开创建独立的选择状态
    private ResourceBrowser(Workspace workspace, Navigator navigate) {
        this.workspace = workspace;
        details = new ResourceBrowserDetails(workspace, this::follow, (usage, smali) -> {
            // 资源定义在当前窗口内切换, 文件则把焦点交还原编辑器.
            if ("resources.arsc".equals(usage.path())) {
                data.table.resolve(usage.method()).ifPresent(this::follow);
            } else {
                window.close();
                navigate.open(usage, smali);
            }
        });
    }

    /** 在 JavaFX 线程打开窗口, 空标记浏览全部, 非空标记按当前 APK 定位. */
    public static void show(Window owner, Workspace ws, String token, boolean usages, Navigator navigate) {
        Objects.requireNonNull(ws, "ws");
        Objects.requireNonNull(navigate, "navigate");
        if (!ws.isClosed()) {
            new ResourceBrowser(ws, navigate).open(owner, Objects.toString(token, "").strip(), usages);
        }
    }

    // 初始化三栏窗口, 工作区只保留弱引用以免关闭后仍持有控件和图片
    private void open(Window owner, String token, boolean usages) {
        window.initOwner(owner);
        window.setTitle(text("title") + "  ·  " + workspace.getName());
        IconHelper.setStageIcon(window);
        configureLists();
        SplitPane panes = new SplitPane(types, entries, details.view(usages));
        panes.setDividerPositions(0.14, 0.54);
        SplitPane.setResizableWithParent(types, false);
        HBox footer = new HBox(16, count, status);
        footer.getStyleClass().add("browser-footer");
        count.setMinWidth(Label.USE_PREF_SIZE);
        BorderPane root = new BorderPane(panes, toolbar(), null, footer, null);
        root.getStyleClass().add("resource-browser");
        Scene scene = new Scene(root, 1160, 700);
        scene.getStylesheets().addAll(AppTheme.darkStylesheet(),
                Objects.requireNonNull(ResourceBrowser.class.getResource("ResourceBrowser.css")).toExternalForm());
        scene.setOnKeyPressed(event -> {
            if (event.isShortcutDown() && event.getCode() == KeyCode.F) {
                query.requestFocus();
                query.selectAll();
                event.consume();
            } else if (event.getCode() == KeyCode.ESCAPE) {
                window.close();
            }
        });
        window.setMinWidth(860);
        window.setMinHeight(520);
        window.setScene(scene);
        window.setOnHidden(event -> dispose());
        WeakReference<Stage> reference = new WeakReference<>(window);
        workspace.registerCloseable(() -> Platform.runLater(() -> {
            Stage stage = reference.get();
            if (stage != null) {
                stage.close();
            }
        }));
        window.show();
        DefaultWindowTheme.applyWindowDarkMode(window);
        load(token);
    }

    // 配置虚拟列表和选择联动
    private void configureLists() {
        types.setMinWidth(106);
        types.setFixedCellSize(34);
        types.setCellFactory(list -> new ListCell<>() {
            // 显示分类和未筛选的资源数
            @Override
            protected void updateItem(String type, boolean empty) {
                super.updateItem(type, empty);
                if (empty || type == null) {
                    setText(null);
                } else if (type.isEmpty()) {
                    setText(text("all") + "  " + data.table.entries().size());
                } else {
                    setText(type + "  " + data.counts.get(type));
                }
            }
        });
        types.getSelectionModel().selectedItemProperty().addListener((observable, old, type) -> schedule());
        entries.setMinWidth(300);
        entries.setFixedCellSize(32);
        entries.setPlaceholder(new Label(text("loading")));
        entries.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        column(entries, "id", 109, Entry::hex).getStyleClass().add("browser-id");
        column(entries, "type", 96, Entry::type).setCellFactory(column -> new TableCell<>() {
            // 不将 APK 中的类型名直接用作 CSS 类名
            @Override
            protected void updateItem(String type, boolean empty) {
                super.updateItem(type, empty);
                setText(empty ? null : type);
                if (!empty && type != null) {
                    String color = switch (type) {
                        case "string", "plurals", "array" -> "green";
                        case "color", "drawable", "mipmap" -> "gold";
                        case "style", "attr", "dimen" -> "violet";
                        default -> "blue";
                    };
                    getStyleClass().setAll("table-cell", "browser-" + color);
                }
            }
        });
        column(entries, "name", 240, Entry::name);
        var selection = entries.getSelectionModel();
        selection.setSelectionMode(SelectionMode.MULTIPLE);
        selection.selectedItemProperty().addListener((observable, old, entry) -> details.select(data, entry));
        selection.getSelectedIndices().addListener((InvalidationListener) ignored -> updateCount());
    }

    // 构建查询和导出工具栏
    private HBox toolbar() {
        query.setPromptText(text("search"));
        query.setDisable(true);
        query.textProperty().addListener((observable, old, value) -> schedule());
        debounce.setOnFinished(event -> filter());
        query.setOnAction(event -> filter());
        HBox.setHgrow(query, Priority.ALWAYS);
        back.setDisable(true);
        back.setOnAction(event -> locate(history.pop()));
        Button reset = new Button(text("reset"));
        reset.setOnAction(event -> locate(null));
        reset.disableProperty().bind(query.disableProperty());
        MenuItem selected = new MenuItem(text("selected"));
        selected.disableProperty().bind(entries.disableProperty().or(entries.getSelectionModel()
                .selectedItemProperty().isNull()));
        selected.setOnAction(event -> save(List.copyOf(entries.getSelectionModel().getSelectedItems()), List.of()));
        MenuItem filtered = new MenuItem(text("filtered"));
        filtered.disableProperty().bind(entries.disableProperty().or(Bindings.isEmpty(entries.getItems())));
        filtered.setOnAction(event -> save(List.copyOf(entries.getItems()), List.of()));
        MenuItem all = new MenuItem(text("all"));
        all.setOnAction(event -> save(data.table.entries(), List.of()));
        MenuItem withUsages = new MenuItem(text("withUsages"));
        withUsages.disableProperty().bind(entries.disableProperty().or(details.usagesReady.not()));
        withUsages.setOnAction(event -> save(List.of(entries.getSelectionModel().getSelectedItem()), details.usages()));
        export.getItems().addAll(selected, filtered, all, withUsages);
        export.setDisable(true);
        HBox toolbar = new HBox(9, back, query, reset, export);
        toolbar.getStyleClass().add("browser-toolbar");
        return toolbar;
    }

    // 首次解析只使用当前 APK, 不把无法唯一解析的标记误定位到首行
    private void load(String token) {
        search.run(PoolType.IO, () -> new ResourceBrowserData(AndroidResourceService.table(workspace)), loaded -> {
            data = loaded;
            types.getItems().add("");
            types.getItems().addAll(data.counts.keySet());
            query.setDisable(false);
            export.setDisable(data.table.entries().isEmpty());
            types.getSelectionModel().selectFirst();
            debounce.stop();
            List<Entry> rows = loaded.table.entries();
            int index = token.isEmpty() ? 0 : loaded.table.resolve(token).map(rows::indexOf).orElse(-1);
            display(rows, index);
            if (index < 0) {
                message(text("unresolved", token));
            }
            query.requestFocus();
        }, this::failed);
    }

    // 沿别名, 父子样式或属性跳转, 只保留有限的返回路径
    private void follow(Entry target) {
        Entry current = entries.getSelectionModel().getSelectedItem();
        if (current != null && current.id() != target.id()) {
            if (history.size() == HISTORY_LIMIT) {
                history.removeLast();
            }
            history.push(current);
            locate(target);
        }
    }

    // 清除可能遮挡目标的筛选条件并显示完整列表
    private void locate(Entry target) {
        query.clear();
        types.getSelectionModel().selectFirst();
        debounce.stop();
        search.cancel();
        back.setDisable(history.isEmpty());
        List<Entry> rows = data.table.entries();
        display(rows, target == null ? 0 : rows.indexOf(target));
    }

    // 输入过程中立即使旧查询失效
    private void schedule() {
        search.cancel();
        entries.setDisable(true);
        debounce.playFromStart();
    }

    // 后台扫描配置及复合值
    private void filter() {
        debounce.stop();
        String type = Objects.toString(types.getSelectionModel().getSelectedItem(), "");
        String needle = query.getText().strip();
        search.run(PoolType.INTERACTIVE, () -> data.filter(type, needle), result -> display(result, 0), this::failed);
    }

    // 保持列表对象稳定以复用选择监听和导出按钮绑定
    private void display(List<Entry> rows, int index) {
        var selection = entries.getSelectionModel();
        selection.clearSelection();
        entries.getItems().setAll(rows);
        entries.setPlaceholder(new Label(text("empty")));
        entries.setDisable(false);
        if (!rows.isEmpty() && index >= 0) {
            selection.select(index);
            entries.scrollTo(index);
        }
        updateCount();
    }

    // 更新过滤和复选计数
    private void updateCount() {
        int selected = entries.getSelectionModel().getSelectedIndices().size();
        count.setText(text("count", entries.getItems().size(), selected));
    }

    // 文件选择器返回后提交不可变范围快照
    private void save(List<Entry> rows, List<Usage> usages) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(text("export"));
        chooser.setInitialFileName("resources.zip");
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("ZIP", "*.zip"));
        File destination = chooser.showSaveDialog(window);
        if (destination == null || !window.isShowing() || workspace.isClosed()) {
            return;
        }
        export.setDisable(true);
        message(text("writing", rows.size()));
        writing.run(PoolType.EXPORT, () -> {
            AndroidResourceService.export(workspace, rows, usages, destination.toPath());
            return destination;
        }, file -> {
            export.setDisable(false);
            message(text("saved", file.getPath()));
        }, error -> {
            export.setDisable(false);
            message(text("error", error.getMessage()));
        });
    }

    // 查询失败时不保留旧结果
    private void failed(Exception error) {
        entries.getItems().clear();
        entries.setDisable(false);
        entries.setPlaceholder(new Label(text("empty")));
        message(text("error", error.getMessage()));
    }

    // 保留完整状态文本以便查看路径和异常
    private void message(String value) {
        status.setText(value);
        status.setTooltip(new Tooltip(value));
    }

    // 停止所有属于该窗口的异步请求
    private void dispose() {
        debounce.stop();
        search.cancel();
        writing.cancel();
        details.dispose();
    }

    // 共用本地化前缀
    static String text(String key, Object... args) {
        return I18nUtil.getString("apk.browser." + key, args);
    }

    // 只读表格保持资源表原序, 不直接排序插件持有的列表
    static <T> TableColumn<T, String> column(TableView<T> table, String key, int width, Function<T, String> value) {
        TableColumn<T, String> column = new TableColumn<>(text(key));
        column.setPrefWidth(width);
        column.setSortable(false);
        column.setCellValueFactory(cell -> new ReadOnlyStringWrapper(value.apply(cell.getValue())));
        table.getColumns().add(column);
        return column;
    }
}
