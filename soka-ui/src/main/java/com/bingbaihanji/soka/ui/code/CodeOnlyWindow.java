package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.config.AppConfig;
import com.bingbaihanji.soka.api.decompiler.DecompilerContext;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.service.decompile.ClassSourceService;
import com.bingbaihanji.soka.model.workspace.CodeMetadata;
import com.bingbaihanji.soka.model.comment.CommentScope;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.OpenFile;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.service.task.BackgroundTasks;
import com.bingbaihanji.soka.service.workspace.NavigationService;
import com.bingbaihanji.soka.service.comment.CommentExportDecorator;
import com.bingbaihanji.soka.config.DecompilerOptions;
import com.bingbaihanji.soka.service.decompile.DecompilerRunner;
import com.bingbaihanji.soka.ui.DialogHelper;
import com.bingbaihanji.soka.ui.IconHelper;
import com.bingbaihanji.soka.ui.outline.OutlineParser;
import com.bingbaihanji.soka.ui.theme.AppTheme;
import com.bingbaihanji.soka.ui.theme.VsCodeThemeLoader;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import com.bingbaihanji.windows.jfx.DefaultWindowTheme;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.DataFormat;
import javafx.scene.input.DragEvent;
import javafx.scene.input.Dragboard;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.BorderPane;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 轻量级纯代码窗口,用于分离的编辑器标签页
 * 支持与主窗口之间的跨窗口标签拖放
 */
public final class CodeOnlyWindow {

    public static final DataFormat CODE_TAB_FORMAT =
            new DataFormat("application/x-soka-code-tab");

    private static final String DRAG_SOURCE_INSTALLED =
            "soka.codeTabDragSourceInstalled";

    private static final String ENGINE_SWITCH_TASK =
            "soka.codeOnly.engineSwitchTask";

    private static final String ENGINE_SWITCH_REQUEST =
            "soka.codeOnly.engineSwitchRequest";

    /** 每个标签页当前有效的引擎切换请求 ID,支持跨线程安全读取 */
    private static final java.util.concurrent.ConcurrentMap<CodeEditorTab, AtomicLong>
            ACTIVE_ENGINE_REQUESTS = new java.util.concurrent.ConcurrentHashMap<>();

    private static final String CODE_ONLY_TARGET =
            "soka.codeOnly.target";

    private static final String CODE_ONLY_SPLIT_EDITOR =
            "soka.codeOnly.splitEditor";

    private static final String CODE_ONLY_CLOSE_CLEANUP =
            "soka.codeOnly.closeCleanup";

    private static final String ORIGINAL_HANDLERS_SAVED =
            "soka.codeOnly.originalHandlersSaved";

    private static final String ORIGINAL_SPLIT_HANDLER =
            "soka.codeOnly.originalSplitHandler";

    private static final String ORIGINAL_ENGINE_HANDLER =
            "soka.codeOnly.originalEngineHandler";

    private static final String TOKEN_PREFIX = "soka-code-tab:";

    private static final int MAX_DRAG_PAYLOADS = 128;

    private static final int METADATA_SOURCE_THRESHOLD = 500_000;

    /** 拖拽负载及其创建时间戳(毫秒),用于定期清理过期条目 */
    private static final Map<String, TimestampedPayload> DRAG_PAYLOADS =
            new ConcurrentHashMap<>();

    private static final Map<String, TabPane> DRAG_SOURCES =
            new ConcurrentHashMap<>();

    private static final Map<String, CodeEditorTab> DRAG_SOURCE_TABS =
            new ConcurrentHashMap<>();

    private static final AtomicLong ENGINE_SWITCH_IDS = new AtomicLong();

    /** 拖拽负载存活时间阈值(毫秒),超过此时间的条目在 trim 时被清理 */
    private static final long DRAG_PAYLOAD_TTL_MS = 60_000L;

    private static final Logger log = LoggerFactory.getLogger(CodeOnlyWindow.class);

    private final AppConfig config;

    private final VsCodeThemeLoader.ThemeData editorTheme;

    private final SplitEditorPane splitEditorPane;

    private final TabPane tabPane;

    private final Stage stage;

    // 以工作区实例而非文件名隔离拖入同一窗口的不同会话.
    private final Map<Workspace, NavigationService> histories = new java.util.IdentityHashMap<>();

    private CodeOnlyWindow(AppConfig config, Stage stage) {
        this.config = config;
        this.editorTheme = AppTheme.loadEditorTheme(config);
        this.splitEditorPane = new SplitEditorPane(config, editorTheme);
        this.tabPane = splitEditorPane.primaryTabPane();
        markCodeOnlyPane(tabPane, splitEditorPane);
        this.stage = stage;
    }

