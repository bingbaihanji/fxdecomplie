package com.bingbaihanji.soka.ui.android;

import com.bingbaihanji.soka.api.android.AndroidResources.Variant;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.task.BackgroundTasks.PoolType;
import javafx.scene.control.Label;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.StackPane;
import javafx.scene.shape.Rectangle;

import java.util.Locale;

/** 当前配置的颜色和位图预览, 不解析或执行 XML 绘图指令. */
final class ResourceBrowserPreview extends StackPane {
    // 预览边长
    private static final int SIZE = 80;
    // 切换配置时可单独取消的任务
    private final ResourceBrowserJob decoding = new ResourceBrowserJob();

    // 不可预览的资源不占用值面板的空间
    ResourceBrowserPreview() {
        getStyleClass().add("browser-preview");
        setMinSize(SIZE, SIZE);
        setMaxSize(SIZE, SIZE);
        managedProperty().bind(visibleProperty());
        setVisible(false);
    }

    // 仅为当前变体请求预览
    void show(Workspace workspace, String type, Variant variant) {
        if (type.equals("color")) {
            ResourcePreview.color(variant.value()).ifPresent(color -> {
                getChildren().setAll(new Rectangle(SIZE - 6, SIZE - 6, color));
                setVisible(true);
            });
        } else if ((type.equals("drawable") || type.equals("mipmap")) && !variant.path().isBlank()
                && !variant.path().toLowerCase(Locale.ROOT).endsWith(".xml")) {
            setVisible(true);
            decoding.run(PoolType.IO, () -> ResourcePreview.readImage(workspace, variant.path()),
                    this::display, error -> display(null));
        }
    }

    // 释放上次的缩略图
    void clear() {
        decoding.cancel();
        getChildren().clear();
        setVisible(false);
    }

    // 位图不可用时仍保留原文件的打开入口
    private void display(Image image) {
        if (image == null) {
            getChildren().setAll(new Label(ResourceBrowser.text("unavailable")));
            return;
        }
        ImageView view = new ImageView(image);
        view.setPreserveRatio(true);
        view.setFitWidth(SIZE - 6);
        view.setFitHeight(SIZE - 6);
        getChildren().setAll(view);
    }
}
