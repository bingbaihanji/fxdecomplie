package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.api.android.AndroidResources.Entry;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.AndroidResourceService;
import com.bingbaihanji.soka.service.task.BackgroundTasks;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.event.Event;
import javafx.event.EventHandler;
import javafx.scene.Scene;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import javafx.stage.Popup;
import javafx.stage.Window;
import javafx.util.Duration;
import javafx.util.Subscription;
import jfx.incubator.scene.control.richtext.CodeArea;
import jfx.incubator.scene.control.richtext.model.StyledTextModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.Future;
import java.util.function.BiConsumer;

/** 在 Java, Smali 和 XML 编辑器上提供 APK 资源预览和定位, 不替换原有导航器. */
public final class ResourceHover {
    // 工作区关闭或资源插件异常时只记录诊断, 不影响已有导航.
    private static final Logger LOG = LoggerFactory.getLogger(ResourceHover.class);
    // 当前安装绑定的编辑器, 工作区和浏览器入口.
    private final CodeArea area;
    private final Workspace workspace;
    private final BiConsumer<String, Boolean> open;
    // 同一表达式内的小幅移动不重新加载缩略图.
    private final PauseTransition delay = new PauseTransition(Duration.millis(380));
    private ResourceHoverToken hovered;
    private double screenX;
    private double screenY;
    // 每个编辑器只保留当前任务和可见弹窗.
    private Future<?> task;
    private Popup popup;
    // 按原实例解除过滤器, 不改动 CodeLinkHandler 和面板的监听器.
    private final EventHandler<MouseEvent> mouse = this::handleMouse;
    private final EventHandler<KeyEvent> key = this::handleKey;
    private final EventHandler<ScrollEvent> scroll = _ -> hide();
    private Subscription subscriptions;
    // Ctrl 高亮装饰器只改变样式, 不应中断预览.
    private final StyledTextModel.Listener edit = change -> {
        if (change.isEdit()) {
            hide();
        }
    };

    // 一个实例只服务一次安装, 不跨编辑器或工作区复用.
    private ResourceHover(CodeArea area, Workspace workspace, BiConsumer<String, Boolean> open) {
        this.area = area;
        this.workspace = workspace;
        this.open = open;
    }

    /**
     * 在 FX 线程安装或替换资源交互. 工作区为空或资源不可用时仅清理旧绑定.
     * @param area 当前编辑器
     * @param ws 编辑器所属工作区
     * @param open 接收原始表达式和是否查找用法的回调
     */
    public static void install(CodeArea area, Workspace ws, BiConsumer<String, Boolean> open) {
        Objects.requireNonNull(area, "area");
        if (area.getProperties().remove(ResourceHover.class) instanceof ResourceHover previous) {
            previous.detach();
        }
        if (AndroidResourceService.available(ws)) {
            var binding = new ResourceHover(area, ws, Objects.requireNonNull(open, "open"));
            area.getProperties().put(ResourceHover.class, binding);
            binding.attach();
        }
    }

    // 窗口可能尚未挂载或稍后分离到独立窗口, 随场景切换焦点来源.
    private void attach() {
        delay.setOnFinished(_ -> load());
        area.addEventFilter(MouseEvent.ANY, mouse);
        area.addEventFilter(KeyEvent.KEY_PRESSED, key);
        area.addEventFilter(ScrollEvent.SCROLL, scroll);
        bindModel(null, area.getModel());
        subscriptions = Subscription.combine(
                area.modelProperty().subscribe(this::bindModel),
                area.focusedProperty().subscribe((_, _) -> hide()),
                area.sceneProperty().subscribe((_, _) -> hide()),
                area.sceneProperty().flatMap(Scene::windowProperty).flatMap(Window::focusedProperty)
                        .subscribe((_, _) -> hide()));
    }

    // 移除本次安装的所有监听和未完成的预览.
    private void detach() {
        subscriptions.unsubscribe();
        bindModel(area.getModel(), null);
        area.removeEventFilter(MouseEvent.ANY, mouse);
        area.removeEventFilter(KeyEvent.KEY_PRESSED, key);
        area.removeEventFilter(ScrollEvent.SCROLL, scroll);
    }

    // 文档替换和原地改写都使原字符位置失效.
    private void bindModel(StyledTextModel old, StyledTextModel current) {
        hide();
        if (old != null) {
            old.removeListener(edit);
        }
        if (current != null) {
            current.addListener(edit);
        }
    }