    /** 从源标签页打开一个新的纯代码窗口,位置相对主窗口偏移 */
    public static CodeOnlyWindow openFrom(CodeEditorTab sourceTab, AppConfig config,
                                          Stage owner) {
        Stage stage = new Stage();
        IconHelper.setStageIcon(stage);
        if (owner != null) {
            stage.setX(owner.getX() + 56);
            stage.setY(owner.getY() + 56);
            stage.setWidth(Math.max(760, owner.getWidth() * 0.72));
            stage.setHeight(Math.max(520, owner.getHeight() * 0.72));
        } else {
            stage.setWidth(960);
            stage.setHeight(640);
        }

        CodeOnlyWindow window = new CodeOnlyWindow(config, stage);
        window.addTab(copyTab(sourceTab, config, window.editorTheme));
        window.show();
        return window;
    }

    /** 为单个 CodeEditorTab 标题启用拖拽 */
    public static void enableTabDrag(CodeEditorTab tab) {
        Node title = tab.getGraphic();
        if (title == null || Boolean.TRUE.equals(title.getProperties().get(DRAG_SOURCE_INSTALLED))) {
            return;
        }
        title.getProperties().put(DRAG_SOURCE_INSTALLED, true);
        title.addEventFilter(MouseEvent.DRAG_DETECTED, event -> {
            TabPane pane = tab.getTabPane();
            if (pane != null) {
                pane.getSelectionModel().select(tab);
            }
            startCodeTabDrag(title, tab);
            event.consume();
        });
    }

    /** 启动标签页拖拽,将标签序列化为负载并通过剪贴板传递 */
    private static void startCodeTabDrag(Node source, CodeEditorTab tab) {
        if (!tab.isSourceReady()) {
            return;
        }
        var dragboard = source.startDragAndDrop(TransferMode.MOVE);
        String token = UUID.randomUUID().toString();
        DRAG_PAYLOADS.put(token, new TimestampedPayload(toPayload(tab), System.currentTimeMillis()));
        DRAG_SOURCE_TABS.put(token, tab);
        TabPane sourcePane = tab.getTabPane();
        if (sourcePane != null) {
            DRAG_SOURCES.put(token, sourcePane);
        }
        trimDragPayloads();
        ClipboardContent content = new ClipboardContent();
        content.put(CODE_TAB_FORMAT, token);
        content.putString(TOKEN_PREFIX + token);
        dragboard.setContent(content);
        DragCleanupHandler cleanup = new DragCleanupHandler(source, token);
        source.addEventHandler(DragEvent.DRAG_DONE, cleanup);
    }

    /**
     * 在任意 TabPane 上安装跨窗口标签拖放处理器
     * 由主窗口和辅助窗口调用
     */
    public static void installDragDropHandlers(TabPane tabPane, AppConfig config,
                                               VsCodeThemeLoader.ThemeData editorTheme) {
        tabPane.addEventFilter(DragEvent.DRAG_OVER, event -> {
            TabPane sourcePane = resolveSourcePane(event.getDragboard(), false);
            if (sourcePane != tabPane && hasPayload(event.getDragboard())) {
                event.acceptTransferModes(TransferMode.MOVE);
                event.consume();
            }
        });
        tabPane.addEventFilter(DragEvent.DRAG_DROPPED, event -> {
            String token = getDragToken(event.getDragboard());
            if (dropTabInto(tabPane, token, config, editorTheme, false)) {
                event.setDropCompleted(true);
                event.consume();
                return;
            }
            event.setDropCompleted(false);
        });
        enableTabDragListener(tabPane);
    }

    /**
     * 添加一个监听器,每当 CodeEditorTab 添加到 TabPane 时调用 enableTabDrag,
     * 并在标签页移除时清理 ACTIVE_ENGINE_REQUESTS 防止内存泄漏
     */
    public static void enableTabDragListener(TabPane tabPane) {
        tabPane.getTabs().addListener(
                (javafx.collections.ListChangeListener<Tab>) change -> {
                    while (change.next()) {
                        if (change.wasAdded()) {
                            for (Tab tab : change.getAddedSubList()) {
                                if (tab instanceof CodeEditorTab codeTab) {
                                    enableTabDrag(codeTab);
                                }
                            }
                        }
                        if (change.wasRemoved()) {
                            for (Tab tab : change.getRemoved()) {
                                if (tab instanceof CodeEditorTab codeTab) {
                                    ACTIVE_ENGINE_REQUESTS.remove(codeTab);
                                }
                            }
                        }
                    }
                });
    }

