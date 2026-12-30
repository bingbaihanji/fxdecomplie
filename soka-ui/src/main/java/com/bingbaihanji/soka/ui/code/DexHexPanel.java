package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.api.util.ClassNameUtil;
import com.bingbaihanji.soka.service.task.BackgroundTasks;
import com.bingbaihanji.soka.ui.hex.ByteArrayProvider;
import com.bingbaihanji.soka.ui.hex.HexView;
import com.bingbaihanji.soka.ui.hex.HexViewController;
import com.bingbaihanji.soka.ui.hex.highlight.DexHexLayout;
import com.bingbaihanji.soka.ui.hex.highlight.DexHexLayout.Instruction;
import com.bingbaihanji.soka.ui.hex.model.PatternModel;
import com.bingbaihanji.soka.ui.theme.VsCodeThemeLoader.ThemeData;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.ToolBar;
import javafx.scene.layout.BorderPane;
import jfx.incubator.scene.control.richtext.TextPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;

/** Android 标签页的字节来源切换和编辑器联动, 仅显式切换 JVM 时读取转换产物 */
public final class DexHexPanel extends AbstractCodeContentPanel {
    private static final Logger LOG = LoggerFactory.getLogger(DexHexPanel.class);
    private final CodeViewContext context;
    private final Callable<byte[]> reader;
    private final String owner;
    private final Label status = new Label();
    private final ToggleButton raw = new ToggleButton(tr("raw"));
    private final ToggleButton jvm = new ToggleButton(tr("converted"));
    private final ComboBox<String> methods = new ComboBox<>();
    private final Button definition = new Button(tr("definition"));
    private final Button classData = new Button(tr("classData"));
    private final Button smali = new Button("Smali");
    private final Button javaButton = new Button("Java");
    private ThemeData theme;
    private DexHexLayout layout;
    private HexView view;
    private Future<?> pending;
    private long request;

    // 原始 DEX 和转换后的类各自独立加载
    DexHexPanel(CodeViewContext context, ThemeData theme, Callable<byte[]> reader, byte[] cached) {
        this.context = context;
        this.theme = theme;
        this.reader = cached == null ? reader : () -> cached;
        this.owner = ClassNameUtil.normalizeInternalName(context.classInternalName());
    }

    // 根据当前语言加载工具栏文本
    private static String tr(String key) {
        return I18nUtil.getString("hex." + key);
    }

    /** 与普通 HEX 视图共享内容类型 */
    @Override
    public String getContentType() {
        return "hex";
    }

    /** 在后台建立原始文件区间索引 */
    @Override
    protected Object buildContentAsync(Object token) {
        try {
            var input = context.workspace().dexInput(owner).orElseThrow(IOException::new);
            return DexHexLayout.load(input, owner);
        } catch (IOException | RuntimeException failure) {
            LOG.warn("无法读取原始 DEX: {}", owner, failure);
            return null;
        }
    }

    /** 初始定位 class_def_item, 无原始输入时仍可手动选择 JVM */
    @Override
    protected Node createContent(Object result) {
        layout = (DexHexLayout) result;
        view = new HexView();
        reapplyTheme(theme);
        var group = new ToggleGroup();
        raw.setToggleGroup(group);
        jvm.setToggleGroup(group);
        raw.setOnAction(_ -> showRaw());
        jvm.setOnAction(_ -> showClass());
        jvm.setDisable(reader == null);
        definition.setOnAction(_ -> highlight(layout.definition(), 32));
        classData.setOnAction(_ -> highlight(layout.classData(), 1));
        methods.setPromptText(tr("methods"));
        methods.setPrefWidth(235);
        if (layout != null) {
            methods.getItems().setAll(layout.methods().keySet().stream().sorted().toList());
        }
        methods.setOnAction(_ -> {
            if (methods.getValue() != null) {
                select(methods.getValue(), 0, 1);
            }
        });
        smali.setOnAction(_ -> {
            var insn = current();
            var panel = CodeViewPanel.forEditor(this);
            if (insn != null && panel != null) {
                panel.getDeck().showInstructions(insn.method(), insn.index(), insn.index() + 1);
            }
        });
        javaButton.setOnAction(_ -> {
            var panel = CodeViewPanel.forEditor(this);
            if (panel != null && current() != null) {
                mapJava(-1, panel.sourceRevision(), current());
            }
        });
        view.getSelection().cursorPositionProperty().addListener((_, _, _) -> {
            if (raw.isSelected()) {
                cancel();
            }
            updateButtons();
        });
        var bar = new ToolBar(raw, jvm, definition, classData, methods, smali, javaButton, status);
        showRaw();
        return new BorderPane(view, bar, null, null, null);
    }

    // 取消上一次转换或定位, 避免迟到结果覆盖新的选择
    private void cancel() {
        request++;
        if (pending != null) {
            pending.cancel(true);
            pending = null;
        }
        status.setText("");
    }

    // 恢复原始视图及该类专属的区间信息
    private void showRaw() {
        cancel();
        raw.setSelected(true);
        if (layout == null) {
            view.setProvider(new ByteArrayProvider(new byte[0]));
            status.setText(tr("failed"));
        } else if (view.getProvider() != layout.provider()) {
            view.setProvider(layout.provider(), layout.patterns());
            raw.setText(tr("raw") + " · " + context.workspace().dexInput(owner).map(i -> i.entryName()).orElse(""));
            if (layout.definition() >= 0) {
                highlight(layout.definition(), 32);
            } else {
                status.setText(tr("noLink"));
            }
        }
        updateButtons();
    }

