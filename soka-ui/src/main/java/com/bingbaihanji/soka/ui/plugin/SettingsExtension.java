package com.bingbaihanji.soka.ui.plugin;

import com.bingbaihanji.sunsen.api.annotation.ExtensionPoint;
import javafx.scene.Node;

/**
 * 插件设置页扩展点: 插件实现本接口并标注 {@code @Extension}, 可向设置对话框添加独立标签页.
 */
@ExtensionPoint(id = "soka.ui.settings", description = "向 Soka 设置对话框添加插件设置页")
public interface SettingsExtension {

    /** 扩展唯一标识 */
    String getId();

    /** 设置页标题 */
    String getTitle();

    /** 创建设置页内容节点(由宿主在 JavaFX 线程调用) */
    Node createContent();

    /** 用户确认应用设置时调用, 默认无操作 */
    default void apply() {
    }

    /** 对话框关闭时释放资源, 默认无操作 */
    default void close() {
    }
}