    // ==================== 拖拽源 ====================

    private static boolean hasPayload(Dragboard dragboard) {
        return resolvePayload(dragboard, false) != null;
    }

    private static CodeTabPayload resolvePayload(Dragboard dragboard, boolean remove) {
        CodeTabPayload payload = resolvePayload(
                dragboard.getContent(CODE_TAB_FORMAT), remove);
        if (payload != null) {
            return payload;
        }
        String text = dragboard.getString();
        if (text != null && text.startsWith(TOKEN_PREFIX)) {
            return resolvePayload(text.substring(TOKEN_PREFIX.length()), remove);
        }
        return null;
    }

    // ==================== 拖拽目标(共享,任意 TabPane 均可使用) ====================

    private static CodeTabPayload resolvePayload(String token, boolean remove) {
        if (token == null) {
            return null;
        }
        TimestampedPayload tp = remove ? DRAG_PAYLOADS.remove(token) : DRAG_PAYLOADS.get(token);
        return tp == null ? null : tp.payload();
    }

    private static CodeTabPayload resolvePayload(Object content, boolean remove) {
        if (content instanceof CodeTabPayload payload) {
            return payload;
        }
        if (content instanceof String token) {
            TimestampedPayload tp = remove ? DRAG_PAYLOADS.remove(token) : DRAG_PAYLOADS.get(token);
            return tp == null ? null : tp.payload();
        }
        return null;
    }

    // ==================== 负载辅助方法 ====================

    private static String getDragToken(Dragboard dragboard) {
        Object content = dragboard.getContent(CODE_TAB_FORMAT);
        if (content instanceof String token) {
            return token;
        }
        String text = dragboard.getString();
        if (text != null && text.startsWith(TOKEN_PREFIX)) {
            return text.substring(TOKEN_PREFIX.length());
        }
        return null;
    }

    private static TabPane resolveSourcePane(Dragboard dragboard, boolean remove) {
        String token = getDragToken(dragboard);
        return resolveSourcePane(token, remove);
    }

    private static TabPane resolveSourcePane(String token, boolean remove) {
        if (token == null) {
            return null;
        }
        return remove ? DRAG_SOURCES.remove(token) : DRAG_SOURCES.get(token);
    }

    private static CodeEditorTab resolveSourceTab(String token, boolean remove) {
        if (token == null) {
            return null;
        }
        return remove ? DRAG_SOURCE_TABS.remove(token) : DRAG_SOURCE_TABS.get(token);
    }

    private static void removeMatchingTabNow(TabPane pane, CodeTabPayload payload) {
        if (pane == null || payload == null) {
            return;
        }
        List<Tab> toRemove = new ArrayList<>();
        for (Tab tab : pane.getTabs()) {
            if (tab instanceof CodeEditorTab codeTab
                    && Objects.equals(codeTab.getOpenFile().fullPath(), payload.fullPath())
                    && codeTab.getOpenFile().engine() == payload.engine()) {
                toRemove.add(tab);
            }
        }
        pane.getTabs().removeAll(toRemove);
    }

    private static void trimDragPayloads() {
        // 清理超过 TTL 的过期条目
        long now = System.currentTimeMillis();
        var staleIterator = DRAG_PAYLOADS.entrySet().iterator();
        while (staleIterator.hasNext()) {
            var entry = staleIterator.next();
            if (now - entry.getValue().createdAtMs() > DRAG_PAYLOAD_TTL_MS) {
                String key = entry.getKey();
                staleIterator.remove();
                DRAG_SOURCES.remove(key);
                DRAG_SOURCE_TABS.remove(key);
            }
        }
        // 超过容量上限时移除最早条目
        while (DRAG_PAYLOADS.size() > MAX_DRAG_PAYLOADS) {
            var iterator = DRAG_PAYLOADS.keySet().iterator();
            if (!iterator.hasNext()) {
                return;
            }
            String key = iterator.next();
            cleanupDragToken(key);
        }
    }

    private static void cleanupDragToken(String token) {
        if (token == null) {
            return;
        }
        DRAG_PAYLOADS.remove(token);
        DRAG_SOURCES.remove(token);
        DRAG_SOURCE_TABS.remove(token);
    }