    // 切换期间不把旧 DEX 数据显示为 JVM 字节
    private void showClass() {
        cancel();
        long ticket = request;
        jvm.setSelected(true);
        view.setProvider(new ByteArrayProvider(new byte[0]));
        updateButtons();
        status.setText(tr("loading"));
        pending = BackgroundTasks.run("HEX Class", () -> {
            try {
                byte[] bytes = reader.call();
                if (bytes == null || bytes.length == 0) {
                    throw new IOException("Empty class");
                }
                var provider = new ByteArrayProvider(bytes);
                var patterns = new PatternModel();
                HexViewController.getInstance().applyHighlights(provider, patterns);
                Platform.runLater(() -> {
                    if (ticket == request && !context.workspace().isClosed()) {
                        view.setProvider(provider, patterns);
                        status.setText("");
                    }
                });
            } catch (Exception failure) {
                LOG.debug("读取转换字节失败: {}", owner, failure);
                fail(ticket);
            }
        }, _ -> fail(ticket));
    }

    // 仅当前请求有权更新提示
    private void fail(long ticket) {
        Platform.runLater(() -> {
            if (ticket == request) {
                status.setText(tr("failed"));
            }
        });
    }

    // 非指令区域和 JVM 模式均不提供 DEX 定位
    private Instruction current() {
        return layout == null || !raw.isSelected() ? null : layout.at(view.getSelection().getCursorPosition());
    }

    // 同步原始数据专属的操作入口
    private void updateButtons() {
        boolean disabled = layout == null || !raw.isSelected();
        definition.setDisable(disabled || layout.definition() < 0);
        classData.setDisable(disabled || layout.classData() < 0);
        methods.setDisable(disabled || methods.getItems().isEmpty());
        smali.setDisable(current() == null);
        javaButton.setDisable(current() == null);
    }

    // 精确选择字节区间
    private void highlight(int start, int length) {
        cancel();
        view.jumpTo(start);
        view.getSelection().select(start, (long) start + length - 1);
    }

    // 基本块若不连续仅定位入口指令, 不夹带无关的指令或数据表
    void select(String key, int first, int end) {
        showRaw();
        List<Instruction> body = layout == null ? null : layout.methods().get(key);
        if (body == null || first < 0 || first >= end || end > body.size()) {
            view.getSelection().clear();
            view.markDirty();
            status.setText(tr("noLink"));
            return;
        }
        int start = body.get(first).start();
        int limit = body.get(first).end();
        for (int i = first + 1; i < end; i++) {
            if (body.get(i).start() != limit) {
                limit = body.get(first).end();
                break;
            }
            limit = body.get(i).end();
        }
        highlight(start, limit - start);
    }

    /** 只向同一方法的控制流图返回实际点击的指令序号 */
    public int instructionAt(String key, Node target, double sceneX, double sceneY) {
        if (layout == null || !raw.isSelected()) {
            return -1;
        }
        var insn = layout.at(view.addressAt(target, sceneX, sceneY));
        return insn != null && key.equals(insn.method()) ? insn.index() : -1;
    }

    // 入口行必须属于本次源码快照
    void fromJava(int row, long revision) {
        showRaw();
        view.getSelection().clear();
        view.markDirty();
        mapJava(row, revision, null);
    }

    // 在后台查精确映射, 重新核对来源页, 版本号和用户选择
    private void mapJava(int row, long revision, Instruction target) {
        var panel = CodeViewPanel.forEditor(this);
        if (layout == null || panel == null || panel.getSourceCodeArea() == null
                || panel.sourceRevision() != revision || context != panel.getContextMenuContext()) {
            status.setText(tr("noLink"));
            return;
        }
        cancel();
        long ticket = request;
        int generation = panel.getDeck().cancelGeneration();
        String source = panel.getSourceCodeArea().getText();
        var snapshot = layout;
        status.setText(tr("loading"));
        pending = BackgroundTasks.run("HEX Java", () -> {
            try {
                var links = DexHexSource.find(context, snapshot, source, row, target);
                Platform.runLater(() -> {
                    if (request != ticket) {
                        return;
                    }
                    status.setText("");
                    if (panel.getDeck().cancelGeneration() != generation || context.workspace().isClosed()
                            || panel.sourceRevision() != revision || panel.getContextMenuContext() != context
                            || target != null && current() != target || getScene() == null) {
                        return;
                    }
                    if (links.size() != 1) {
                        status.setText(tr(links.isEmpty() ? "noLink" : "ambiguous"));
                        return;
                    }
                    var link = links.getFirst();
                    if (target == null) {
                        select(link.method(), link.start(), link.end());
                    } else {
                        var area = panel.getSourceCodeArea();
                        panel.getDeck().setSelected(CodeContentDeck.TAB_CODE);
                        area.select(TextPos.ofLeading(link.row(), area.getPlainText(link.row()).length()),
                                TextPos.ofLeading(link.row(), 0));
                        area.requestFocus();
                    }
                });
            } catch (RuntimeException failure) {
                LOG.debug("无法建立 Java 与 HEX 的映射: {}", owner, failure);
                fail(ticket);
            }
        }, _ -> fail(ticket));
    }

    // 刷新活动编辑器主题
    void reapplyTheme(ThemeData next) {
        theme = next;
        if (view != null && next != null) {
            view.getConfig().setColors(next.editorBackground(), next.editorForeground());
        }
    }

    /** 释放计时器及整份 DEX 引用 */
    @Override
    public void dispose() {
        cancel();
        super.dispose();
        if (view != null) {
            view.dispose();
            view = null;
        }
        layout = null;
    }
}
