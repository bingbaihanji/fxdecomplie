package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.bytecode.ClassFileParser;
import com.bingbaihanji.soka.service.android.DexDisassembly;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.MenuItem;
import jfx.incubator.scene.control.richtext.CodeArea;
import jfx.incubator.scene.control.richtext.TextPos;
import org.objectweb.asm.ClassReader;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Android 使用原始 DEX 反汇编, 普通 class 使用 ASM 展示 JVM 指令.
 *
 * @author bingbaihanji
 * @date 2026-06-21
 */
public class SmaliContentPanel extends AbstractCodeContentPanel {

    private final byte[] classBytes;

    // 原始 DEX 的读取器, 不保存整份 DEX.
    private final Callable<DexDisassembly.Listing> smaliReader;

    private CodeArea codeArea;

    // 行号索引与文本一并在后台生成, 在 FX 线程同时发布.
    private Map<String, int[]> lines = Map.of();

    // DEX 方法的 Smali 行范围, 与上面的指令行表同源.
    private List<DexDisassembly.MethodRange> methods = List.of();

    /** 单次加载生成的 JVM 文本及方法内指令行表. */
    private record Listing(String text, Map<String, int[]> lines) { }

    /**
     * 使用类字节码构造 Smali 视图面板
     *
     * @param classBytes 类文件字节码
     */
    public SmaliContentPanel(byte[] classBytes) {
        this(classBytes, null);
    }

    // 在后台构建内容时才使用绑定的原始指令读取器.
    SmaliContentPanel(byte[] classBytes, Callable<DexDisassembly.Listing> reader) {
        this.smaliReader = reader;
        this.classBytes = reader != null || classBytes == null ? null : classBytes.clone();
    }

    /** @return 内容类型标识 */
    @Override
    public String getContentType() {
        return "smali";
    }

    /** 异步构建 Smali 文本,解析失败时返回摘要信息 */
    @Override
    protected Object buildContentAsync(Object cancelToken) {
        if (smaliReader != null) {
            try {
                return smaliReader.call();
            } catch (Exception e) {
                return "# " + I18nUtil.getString("tab.smali.failed", e.getMessage());
            }
        }
        if (classBytes == null || classBytes.length == 0) {
            return "// 无字节码数据";
        }

        try {
            SmaliTextBuilder builder = new SmaliTextBuilder();
            ClassReader reader = new ClassReader(classBytes);
            reader.accept(builder, ClassReader.SKIP_FRAMES);
            return new Listing(builder.build(), builder.instructionLines());
        } catch (Exception e) {
            return "// JVM 指令视图解析失败: " + e.getMessage()
                    + System.lineSeparator() + System.lineSeparator()
                    + ClassFileParser.summary(classBytes);
        }
    }

    /** 创建 Smali 代码展示区域,注册 SmaliHighlighter */
    @Override
    protected javafx.scene.Node createContent(Object contentData) {
        CodeArea area = new CodeArea();
        area.getStyleClass().add("code-editor");
        area.setEditable(false);
        area.setSyntaxDecorator(new SmaliHighlighter());
        if (contentData instanceof DexDisassembly.Listing listing) {
            lines = listing.lines();
            methods = listing.methods();
            area.setText(listing.text());
            installDexMenu(area);
            var panel = CodeViewPanel.forEditor(this);
            if (panel != null) {
                panel.installResources(area);
            }
        } else if (contentData instanceof Listing listing) {
            lines = listing.lines();
            area.setText(listing.text());
        } else {
            area.setText(contentData == null ? "" : contentData.toString());
        }
        applyFontAndLineNumbers(area);
        this.codeArea = area;
        return area;
    }

    // 原始方法签名直接来自反汇编事件, 混淆或 Java 反编译失败时仍可构图.
    private void installDexMenu(CodeArea area) {
        var cfg = new MenuItem(I18nUtil.getString("context.cfg"));
        var hex = new MenuItem(I18nUtil.getString("hex.showDex"));
        var menu = new ContextMenu(cfg, hex);
        area.setContextMenu(menu);
        area.setOnContextMenuRequested(event -> {
            TextPos pos = event.isKeyboardTrigger() ? area.getCaretPosition()
                    : area.getTextPosition(event.getScreenX(), event.getScreenY());
            var method = pos == null ? null : methodAt(pos.index());
            cfg.setDisable(method == null);
            String key = method == null ? "" : method.name() + method.descriptor();
            int index = method == null ? -1 : instructionAt(key, pos.index());
            hex.setDisable(index < 0);
            hex.setOnAction(_ -> {
                var panel = CodeViewPanel.forEditor(area);
                if (panel != null && index >= 0) {
                    panel.getDeck().showDexHex(key, index, index + 1);
                }
            });
            cfg.setOnAction(_ -> {
                var panel = CodeViewPanel.forEditor(area);
                if (panel != null && panel.getContextMenuHandler() != null) {
                    panel.getContextMenuHandler().showControlFlowGraph(panel.getContextMenuContext(), area, pos);
                }
            });
            menu.show(area, event.getScreenX(), event.getScreenY());
            event.consume();
        });
    }

    /** 按零基显示行获取原始 DEX 方法, 类头和方法之间的空白不属于任何方法. */
    public DexDisassembly.MethodRange methodAt(int row) {
        for (var method : methods) {
            if (row >= method.start() && row < method.end()) {
                return method;
            }
        }
        return null;
    }

    /** 仅真实指令行可反查, 标签, 调试行和数据表不就近吸附到其他指令. */
    public int instructionAt(String method, int row) {
        int[] rows = lines.get(method);
        return rows == null ? -1 : java.util.Arrays.binarySearch(rows, row);
    }

    // 精确选中目标基本块, 反向选择使光标和滚动位置停在入口.
    void selectInstructions(String method, int start, int end) {
        int[] rows = lines.get(method);
        if (codeArea == null || rows == null || start < 0 || end <= start || end > rows.length) {
            return;
        }
        int last = rows[end - 1];
        codeArea.select(TextPos.ofLeading(last, codeArea.getPlainText(last).length()),
                TextPos.ofLeading(rows[start], 0));
        codeArea.requestFocus();
    }

    /** @return Smali 或 JVM 指令视图编辑器 */
    public CodeArea getCodeArea() {
        return codeArea;
    }

    /** 释放当前类的指令行表和编辑器. */
    @Override
    public void dispose() {
        super.dispose();
        lines = Map.of();
        methods = List.of();
        codeArea = null;
    }
}