    /** 将拖拽的标签页投放到目标 TabPane 中,完成跨窗口标签迁移 */
    private static boolean dropTabInto(TabPane targetPane, String token, AppConfig config,
                                       VsCodeThemeLoader.ThemeData editorTheme,
                                       boolean clearSplitContext) {
        if (targetPane == null || token == null) {
            return false;
        }
        TabPane sourcePane = resolveSourcePane(token, true);
        CodeEditorTab sourceTab = resolveSourceTab(token, true);
        CodeTabPayload payload = resolvePayload(token, true);
        if (sourcePane == targetPane || (sourceTab != null && sourceTab.getTabPane() == targetPane)) {
            return false;
        }

        CodeEditorTab droppedTab = sourceTab != null
                ? sourceTab
                : payload == null ? null : createTab(payload, config, editorTheme);
        if (droppedTab == null) {
            return false;
        }

        if (sourceTab != null) {
            if (!detachTab(sourceTab, sourcePane, targetPane)) {
                return false;
            }
        } else if (sourcePane != null) {
            removeMatchingTabNow(sourcePane, payload);
        }

        if (clearSplitContext) {
            droppedTab.clearSplitEditorPane();
        }
        targetPane.getTabs().add(droppedTab);
        targetPane.getSelectionModel().select(droppedTab);
        if (isCodeOnlyTarget(targetPane)) {
            configureForCodeOnlyTarget(droppedTab, targetPane, config, editorTheme);
        } else {
            restoreOriginalHandlers(droppedTab);
        }
        enableTabDrag(droppedTab);
        return true;
    }

    private static void markCodeOnlyPane(TabPane pane, SplitEditorPane splitEditorPane) {
        if (pane == null) {
            return;
        }
        pane.getProperties().put(CODE_ONLY_TARGET, true);
        if (splitEditorPane != null) {
            pane.getProperties().put(CODE_ONLY_SPLIT_EDITOR, splitEditorPane);
        }
    }

    private static void configureForCodeOnlyTarget(CodeEditorTab tab, TabPane targetPane,
                                                   AppConfig config,
                                                   VsCodeThemeLoader.ThemeData editorTheme) {
        if (tab == null || targetPane == null || !isCodeOnlyTarget(targetPane)) {
            return;
        }
        saveOriginalHandlers(tab);
        Object sep = targetPane.getProperties().get(CODE_ONLY_SPLIT_EDITOR);
        if (sep instanceof SplitEditorPane splitEditor) {
            tab.setSplitEditorPane(splitEditor);
        }
        installFallbackHandlers(tab, config, editorTheme);
        installCloseCleanup(tab);
    }

    public static boolean isCodeOnlyTarget(TabPane pane) {
        return pane != null && Boolean.TRUE.equals(pane.getProperties().get(CODE_ONLY_TARGET));
    }

    private static void saveOriginalHandlers(CodeEditorTab tab) {
        if (tab == null || Boolean.TRUE.equals(tab.getProperties().get(ORIGINAL_HANDLERS_SAVED))) {
            return;
        }
        tab.getProperties().put(ORIGINAL_HANDLERS_SAVED, true);
        var splitHandler = tab.getOnSplitRequested();
        if (splitHandler != null) {
            tab.getProperties().put(ORIGINAL_SPLIT_HANDLER, splitHandler);
        }
        var engineHandler = tab.getOnSwitchEngine();
        if (engineHandler != null) {
            tab.getProperties().put(ORIGINAL_ENGINE_HANDLER, engineHandler);
        }
    }

    @SuppressWarnings("unchecked")
    private static void restoreOriginalHandlers(CodeEditorTab tab) {
        if (tab == null || !Boolean.TRUE.equals(tab.getProperties().remove(ORIGINAL_HANDLERS_SAVED))) {
            return;
        }
        Object splitHandler = tab.getProperties().remove(ORIGINAL_SPLIT_HANDLER);
        Object engineHandler = tab.getProperties().remove(ORIGINAL_ENGINE_HANDLER);
        tab.setOnSplitRequested(splitHandler instanceof Consumer<?>
                ? (Consumer<CodeEditorTab>) splitHandler : null);
        tab.setOnSwitchEngine(engineHandler instanceof Consumer<?>
                ? (Consumer<DecompilerTypeEnum>) engineHandler : null);
    }

    private static void installCloseCleanup(CodeEditorTab tab) {
        if (tab == null || Boolean.TRUE.equals(tab.getProperties().get(CODE_ONLY_CLOSE_CLEANUP))) {
            return;
        }
        tab.getProperties().put(CODE_ONLY_CLOSE_CLEANUP, true);
        tab.addEventHandler(Tab.CLOSED_EVENT, event -> cancelEngineSwitch(tab));
    }

