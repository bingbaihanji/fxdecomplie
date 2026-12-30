package com.bingbaihanji.soka.ui.graph;

import com.bingbaihanji.soka.decompiler.BdecDecompiler.MethodPreview;
import com.bingbaihanji.soka.ui.code.CodeContentDeck;
import com.bingbaihanji.soka.ui.code.CodeViewContext;
import com.bingbaihanji.soka.ui.code.CodeViewPanel;
import com.bingbaihanji.soka.ui.code.DexHexPanel;
import com.bingbaihanji.soka.ui.code.SmaliContentPanel;
import com.bingbaihanji.soka.ui.graph.CfgAnalyzer.Range;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.event.EventHandler;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.RadioButton;
import javafx.scene.control.TabPane;
import javafx.scene.control.ToggleGroup;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import jfx.incubator.scene.control.richtext.CodeArea;
import jfx.incubator.scene.control.richtext.TextPos;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** 一个 DEX 图窗口的定位会话. 仅监听来源编辑器和由该图打开的内部类 Smali. */
public final class DexCfgNavigation {
    private final GraphDialog dialog;
    private final CfgAnalyzer.Graph graph;
    private final String method;
    private final CfgSourceMap links;
    private final WeakReference<CodeViewPanel> origin;
    private final WeakReference<CodeViewContext> context;
    private final long revision;
    private final BiConsumer<CodeViewPanel, Consumer<CodeViewPanel>> nested;
    private final RadioButton javaButton = new RadioButton("Java");
    private final RadioButton smaliButton = new RadioButton(I18nUtil.getString("tab.smali"));
    private final RadioButton hexButton = new RadioButton("HEX");
    private final Label status = new Label();
    private final EventHandler<MouseEvent> editorClick = this::onEditorClick;
    private WeakReference<CodeViewPanel> nestedPanel = new WeakReference<>(null);
    private Range selected;
    // 丢弃较早的内部类打开回调.
    private long sequence;

    /** 来源页与弹窗相互独立, 弹窗只弱引用可被关闭或替换的编辑器. */
    public DexCfgNavigation(GraphDialog dialog, CfgAnalyzer.Graph graph, String method, CfgSourceMap links,
                            WeakReference<CodeViewPanel> origin, WeakReference<CodeViewContext> context,
                            long revision,
                            BiConsumer<CodeViewPanel, Consumer<CodeViewPanel>> nested) {
        this.dialog = dialog;
        this.graph = graph;
        this.method = method;
        this.links = links;
        this.origin = origin;
        this.context = context;
        this.revision = revision;
        this.nested = nested;
    }

    /** 初次右键仅反查并高亮, 不移动来源编辑器的光标. */
    public void show(boolean fromSmali, int row) {
        dialog.showCfg(graph, this::navigate);
        var group = new ToggleGroup();
        javaButton.setId("cfg-java");
        smaliButton.setId("cfg-smali");
        hexButton.setId("cfg-hex");
        status.setId("cfg-location");
        javaButton.setToggleGroup(group);
        smaliButton.setToggleGroup(group);
        hexButton.setToggleGroup(group);
        hexButton.setOnAction(_ -> jumpSelected());
        group.selectToggle(fromSmali ? smaliButton : javaButton);
        javaButton.setOnAction(_ -> jumpSelected());
        smaliButton.setOnAction(_ -> jumpSelected());
        var controls = new HBox(10, new Label(I18nUtil.getString("cfg.jump")), javaButton, smaliButton, hexButton, status);
        controls.setAlignment(Pos.CENTER_LEFT);
        dialog.installNavigation(controls);
        var panel = origin.get();
        if (invalid(panel)) {
            return;
        }
        panel.addEventFilter(MouseEvent.MOUSE_CLICKED, editorClick);
        var previous = dialog.getOnHidden();
        dialog.setOnHidden(event -> {
            detach(origin.get());
            detach(nestedPanel.get());
            if (previous != null) {
                previous.handle(event);
            }
        });
        if (fromSmali && panel.getDeck().getActivePanel() instanceof SmaliContentPanel smali) {
            reveal(links.atInstruction(smali.instructionAt(method, row)), -1);
        } else if (!fromSmali && panel.sourceRevision() == revision) {
            reveal(links.atRow(row), row);
        }
    }

