package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.bytecode.ClassFileParser;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import jfx.incubator.scene.control.richtext.CodeArea;
import jfx.incubator.scene.control.richtext.TextPos;
import org.objectweb.asm.ClassReader;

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
    private final Callable<String> smaliReader;

    private CodeArea codeArea;

    // 行号索引与文本一并在后台生成, 在 FX 线程同时发布.
    private Map<String, int[]> lines = Map.of();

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
    SmaliContentPanel(byte[] classBytes, Callable<String> reader) {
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
    protected Object buildContentAsync(Object cancelToken) throws Exception {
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
        if (contentData instanceof Listing listing) {
            lines = listing.lines();
            area.setText(listing.text());
        } else {
            area.setText(contentData == null ? "" : contentData.toString());
        }
        applyFontAndLineNumbers(area);
        this.codeArea = area;
        return area;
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

    /** @return JVM 指令视图编辑器 */
    public CodeArea getCodeArea() {
        return codeArea;
    }

    @Override
    public void dispose() {
        super.dispose();
        lines = Map.of();
        codeArea = null;
    }
}