    private static void cancelEngineSwitch(CodeEditorTab tab) {
        if (tab == null) {
            return;
        }
        Object task = tab.getProperties().remove(ENGINE_SWITCH_TASK);
        if (task instanceof Future<?> future) {
            BackgroundTasks.cancel(future);
        }
        tab.getProperties().remove(ENGINE_SWITCH_REQUEST);
        ACTIVE_ENGINE_REQUESTS.remove(tab);
    }

    private static boolean detachTab(CodeEditorTab tab, TabPane sourcePane, TabPane targetPane) {
        TabPane owner = tab.getTabPane();
        if (owner == targetPane) {
            return false;
        }
        if (owner != null) {
            owner.getTabs().remove(tab);
        } else if (sourcePane != null) {
            sourcePane.getTabs().remove(tab);
        }
        return tab.getTabPane() == null;
    }

    public static CodeEditorTab copyTab(CodeEditorTab sourceTab, AppConfig config,
                                        VsCodeThemeLoader.ThemeData editorTheme) {
        CodeEditorTab copy = createTab(toPayload(sourceTab), config, editorTheme);
        copyRuntimeContext(sourceTab, copy);
        return copy;
    }

    private static void copyRuntimeContext(CodeEditorTab sourceTab, CodeEditorTab copy) {
        if (sourceTab == null || copy == null) {
            return;
        }
        Object ws = sourceTab.getProperties().get("workspace");
        Object node = sourceTab.getProperties().get("fileTreeNode");
        if (ws != null) {
            copy.getProperties().put("workspace", ws);
        }
        if (node != null) {
            copy.getProperties().put("fileTreeNode", node);
        }
        if (Boolean.TRUE.equals(sourceTab.getProperties().get("pinned"))) {
            copy.getProperties().put("pinned", true);
            copy.updatePinnedDisplay(true);
        }
        CodeViewPanel sourcePanel = sourceTab.getCodeViewPanel();
        CodeViewPanel copyPanel = copy.getCodeViewPanel();
        if (sourcePanel == null || copyPanel == null) {
            return;
        }
        CodeViewContext context = sourcePanel.getContextMenuContext();
        CodeActionHandler handler = sourcePanel.getContextMenuHandler();
        if (context != null && handler != null) {
            copyPanel.installContextMenu(context, handler);
            copy.updateVisibleSource(displaySourceFor(copy.getOpenFile(), context));
        }
    }

    private static CodeEditorTab createTab(CodeTabPayload payload, AppConfig config,
                                           VsCodeThemeLoader.ThemeData editorTheme) {
        OpenFile openFile = new OpenFile(payload.className(), payload.fullPath(),
                payload.sourceCode(), payload.engine());
        CodeEditorTab tab = new CodeEditorTab(openFile, editorTheme,
                config.theme().fontFamily(), config.theme().fontSize(),
                config.decompiler().wrapText(), config.decompiler().lineNumbersEnabled(),
                payload.classBytes(), OutlineParser.extractMetadata(payload.sourceCode(), payload.classBytes()), null);
        installFallbackHandlers(tab, config, editorTheme);
        return tab;
    }

    private static void installFallbackHandlers(CodeEditorTab tab, AppConfig config,
                                                VsCodeThemeLoader.ThemeData editorTheme) {
        tab.setOnSwitchEngine(newEngine -> switchEngineInCodeOnlyWindow(
                tab, config, editorTheme, newEngine));
        tab.setOnSplitRequested(sourceTab -> {
            SplitEditorPane sep = sourceTab.getSplitEditorPane();
            if (sep == null || sep.activeCellCount() >= 3) {
                return;
            }
            TabPane targetPane = sep.splitRight(sourceTab);
            if (targetPane == null) {
                var panes = sep.allTabPanes();
                targetPane = panes.get(panes.size() - 1);
            }
            markCodeOnlyPane(targetPane, sep);
            CodeEditorTab copy = copyTab(sourceTab, config, editorTheme);
            copy.setSplitEditorPane(sep);
            targetPane.getTabs().add(copy);
            targetPane.getSelectionModel().select(copy);
            enableTabDrag(copy);
        });
    }