    // 仅在单击命中实际资源时先于冒泡阶段的类导航处理.
    private void handleMouse(MouseEvent event) {
        var type = event.getEventType();
        if (type == MouseEvent.MOUSE_EXITED || type == MouseEvent.MOUSE_PRESSED) {
            hide();
        } else if (type == MouseEvent.MOUSE_MOVED) {
            screenX = event.getScreenX();
            screenY = event.getScreenY();
            var token = underMouse(event);
            if (!Objects.equals(token, hovered)) {
                hide();
                hovered = token;
                if (token != null) {
                    delay.playFromStart();
                }
            }
        } else if (type == MouseEvent.MOUSE_CLICKED && !event.isConsumed() && event.isStillSincePress()
                && event.getButton() == MouseButton.PRIMARY && event.getClickCount() == 1
                && event.isControlDown() && !event.isAltDown() && !event.isShiftDown() && !event.isMetaDown()) {
            navigate(underMouse(event), false, event);
        }
    }

    // CodeArea 会把行尾空白映射到最近字符, 只接受段落中的实际文本命中.
    private ResourceHoverToken underMouse(MouseEvent event) {
        var node = event.getPickResult().getIntersectedNode();
        if (node instanceof TextFlow flow) {
            var point = flow.screenToLocal(event.getScreenX(), event.getScreenY());
            if (point == null || flow.getChildrenUnmodifiable().stream().noneMatch(child -> child instanceof Text
                    && child.getBoundsInParent().contains(point))) {
                return null;
            }
        } else if (!(node instanceof Text text) || !(text.getParent() instanceof TextFlow)) {
            return null;
        }
        if (area.getScene() == null || area.getSkin() == null) {
            return null;
        }
        var position = area.getTextPosition(event.getScreenX(), event.getScreenY());
        // 文本变更会清空 hovered, 同一范围内移动无需重复匹配长行.
        if (position != null && hovered != null && hovered.row() == position.index()
                && position.charIndex() >= hovered.start()
                && position.charIndex() < hovered.start() + hovered.text().length()) {
            return hovered;
        }
        return ResourceHoverToken.at(area, position, false);
    }

    // Alt+F7 使用插入点而非旧鼠标位置, 其他按键继续交给编辑器.
    private void handleKey(KeyEvent event) {
        if (event.getCode() != KeyCode.CONTROL && event.getCode() != KeyCode.ALT) {
            hide();
        }
        if (!event.isConsumed() && event.getCode() == KeyCode.F7 && event.isAltDown()
                && !event.isShiftDown() && !event.isControlDown() && !event.isMetaDown()) {
            navigate(ResourceHoverToken.at(area, area.getCaretPosition(), true), true, event);
        }
    }

    // 必须同步判定是否消费事件. 这里只查 APK 打开时已建立的内存索引, 不做文件读取.
    private void navigate(ResourceHoverToken token, boolean usages, Event event) {
        if (token != null && !workspace.isClosed() && resolve(token) != null) {
            event.consume();
            hide();
            open.accept(token.text(), usages);
        }
    }

    // 普通整数, 不存在或有歧义的引用和已关闭工作区均按未命中处理, 返回 null.
    private Entry resolve(ResourceHoverToken token) {
        try {
            return AndroidResourceService.table(workspace).resolve(token.text()).orElse(null);
        } catch (IOException | RuntimeException failure) {
            LOG.debug("无法查询编辑器资源", failure);
            return null;
        }
    }

    // 延迟结束后才在后台整理语言配置和解码图片.
    private void load() {
        var request = hovered;
        if (request == null || workspace.isClosed()) {
            return;
        }
        var locale = I18nUtil.getCurrentLocale();
        task = BackgroundTasks.run(BackgroundTasks.PoolType.IO, "resource-hover", () -> {
            Entry entry = resolve(request);
            if (entry != null && !Thread.currentThread().isInterrupted()) {
                var preview = ResourceHoverPreview.load(workspace, entry, locale);
                Platform.runLater(() -> show(request, preview));
            }
        });
    }

    // 使用请求身份防止移开又移回同一表达式时旧结果覆盖新预览.
    private void show(ResourceHoverToken request, ResourceHoverPreview preview) {
        Scene scene = area.getScene();
        if (request != hovered || scene == null || scene.getWindow() == null || !scene.getWindow().isFocused()
                || !area.isHover() || !AndroidResourceService.available(workspace)) {
            return;
        }
        popup = new Popup();
        popup.setHideOnEscape(false);
        popup.getContent().add(preview.content(request.candidate()));
        popup.show(area, screenX + 12, screenY + 20);
        // 屏幕边缘自动纠偏时避免遮住光标, 否则编辑器会立刻收到移出事件.
        if (popup.getY() <= screenY && popup.getY() + popup.getHeight() >= screenY) {
            popup.setY(screenY - popup.getHeight() - 12);
        }
    }

    // 先撤销身份再取消任务, 即使任务已排入 FX 队列也不会再次弹出.
    private void hide() {
        hovered = null;
        delay.stop();
        if (task != null) {
            BackgroundTasks.cancel(task);
            task = null;
        }
        if (popup != null) {
            popup.hide();
            popup = null;
        }
    }
}