    /** 片段反查与编辑器使用同一个选块状态, 不把片段行号传给整类定位. */
    public void installPreview(MethodPreview preview) {
        dialog.installPreview(graph, preview, (matches, row) -> {
            selectBlocks(matches);
            if (matches.isEmpty()) {
                status.setText(I18nUtil.getString("cfg.noBlock"));
                return;
            }
            if (matches.size() == 1) {
                var block = matches.getFirst();
                boolean exact = preview.exactAt(row, block.start(), block.end());
                status.setText(I18nUtil.getString(exact ? "cfg.fragmentExact" : "cfg.fragmentInferred", row + 1));
                return;
            }
            // 多块反查按片段本身的来源统计, 整类源码的行号不适用于这里.
            long exact = matches.stream().filter(block -> preview.exactAt(row, block.start(), block.end())).count();
            status.setText(I18nUtil.getString("cfg.multiple", matches.size(), exact, matches.size() - exact, 0));
        });
    }

    // 关闭窗口后不允许编辑器的事件处理器继续保留图形和指令快照.
    private void detach(CodeViewPanel panel) {
        if (panel != null) {
            panel.removeEventFilter(MouseEvent.MOUSE_CLICKED, editorClick);
        }
    }

    // 原标签替换, 关闭或迁移上下文后不再向其写入选择.
    private boolean invalid(CodeViewPanel panel) {
        var expected = context.get();
        return panel == null || panel.getScene() == null || panel.getScene().getWindow() != dialog.getOwner()
                || expected == null || !dialog.isShowing() || panel.getContextMenuContext() != expected
                || expected.workspace().isClosed();
    }

    // 切换跳转目标时可直接查看刚选中的块, 多选时等待用户明确选择.
    private void jumpSelected() {
        if (selected != null) {
            navigate(selected);
        }
    }

    // 只处理真实鼠标点击, 程序化选区变更不会反馈到 CFG.
    private void onEditorClick(MouseEvent event) {
        if (event.getButton() != MouseButton.PRIMARY || !event.isStillSincePress() || event.isShortcutDown()
                || !(event.getTarget() instanceof Node target) || invalid(origin.get())) {
            return;
        }
        var panel = CodeViewPanel.forEditor(target);
        if (panel == null) {
            return;
        }
        for (Node node = target; node != panel && node != null; node = node.getParent()) {
            if (node instanceof DexHexPanel hex
                    && (nested == null ? panel == origin.get() : panel == nestedPanel.get())) {
                int index = hex.instructionAt(method, target, event.getSceneX(), event.getSceneY());
                if (index >= 0) {
                    reveal(links.atInstruction(index), -1);
                }
                return;
            }
            if (node instanceof CodeArea area) {
                var pos = area.getTextPosition(event.getScreenX(), event.getScreenY());
                if (pos == null) {
                    return;
                }
                if (panel == origin.get() && area == panel.getSourceCodeArea()) {
                    if (panel.sourceRevision() != revision) {
                        status.setText(I18nUtil.getString("cfg.changed"));
                        return;
                    }
                    reveal(links.atRow(pos.index()), pos.index());
                } else if ((nested == null ? panel == origin.get() : panel == nestedPanel.get())
                        && panel.getDeck().getActivePanel() instanceof SmaliContentPanel smali
                        && smali.getCodeArea() == area) {
                    reveal(links.atInstruction(smali.instructionAt(method, pos.index())), -1);
                }
                return;
            }
        }
    }