    /** 在纯代码窗口中切换反编译引擎,后台异步反编译并更新显示 */
    private static void switchEngineInCodeOnlyWindow(CodeEditorTab tab, AppConfig config,
                                                     VsCodeThemeLoader.ThemeData editorTheme,
                                                     DecompilerTypeEnum requestedEngine) {
        if (tab == null || requestedEngine == null || tab.getOpenFile() == null) {
            return;
        }
        // 取消该标签上已有的切换任务,避免并发重复反编译
        Object oldTask = tab.getProperties().get(ENGINE_SWITCH_TASK);
        if (oldTask instanceof Future<?> future) {
            BackgroundTasks.cancel(future);
        }

        // 生成唯一请求 ID,用于判断任务过期(用户连续快速切换时忽略旧结果)
        long requestId = ENGINE_SWITCH_IDS.incrementAndGet();
        ACTIVE_ENGINE_REQUESTS.put(tab, new AtomicLong(requestId));
        tab.getProperties().put(ENGINE_SWITCH_REQUEST, requestId);
        OpenFile previous = tab.getOpenFile();

        // FX 线程只采集引用, 归档读取和 DEX 转换放到后台.
        byte[] cached = tab.getClassBytes();
        Object node = tab.getProperties().get("fileTreeNode");
        Workspace workspace = resolveWorkspaceForTab(tab);

        // 立即显示"反编译中"提示,提升用户反馈速度
        tab.setSourceReady(false);
        tab.updateVisibleSource("// " + I18nUtil.getString("task.decompiling")
                + ": " + previous.fullPath() + " [" + requestedEngine.name() + "]");

        Future<?> task = BackgroundTasks.run("CodeOnlySwitchEngine-" + previous.fullPath(), () -> {
            try {
                var dex = ClassSourceService.usesDex(workspace, requestedEngine)
                        ? workspace.dexInput(previous.fullPath()).orElse(null) : null;
                byte[] preResolvedBytes = cached == null && dex == null && node instanceof FileTreeNode file
                        ? file.resolveBytes() : cached;
                var engine = dex != null ? requestedEngine
                        : ClassSourceService.effectiveEngine(preResolvedBytes, requestedEngine);
                var options = DecompilerOptions.forEngine(config, engine);
                DecompilerContext context = DecompilerRunner.contextForWorkspace(workspace, options);
                var outcome = DecompilerRunner.run(
                        previous.fullPath(), preResolvedBytes, engine, context,
                        () -> !Thread.currentThread().isInterrupted()
                                && isEngineSwitchCurrent(tab, requestId), 30, true, false, dex);
                String source = outcome.text();
                // 任务已过期(用户切换到其他引擎),放弃本次结果
                if (!isEngineSwitchCurrent(tab, requestId)) {
                    return;
                }
                // 反编译返回错误输出(超时/进程崩溃),恢复之前源码并弹窗提示
                if (outcome.isFailure()) {
                    log.error("副窗口切换反编译引擎失败: {} -> {}\n{}",
                            previous.fullPath(), engine, source);
                    Platform.runLater(() -> {
                        if (isEngineSwitchCurrent(tab, requestId)) {
                            restorePreviousSource(tab, previous);
                            tab.setSourceReady(true);
                            showDecompileFailed(tab, source);
                        }
                    });
                    return;
                }

                CodeMetadata metadata = source != null && source.length() <= METADATA_SOURCE_THRESHOLD
                        ? OutlineParser.extractMetadata(source, preResolvedBytes)
                        : new CodeMetadata(Map.of());
                OpenFile updated = new OpenFile(previous.className(), previous.fullPath(), source, outcome.engine());
                // 回到 FX 线程更新 UI:替换源码面板内容
                Platform.runLater(() -> {
                    if (!isEngineSwitchCurrent(tab, requestId)) {
                        return;
                    }
                    updateCodeOnlyTab(tab, updated, preResolvedBytes, metadata,
                            engine.equals(outcome.engine()) ? options : Map.of());
                    installFallbackHandlers(tab, config, editorTheme);
                });
            } catch (Exception e) {
                log.error("副窗口切换反编译引擎异常: {} -> {}",
                        previous.fullPath(), requestedEngine, e);
                Platform.runLater(() -> {
                    if (isEngineSwitchCurrent(tab, requestId)) {
                        restorePreviousSource(tab, previous);
                        tab.setSourceReady(true);
                        showDecompileFailed(tab, e.getMessage());
                    }
                });
            }
        });
        tab.getProperties().put(ENGINE_SWITCH_TASK, task);
    }

    private static boolean isEngineSwitchCurrent(CodeEditorTab tab, long requestId) {
        AtomicLong current = ACTIVE_ENGINE_REQUESTS.get(tab);
        return current != null && current.get() == requestId;
    }

