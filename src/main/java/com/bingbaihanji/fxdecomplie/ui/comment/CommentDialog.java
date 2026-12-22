package com.bingbaihanji.fxdecomplie.ui.comment;

import com.bingbaihanji.fxdecomplie.model.comment.CommentData;
import com.bingbaihanji.fxdecomplie.ui.DialogHelper;
import com.bingbaihanji.fxdecomplie.util.i18n.I18nUtil;
import javafx.geometry.Insets;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.DialogPane;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.Priority;
import javafx.stage.Window;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.function.Consumer;

/**
 * 注释输入弹窗
 *
 * @author bingbaihanji
 * @date 2026-06-21
 */
public final class CommentDialog {

    private static final Logger log = LoggerFactory.getLogger(CommentDialog.class);

    private CommentDialog() {
        throw new AssertionError("utility class");
    }

    /**
     * 显示注释输入弹窗
     *
     * @param owner          父窗口
     * @param className      类全限定路径
     * @param memberSignature 成员签名
     * @param line            行号
     * @param sourceHash      源码 hash
     * @param optionsHash     选项 hash
     * @param existing        已有注释(更新模式),null 为新增模式
     * @param onSave          保存回调
     */
    public static void show(Window owner, String className, String memberSignature,
                            int line, String sourceHash, String optionsHash,
                            CommentData existing, Consumer<CommentData> onSave) {
        // 创建弹窗,根据是否为更新模式设置标题
        Dialog<CommentData> dialog = new Dialog<>();
        dialog.initOwner(owner);
        dialog.setTitle(existing != null
                ? I18nUtil.getString("comment.updateTitle")
                : I18nUtil.getString("comment.title"));
        dialog.setResizable(true);

        // 构建表单布局
        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(8);
        grid.setPadding(new Insets(16));

        // 行号/成员标签
        Label infoLabel = new Label(I18nUtil.getString("comment.line") + ": " + line
                + (memberSignature != null && !memberSignature.isBlank()
                ? "  " + I18nUtil.getString("comment.member") + ": " + memberSignature : ""));
        grid.add(infoLabel, 0, 0, 2, 1);

        // 样式选择
        ComboBox<CommentData.CommentStyle> styleCombo = new ComboBox<>();
        styleCombo.getItems().addAll(CommentData.CommentStyle.values());
        styleCombo.setValue(existing != null ? existing.style() : CommentData.CommentStyle.LINE);
        grid.add(new Label(I18nUtil.getString("comment.style") + ":"), 0, 1);
        grid.add(styleCombo, 1, 1);

        // 文本输入
        TextArea textArea = new TextArea();
        textArea.setPromptText(I18nUtil.getString("comment.text"));
        textArea.setPrefRowCount(6);
        textArea.setPrefColumnCount(40);
        if (existing != null) {
            textArea.setText(existing.text());
        }
        GridPane.setHgrow(textArea, Priority.ALWAYS);
        GridPane.setVgrow(textArea, Priority.ALWAYS);
        grid.add(textArea, 0, 2, 2, 1);

        DialogPane dialogPane = dialog.getDialogPane();
        dialogPane.setContent(grid);
        dialogPane.getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);

        // 应用原生窗口样式
        DialogHelper.applyNativeStyle(dialog);

        // 结果转换器:点击确定时构建 CommentData,取消时返回 null
        dialog.setResultConverter(button -> {
            if (button != ButtonType.OK) {
                return null;
            }
            String text = textArea.getText();
            // 空文本处理:编辑模式允许清空(删除注释),新增模式拒绝空输入
            if (text == null || text.isBlank()) {
                return existing != null ? new CommentData(className, memberSignature, line,
                        sourceHash, optionsHash, styleCombo.getValue(),
                        "", "bingbaihanji", Instant.now().toString()) : null;
            }
            return new CommentData(className, memberSignature, line,
                    sourceHash, optionsHash, styleCombo.getValue(),
                    text, "bingbaihanji", Instant.now().toString());
        });

        // 显示弹窗并等待用户操作,保存时跳过新增的空注释
        dialog.showAndWait().ifPresent(comment -> {
            if (comment.text().isEmpty() && existing == null) {
                return; // 新增空注释不保存
            }
            onSave.accept(comment);
        });
    }

}