    // 同一行的多个基本块同时高亮, 不隐式选中第一项.
    private void selectBlocks(List<Range> matches) {
        sequence++;
        selected = matches.size() == 1 ? matches.getFirst() : null;
        dialog.revealBlocks(graph, matches);
    }

    // 从原始编辑器反查时才以整类源码行为匹配条件.
    private void reveal(List<Range> matches, int javaRow) {
        selectBlocks(matches);
        if (selected != null) {
            describe(selected, javaRow);
        } else if (matches.isEmpty()) {
            status.setText(I18nUtil.getString("cfg.noBlock"));
        } else {
            // 同一行可同时是普通指令的精确位置和其他跳转块的结构锚点.
            long exact = matches.stream().filter(block -> links.lineAt(block, javaRow)
                    .filter(CfgSourceMap.Line::exact).isPresent()).count();
            long synthetic = matches.stream().filter(block -> links.lineAt(block, javaRow)
                    .filter(line -> line.origin() == CfgSourceMap.Origin.SYNTHETIC).isPresent()).count();
            status.setText(I18nUtil.getString("cfg.multiple", matches.size(), exact,
                    matches.size() - exact - synthetic, synthetic));
        }
    }

    // 合成位置与真实语句的结构推断分别展示.
    private void describe(Range range, int javaRow) {
        var position = links.lineAt(range, javaRow).or(() -> links.first(range));
        status.setText(position.map(line -> I18nUtil.getString(switch (line.origin()) {
            case EXACT -> "cfg.javaLine";
            case STRUCTURE -> "cfg.estimated";
            case SYNTHETIC -> "cfg.synthetic";
        }, line.row() + 1))
                .orElseGet(() -> I18nUtil.getString("cfg.noJava")));
    }

    // 从内部类 Smali 返回时重新激活原标签, 不操作其他分屏或窗口的同名类.
    private static void selectTab(CodeViewPanel panel) {
        for (var parent = panel.getParent(); parent != null; parent = parent.getParent()) {
            if (parent instanceof TabPane pane) {
                pane.getTabs().stream().filter(tab -> tab.getContent() == panel).findFirst()
                        .ifPresent(pane.getSelectionModel()::select);
                return;
            }
        }
    }

    // Java 不可定位时保留精确的 Smali 跳转, 不使用原始调试行或比例映射.
    private void navigate(Range range) {
        long request = ++sequence;
        selected = range;
        describe(range, -1);
        var panel = origin.get();
        if (invalid(panel)) {
            status.setText(I18nUtil.getString("cfg.changed"));
            return;
        }
        var line = links.first(range);
        if (javaButton.isSelected() && line.isPresent()) {
            int row = line.get().row();
            var area = panel.getSourceCodeArea();
            if (panel.sourceRevision() != revision || area == null || row >= area.getParagraphCount()) {
                status.setText(I18nUtil.getString("cfg.changed"));
                return;
            }
            selectTab(panel);
            panel.getDeck().setSelected(CodeContentDeck.TAB_CODE);
            String text = area.getPlainText(row);
            area.select(TextPos.ofLeading(row, text.length()),
                    TextPos.ofLeading(row, text.length() - text.stripLeading().length()));
            area.requestFocus();
        } else if (nested == null) {
            selectTab(panel);
            showRaw(panel, range);
        } else {
            nested.accept(panel, target -> {
                if (sequence != request || invalid(origin.get())) {
                    return;
                }
                if (target != nestedPanel.get()) {
                    detach(nestedPanel.get());
                    nestedPanel = new WeakReference<>(target);
                    target.addEventFilter(MouseEvent.MOUSE_CLICKED, editorClick);
                }
                showRaw(target, range);
            });
        }
    }

    // 使用原始指令序号, 不将块编号或调试行号当作字节偏移
    private void showRaw(CodeViewPanel panel, Range range) {
        if (hexButton.isSelected()) {
            panel.getDeck().showDexHex(method, range.start(), range.end());
        } else {
            panel.getDeck().showInstructions(method, range.start(), range.end());
        }
    }
}