    /** 在 FX 线程解析标签页的工作区(避免跨线程访问 tab.getProperties()) */
    private static Workspace resolveWorkspaceForTab(CodeEditorTab tab) {
        Object workspace = tab.getProperties().get("workspace");
        return workspace instanceof Workspace ws ? ws : null;
    }

    private static void updateCodeOnlyTab(CodeEditorTab tab, OpenFile openFile, byte[] bytes,
                                          CodeMetadata metadata, Map<String, String> options) {
        CodeViewPanel panel = tab.getCodeViewPanel();
        CodeViewContext previousContext = panel == null ? null : panel.getContextMenuContext();
        CodeActionHandler handler = panel == null ? null : panel.getContextMenuHandler();
        tab.updateDecompiledContent(openFile, metadata, null);

        CodeViewContext context = buildUpdatedContext(tab, previousContext,
                openFile, bytes, metadata, options);
        if (context != null && handler != null) {
            tab.getCodeViewPanel().installContextMenu(context, handler);
            tab.updateVisibleSource(displaySourceFor(openFile, context));
        }
        tab.setSourceReady(true);
        tab.getProperties().remove(ENGINE_SWITCH_TASK);
        TabPane pane = tab.getTabPane();
        if (pane != null) {
            pane.getSelectionModel().select(tab);
        }
    }

    private static CodeViewContext buildUpdatedContext(CodeEditorTab tab,
                                                       CodeViewContext previousContext,
                                                       OpenFile openFile, byte[] bytes,
                                                       CodeMetadata metadata,
                                                       Map<String, String> options) {
        Workspace workspace = previousContext != null
                ? previousContext.workspace() : resolveWorkspaceForTab(tab);
        FileTreeNode node = previousContext != null ? previousContext.node() : null;
        if (node == null) {
            Object nodeProperty = tab.getProperties().get("fileTreeNode");
            if (nodeProperty instanceof FileTreeNode fileTreeNode) {
                node = fileTreeNode;
            }
        }
        WorkspaceIndex index = workspace != null && workspace.isIndexReady()
                ? workspace.getIndex()
                : previousContext != null ? previousContext.workspaceIndex() : WorkspaceIndex.EMPTY;
        String workspaceHash = previousContext != null
                ? previousContext.workspaceHash()
                : CommentScope.workspaceHash(workspace);
        String optionsHash = DecompilerOptions.hash(options);
        return new CodeViewContext(workspace, node, openFile, bytes, metadata, index,
                workspaceHash, CommentExportDecorator.sourceHash(openFile.sourceCode()), optionsHash);
    }

    private static void restorePreviousSource(CodeEditorTab tab, OpenFile previous) {
        CodeViewPanel panel = tab == null ? null : tab.getCodeViewPanel();
        CodeViewContext context = panel == null ? null : panel.getContextMenuContext();
        tab.updateVisibleSource(displaySourceFor(previous, context));
        tab.getProperties().remove(ENGINE_SWITCH_TASK);
    }

    private static String displaySourceFor(OpenFile openFile, CodeViewContext context) {
        if (openFile == null) {
            return "";
        }
        if (context == null) {
            return openFile.sourceCode();
        }
        return CommentExportDecorator.applyForClass(openFile.sourceCode(), openFile.fullPath(),
                new CommentScope(context.workspaceHash(), context.optionsHash()));
    }

    private static void showDecompileFailed(CodeEditorTab tab, String message) {
        javafx.stage.Window owner = tab.getTabPane() == null
                || tab.getTabPane().getScene() == null
                ? null : tab.getTabPane().getScene().getWindow();
        DialogHelper.showError(owner, I18nUtil.getString("dialog.error.title"),
                I18nUtil.getString("dialog.decompile.failed", firstLine(message)));
    }

    private static String firstLine(String message) {
        if (message == null || message.isBlank()) {
            return "unknown";
        }
        String normalized = message.replace("\r\n", "\n").replace('\r', '\n');
        int idx = normalized.indexOf('\n');
        return idx >= 0 ? normalized.substring(0, idx) : normalized;
    }

    private static CodeTabPayload toPayload(CodeEditorTab tab) {
        OpenFile openFile = tab.getOpenFile();
        return new CodeTabPayload(openFile.className(), openFile.fullPath(),
                openFile.sourceCode(), openFile.engine(), tab.getClassBytes());
    }

    /** 向窗口中添加一个代码标签页并选中它 */
    public void addTab(CodeEditorTab tab) {
        tab.setSplitEditorPane(splitEditorPane);
        tabPane.getTabs().add(tab);
        configureForCodeOnlyTarget(tab, tabPane, config, editorTheme);
        enableTabDrag(tab);
        tabPane.getSelectionModel().select(tab);
        updateTitle();
    }

