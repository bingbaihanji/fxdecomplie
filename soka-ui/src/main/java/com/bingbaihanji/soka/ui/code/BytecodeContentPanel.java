package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.bytecode.ClassFileParser;
import jfx.incubator.scene.control.richtext.CodeArea;
import org.objectweb.asm.ClassReader;

import java.util.concurrent.Callable;

/**
 * 字节码内容面板,使用自定义 BytecodeTextBuilder 生成含常量池 hex 偏移 完整结构信息的字节码文本
 *
 * @author bingbaihanji
 * @date 2026-06-21
 */
public class BytecodeContentPanel extends AbstractCodeContentPanel {

    private final byte[] classBytes;
    private final Callable<byte[]> classReader;

    private CodeArea codeArea;

    /**
     * @param classBytes 类文件的原始字节码,为 null 时显示无数据提示
     */
    public BytecodeContentPanel(byte[] classBytes) {
        this(classBytes, null);
    }

    // 未预先转换的 Android 类由后台任务读取.
    BytecodeContentPanel(byte[] classBytes, Callable<byte[]> reader) {
        this.classReader = reader;
        this.classBytes = classBytes == null ? null : classBytes.clone();
    }

    /** @return 内容类型标识 "bytecode" */
    @Override
    public String getContentType() {
        return "bytecode";
    }

    /** 在后台线程中使用 BytecodeTextBuilder + ASM 构建字节码文本 */
    @Override
    protected Object buildContentAsync(Object cancelToken) throws Exception {
        byte[] bytes = classBytes == null && classReader != null ? classReader.call() : classBytes;
        if (bytes == null || bytes.length == 0) {
            return "// 无字节码数据";
        }

        try {
            BytecodeTextBuilder builder = new BytecodeTextBuilder(bytes);
            ClassReader reader = new ClassReader(bytes);
            reader.accept(builder, 0);
            return builder.build();
        } catch (Exception e) {
            return "// ASM 字节码视图解析失败: " + e.getMessage()
                    + System.lineSeparator() + System.lineSeparator()
                    + ClassFileParser.summary(bytes);
        }
    }

    /** 创建字节码展示用的只读 CodeArea,应用 BytecodeHighlighter 语法高亮 */
    @Override
    protected javafx.scene.Node createContent(Object contentData) {
        CodeArea area = new CodeArea();
        area.getStyleClass().add("code-editor");
        area.setEditable(false);
        area.setSyntaxDecorator(new BytecodeHighlighter());
        area.setText(contentData == null ? "" : contentData.toString());
        applyFontAndLineNumbers(area);
        this.codeArea = area;
        return area;
    }

    /** @return 字节码编辑器 */
    public CodeArea getCodeArea() {
        return codeArea;
    }

    /** 释放资源,清除 CodeArea 引用 */
    @Override
    public void dispose() {
        super.dispose();
        codeArea = null;
    }
}