    private void show() {
        tabPane.setTabClosingPolicy(TabPane.TabClosingPolicy.ALL_TABS);

        tabPane.getSelectionModel().selectedItemProperty()
                .addListener((obs, oldTab, newTab) -> updateTitle());

        BorderPane root = new BorderPane(splitEditorPane);
        root.getStyleClass().add("app-root");

        Scene scene = new Scene(root, stage.getWidth(), stage.getHeight());
        scene.setFill(Color.web("#1e1e1e"));
        scene.getStylesheets().add(AppTheme.darkStylesheet());

        updateTitle();
        stage.setScene(scene);
        stage.getProperties().put(CodeOnlyWindow.class, this);
        stage.setOnHidden(event -> {
            histories.clear();
            for (var pane : splitEditorPane.allTabPanes()) {
                releaseTabs(pane, null);
            }
            stage.getProperties().remove(CodeOnlyWindow.class);
        });
        stage.show();
        DefaultWindowTheme.applyWindowDarkMode(stage);
    }

    /** 在发送点击事件的窗口内查找编辑区, 不依赖主窗口当前标签. */
    public static CodeOnlyWindow of(Node source) {
        if (source == null || source.getScene() == null || source.getScene().getWindow() == null) {
            return null;
        }
        return (CodeOnlyWindow) source.getScene().getWindow().getProperties().get(CodeOnlyWindow.class);
    }

    /** 返回事件源所在的分屏. */
    public TabPane paneFor(Node source) {
        for (TabPane pane : splitEditorPane.allTabPanes()) {
            if (pane.getSelectionModel().getSelectedItem() instanceof CodeEditorTab editor
                    && editor.getCodeArea() == source) {
                return pane;
            }
        }
        return null;
    }

    /** 窗口拥有历史, 关闭时无需全局注册表参与回收. */
    public NavigationService history(Workspace workspace) {
        return histories.computeIfAbsent(workspace, ignored -> new NavigationService());
    }

    /** 主工作区关闭时移除关联副本, 不影响同窗中其它工作区的标签. */
    public static void releaseWorkspace(Workspace workspace) {
        for (var stage : List.copyOf(javafx.stage.Window.getWindows())) {
            if (stage.getProperties().get(CodeOnlyWindow.class) instanceof CodeOnlyWindow window) {
                window.histories.remove(workspace);
                for (var pane : window.splitEditorPane.allTabPanes()) {
                    releaseTabs(pane, workspace);
                }
                if (window.splitEditorPane.allTabPanes().stream().allMatch(p -> p.getTabs().isEmpty())) {
                    stage.hide();
                }
            }
        }
    }

    /** 程序移除 Tab 不会触发 CLOSED_EVENT, 因此显式取消任务并释放高亮和查找监听器. */
    public static void releaseTabs(TabPane pane, Workspace workspace) {
        for (var tab : List.copyOf(pane.getTabs())) {
            if (workspace != null && tab.getProperties().get("workspace") != workspace) {
                continue;
            }
            pane.getTabs().remove(tab);
            javafx.event.Event.fireEvent(tab, new javafx.event.Event(Tab.CLOSED_EVENT));
            if (tab instanceof CodeEditorTab editor) {
                cancelEngineSwitch(editor);
            }
        }
    }

    private void updateTitle() {
        Tab selected = tabPane.getSelectionModel().getSelectedItem();
        if (selected instanceof CodeEditorTab codeTab) {
            stage.setTitle("Soka - " + codeTab.getDisplayTitle());
        } else {
            stage.setTitle(selected == null ? "Soka" : "Soka - " + selected.getText());
        }
    }

    // ==================== 应用图标 ====================

    /** 带时间戳的拖拽负载包装 */
    private record TimestampedPayload(CodeTabPayload payload, long createdAtMs) {
    }

    public record CodeTabPayload(
            String className,
            String fullPath,
            String sourceCode,
            com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum engine,
            byte[] classBytes
    ) implements java.io.Serializable {
    }

    private static final class DragCleanupHandler
            implements javafx.event.EventHandler<DragEvent> {

        private final Node source;

        private final String token;

        private DragCleanupHandler(Node source, String token) {
            this.source = source;
            this.token = token;
        }

        @Override
        public void handle(DragEvent event) {
            cleanupDragToken(token);
            source.removeEventHandler(DragEvent.DRAG_DONE, this);
        }
    }
}
