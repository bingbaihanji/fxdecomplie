package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.config.AppConfig;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.decompiler.DecompilerFactory;
import com.bingbaihanji.soka.model.workspace.CodeMetadata;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.OpenFile;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.service.task.BackgroundTasks;
import com.bingbaihanji.soka.service.decompile.DecompilerRunner;
import com.bingbaihanji.soka.service.archive.WorkspaceByteReader;
import com.bingbaihanji.soka.service.cache.SourceSnapshotCache;
import com.bingbaihanji.soka.service.decompile.ClassSourceService;
import com.bingbaihanji.soka.service.cache.DecompileCacheService;
import com.bingbaihanji.soka.ui.DialogHelper;
import com.bingbaihanji.soka.ui.workspace.WorkspaceTabManager;
import com.bingbaihanji.soka.ui.theme.VsCodeThemeLoader;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.application.Platform;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 负责 class 文件的反编译和代码标签页的创建/刷新
 *
 * @author bingbaihanji
 * @date 2026-06-17
 */
public final class ClassTabOpener {

    private static final Logger log = LoggerFactory.getLogger(ClassTabOpener.class);

    /** class 打开属于交互任务,使用专用虚拟线程,避免被索引/搜索任务队列拖慢 */
    private static final ExecutorService OPEN_EXECUTOR = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("class-open-", 0).factory());

    /** 限制并发反编译操作数量,防止虚拟线程无限制创建 */
    private static final Semaphore OPEN_SEMAPHORE = new Semaphore(4);

    /** 应用配置 */
    private final AppConfig config;

    /** 状态栏引用 */
    private final StatusBar statusBar;

    /** 资源文件(Hex/图片/文本)标签页打开器 */
    private final ResourceTabOpener resourceTabOpener;
    // 类编辑器和 XML 共用同一套资源导航.
    private final ResourceNavigation resourceNavigation = new ResourceNavigation(this);

    /** 代码标签页 UI 构建工厂 */
    private final ClassTabViewFactory viewFactory;

    /** 反编译及展示数据组装流程 */
    private final ClassDecompilePipeline decompilePipeline;

    /** 主导航(打开新类)请求序号,用于丢弃快速切换产生的过期结果 */
    private final AtomicLong decompileGeneration = new AtomicLong();

    /** 引擎切换/刷新请求序号,独立于主导航,避免切换引擎时误取消其他标签页的反编译 */
    private final AtomicLong refreshGeneration = new AtomicLong();

    /** 编辑器主题数据 */
    private volatile VsCodeThemeLoader.ThemeData editorTheme;

    /** 当前运行的反编译任务,用于在切换时取消 */
    private volatile Future<?> currentDecompileTask;

    /** 当前由主导航创建的占位标签,用于任务取消时清理 */
    private volatile Tab currentLoadingTab;

    /** 当前已显示但源码仍在反编译中的代码标签,用于快速切换时清理 */
    private volatile CodeEditorTab currentPendingTab;

    /** 代码操作回调,用于安装右键菜单 */
    private volatile CodeActionHandler codeActionHandler;

    /** 标签页就绪回调(工具栏刷新等) */
    private volatile Runnable onTabReady;

    /** 项目级重命名状态变化回调,用于刷新文件树等派生 UI */
    private volatile Consumer<Workspace> onRenameStateChanged;

    public ClassTabOpener(AppConfig config, VsCodeThemeLoader.ThemeData editorTheme, StatusBar statusBar,
                          DecompileCacheService codeCache, SourceSnapshotCache sourceSnapshots) {
        this.config = config;
        this.editorTheme = editorTheme;
        this.statusBar = statusBar;
        this.resourceTabOpener = new ResourceTabOpener(config, statusBar, this::showAlert, resourceNavigation,
                (node, workspace, pane) -> openClassTab(node, workspace, pane, config.decompiler().defaultEngine(),
                        config.decompiler().lineNumbersEnabled()));
        this.viewFactory = new ClassTabViewFactory(this);
        this.decompilePipeline = new ClassDecompilePipeline(
                new ClassSourceService(config, codeCache), sourceSnapshots,
                this::notifyRenameStateChanged);
    }

    /** 提取简短类名(去 .class 后缀) */
    static String className(FileTreeNode node) {
        String name = node.getName();
        return name.endsWith(".class") ? name.substring(0, name.length() - 6) : name;
    }

    /**
     * 判断异常是否由线程中断引起(用户导航取消任务,不应弹窗)
     * 递归检查异常链中每一层,最终兜底检查当前线程中断标志
     */
    private static boolean isInterruptRelated(Exception ex) {
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof InterruptedException) {
                return true;
            }
            if (cause instanceof CancellationException) {
                return true;
            }
            cause = cause.getCause();
        }
        return Thread.currentThread().isInterrupted();
    }

    static boolean isTabOpen(TabPane codeTabPane, Tab tab) {
        return codeTabPane != null && tab != null && codeTabPane.getTabs().contains(tab);
    }

    private static Future<?> runOpenTask(String name, Runnable task) {
        return OPEN_EXECUTOR.submit(() -> {
            try {
                OPEN_SEMAPHORE.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                Thread.currentThread().setName(name);
                Thread.interrupted();
                task.run();
            } finally {
                OPEN_SEMAPHORE.release();
            }
        });
    }

    private static CodeMetadata emptyMetadata() {
        return new CodeMetadata(Map.of());
    }

    private static String pendingSource(FileTreeNode node, DecompilerTypeEnum engine) {
        return I18nUtil.getString("tab.decompiling.source",
                node.getFullPath(), engine == null ? "" : engine.name());
    }

    private static String failedSource(FileTreeNode node, Exception ex) {
        return I18nUtil.getString("tab.decompile.failed.source", node.getFullPath(), errorReason(ex));
    }

    static String errorReason(Throwable ex) {
        if (ex == null) {
            return "未知错误";
        }
        String message = ex.getMessage();
        if (message != null && !message.isBlank()) {
            return message;
        }
        return ex.getClass().getSimpleName();
    }

    /** 优雅关闭反编译器执行器,最多等待 2 秒 */
    public static void shutdown() {
        OPEN_EXECUTOR.shutdownNow();
        DecompilerRunner.shutdown();
    }

    /** 解析错误弹窗的父窗口:优先焦点窗口,其次第一个可见窗口 */
    private static javafx.stage.Window resolveOwnerWindow() {
        // 尝试从焦点节点反查所属窗口
        javafx.scene.Scene scene = javafx.stage.Window.getWindows().stream()
                .filter(w -> w instanceof javafx.stage.Stage s && s.isShowing())
                .findFirst()
                .map(w -> ((javafx.stage.Stage) w).getScene())
                .orElse(null);
        if (scene != null) {
            javafx.scene.Node focused = scene.getFocusOwner();
            if (focused != null) {
                javafx.stage.Window owner = focused.getScene().getWindow();
                if (owner != null && owner.isShowing()) {
                    return owner;
                }
            }
            return scene.getWindow();
        }
        // 最终回退:取第一个可见窗口
        return javafx.stage.Window.getWindows().stream()
                .filter(javafx.stage.Window::isShowing)
                .findFirst().orElse(null);
    }

    /** 供内部视图工厂读取的配置(包级可见) */
    AppConfig config() {
        return config;
    }

    /** 供内部视图工厂读取的状态栏(包级可见) */
    StatusBar statusBar() {
        return statusBar;
    }

    /** 供内部视图工厂读取的当前编辑主题(包级可见) */
    VsCodeThemeLoader.ThemeData editorTheme() {
        return editorTheme;
    }

    /** 供内部视图工厂读取的代码操作回调(包级可见) */
    CodeActionHandler codeActionHandler() {
        return codeActionHandler;
    }

    /** 供内部视图工厂读取的标签页就绪回调(包级可见) */
    Runnable onTabReady() {
        return onTabReady;
    }

    /** 更新编辑器主题,后续新打开的标签页将使用新主题 */
    public void setEditorTheme(VsCodeThemeLoader.ThemeData newTheme) {
        this.editorTheme = newTheme;
    }

    /** 设置代码操作回调,用于自动安装右键菜单 */
    public void setCodeActionHandler(CodeActionHandler handler) {
        this.codeActionHandler = handler;
    }

    /** 设置标签页就绪回调(工具栏刷新等) */
    public void setOnTabReady(Runnable callback) {
        this.onTabReady = callback;
    }

    public void setOnRenameStateChanged(Consumer<Workspace> callback) {
        this.onRenameStateChanged = callback;
    }

    private static final Object SOURCE_CALLBACK = new Object();

    /** 现有标签立即定位, 加载中标签只保留最后一次定位请求. */
    public void openClassAt(FileTreeNode node, Workspace workspace, TabPane pane, DecompilerTypeEnum engine,
                            boolean lineNumbers, Consumer<CodeEditorTab> callback) {
        // 独立窗口请求不取消主窗口或其它窗口的在途反编译.
        openClassTab(node, workspace, pane, engine, lineNumbers, !CodeOnlyWindow.isCodeOnlyTarget(pane), true);
        Tab tab = pane.getSelectionModel().getSelectedItem();
        if (tab instanceof CodeEditorTab editor && editor.isSourceReady()) {
            callback.accept(editor);
        } else if (tab != null) {
            tab.getProperties().put(SOURCE_CALLBACK, callback);
        }
    }

    /** 处理占位页与待反编译页两个阶段注册的请求. */
    @SuppressWarnings("unchecked")
    private static void sourceReady(Tab loading, CodeEditorTab editor) {
        Object early = loading.getProperties().remove(SOURCE_CALLBACK);
        Object latest = editor.getProperties().remove(SOURCE_CALLBACK);
        var callback = (Consumer<CodeEditorTab>) (latest == null ? early : latest);
        if (callback != null) {
            callback.accept(editor);
        }
    }

    /**
     * 打开 class 文件的代码标签页如果已打开则切换到已有标签页
     *
     * @param node               文件树节点
     * @param workspace          工作区
     * @param codeTabPane        代码标签页面板
     * @param engine             反编译引擎
     * @param lineNumbersEnabled 是否显示行号
     */
    public void openClassTab(FileTreeNode node, Workspace workspace, TabPane codeTabPane,
                             DecompilerTypeEnum engine, boolean lineNumbersEnabled) {
        openClassTab(node, workspace, codeTabPane, engine, lineNumbersEnabled, true, true);
    }

    /**
     * 在指定 TabPane 中打开类标签,不替换不同引擎的现有标签(用于分屏场景)
     *
     * @param node              类文件节点
     * @param workspace         工作区
     * @param targetPane        目标 TabPane(分屏中的某个 cell)
     * @param engine            反编译引擎
     * @param lineNumbersEnabled 是否显示行号
     */
    public void openClassTabIn(TabPane targetPane, FileTreeNode node, Workspace workspace,
                               DecompilerTypeEnum engine, boolean lineNumbersEnabled) {
        openClassTab(node, workspace, targetPane, engine, lineNumbersEnabled, true, false);
    }

    public void openClassTab(FileTreeNode node, Workspace workspace, TabPane codeTabPane,
                             DecompilerTypeEnum engine, boolean lineNumbersEnabled,
                             boolean cancelPrevious, boolean replaceDifferentEngine) {
        Tab existingTab = findOrRemoveOpenClassTab(codeTabPane, workspace, node, engine, replaceDifferentEngine);
        if (existingTab != null) {
            codeTabPane.getSelectionModel().select(existingTab);
            if (onTabReady != null) {
                onTabReady.run();
            }
            return;
        }

        statusBar.setFilePath(I18nUtil.getString("status.decompiling", node.getFullPath()));
        statusBar.setTask(I18nUtil.getString("task.decompiling"));

        long requestId = cancelPrevious ? decompileGeneration.incrementAndGet() : -1L;
        if (cancelPrevious) {
            BackgroundTasks.cancel(currentDecompileTask);
            viewFactory.removeLoadingTab(codeTabPane, currentLoadingTab);
            viewFactory.removePendingTab(codeTabPane, currentPendingTab);
        }

        Tab loadingTab = viewFactory.createLoadingTab(node, engine);
        loadingTab.setUserData(node.getFullPath());
        loadingTab.getProperties().put("workspace", workspace);
        AtomicReference<Future<?>> taskRef = new AtomicReference<>();
        // 必须在添加到 TabPane 之前注册 onClosed,避免用户快速关闭时
        // 触发无 handler 的关闭事件导致后台任务泄漏
        loadingTab.setOnClosed(e -> {
            Future<?> f = taskRef.get();
            if (f != null) {
                BackgroundTasks.cancel(f);
            }
            clearCurrentLoadingTab(loadingTab);
        });
        codeTabPane.getTabs().add(loadingTab);
        codeTabPane.getSelectionModel().select(loadingTab);
        if (cancelPrevious) {
            currentLoadingTab = loadingTab;
        }

        Future<?> task = runOpenTask("Decompile-" + node.getName(), () -> {
            AtomicReference<CodeEditorTab> pendingTabRef = new AtomicReference<>();
            try {
                if (!isRequestCurrent(requestId, cancelPrevious)) {
                    return;
                }
                boolean nativeDex = ClassSourceService.usesDex(workspace, engine);
                byte[] bytes;
                try {
                    bytes = nativeDex ? node.getCachedBytes() : readClassBytes(node, workspace);
                } catch (IOException e) {
                    if (!workspace.kind().isAndroid() || workspace.isClosed() || isInterruptRelated(e)) {
                        throw e;
                    }
                    // class 转换失败不应阻断原始 DEX 的查看. 保留错误页并直接打开 Smali.
                    OpenFile failed = new OpenFile(className(node), node.getFullPath(), failedSource(node, e),
                            DecompilerFactory.resolveAvailable(engine));
                    CodeEditorTab tab = viewFactory.createPendingCodeTab(codeTabPane, loadingTab, node, workspace,
                            failed, lineNumbersEnabled, null, emptyMetadata(), null, taskRef, requestId, cancelPrevious);
                    if (tab != null) {
                        Platform.runLater(() -> {
                            if (!isRequestCurrent(requestId, cancelPrevious) || !isTabOpen(codeTabPane, tab)) {
                                viewFactory.removePendingTab(codeTabPane, tab);
                                return;
                            }
                            tab.setOnClosed(null);
                            tab.setSourceReady(true);
                            tab.getCodeViewPanel().getDeck().setSelected(CodeContentDeck.TAB_SMALI);
                            statusBar.clearTask();
                            sourceReady(loadingTab, tab);
                        });
                    }
                    return;
                }
                if (!isRequestCurrent(requestId, cancelPrevious)) {
                    return;
                }
                if (!nativeDex && bytes == null) {
                    Platform.runLater(() -> {
                        if (!isRequestCurrent(requestId, cancelPrevious)) {
                            viewFactory.removeLoadingTab(codeTabPane, loadingTab);
                            return;
                        }
                        if (!isTabOpen(codeTabPane, loadingTab)) {
                            clearTaskIfCurrent(loadingTab);
                            return;
                        }
                        boolean clearTask = shouldClearTaskFor(loadingTab);
                        viewFactory.removeLoadingTab(codeTabPane, loadingTab);
                        showAlert(I18nUtil.getString("dialog.error.title"),
                                I18nUtil.getString("dialog.read.unable", node.getFullPath()));
                        if (clearTask) {
                            statusBar.clearTask();
                        }
                    });
                    return;
                }

                String fullPath = node.getFullPath();
                String internalName = ClassDecompilePipeline.internalNameOf(fullPath);
                DecompilerTypeEnum effectiveEngine = nativeDex ? engine : ClassSourceService.effectiveEngine(bytes, engine);
                CodeMetadata emptyMetadata = emptyMetadata();
                Consumer<CodeMetadata.Reference> pendingNavigate = createNavigationHandler(
                        workspace, codeTabPane, effectiveEngine, lineNumbersEnabled);
                OpenFile pendingOpenFile = new OpenFile(className(node), node.getFullPath(),
                        pendingSource(node, effectiveEngine), effectiveEngine);

                CodeEditorTab pendingTab = viewFactory.createPendingCodeTab(codeTabPane, loadingTab,
                        node, workspace, pendingOpenFile, lineNumbersEnabled,
                        bytes, emptyMetadata, pendingNavigate, taskRef,
                        requestId, cancelPrevious);
                pendingTabRef.set(pendingTab);
                if (pendingTab == null || !isRequestCurrent(requestId, cancelPrevious)) {
                    return;
                }
                if (cancelPrevious) {
                    currentPendingTab = pendingTab;
                }

                ClassDecompilePipeline.RenameBaseline renameBaseline =
                        decompilePipeline.captureRenameBaseline(workspace);
                ClassDecompilePipeline.DecompileResult result = decompilePipeline.decompile(
                        fullPath, effectiveEngine, bytes, workspace, false,
                        () -> isRequestCurrent(requestId, cancelPrevious));
                if (!isRequestCurrent(requestId, cancelPrevious)) {
                    return;
                }
                ClassDecompilePipeline.AssembledSource assembled = decompilePipeline.assemble(
                        result, bytes, fullPath, internalName, workspace, renameBaseline);
                DecompilerTypeEnum usedEngine = assembled.usedEngine();
                Consumer<CodeMetadata.Reference> completedNavigate = createNavigationHandler(
                        workspace, codeTabPane, usedEngine, lineNumbersEnabled);
                CodeMetadata metadata = assembled.metadata();
                OpenFile openFile = assembled.openFile();

                Platform.runLater(() -> {
                    if (!isRequestCurrent(requestId, cancelPrevious)) {
                        viewFactory.removePendingTab(codeTabPane, pendingTab);
                        return;
                    }
                    if (!isTabOpen(codeTabPane, pendingTab)) {
                        clearTaskIfCurrent(pendingTab);
                        return;
                    }
                    pendingTab.setOnClosed(null);
                    pendingTab.updateDecompiledContent(openFile, metadata, completedNavigate);
                    if (nativeDex && DecompilerTypeEnum.BDEC.equals(engine) && result.failure()) {
                        pendingTab.getCodeViewPanel().getDeck().setSelected(CodeContentDeck.TAB_SMALI);
                    }
                    pendingTab.setSourceReady(true);
                    if (onTabReady != null) {
                        onTabReady.run();
                    }
                    statusBar.setFilePath(
                            WorkspaceTabManager.formatClassPath(node.getFullPath()));
                    statusBar.setEncoding("UTF-8");
                    statusBar.setEngine(result.engineLabel(workspace));
                    statusBar.clearTask();
                    viewFactory.bindCaretPosition(pendingTab);
                    viewFactory.installContextMenu(pendingTab, node, workspace, openFile, bytes, metadata);
                    clearCurrentPendingTab(pendingTab);
                    sourceReady(loadingTab, pendingTab);
                });
            } catch (Exception ex) {
                // 用户导航到其他类时任务被取消,中断异常是预期行为,不弹窗
                if (isInterruptRelated(ex)) {
                    Thread.interrupted();
                    Platform.runLater(() -> {
                        viewFactory.removePendingTab(codeTabPane, pendingTabRef.get());
                        viewFactory.removeLoadingTab(codeTabPane, loadingTab);
                        if (shouldClearTaskFor(loadingTab)) {
                            statusBar.clearTask();
                        }
                    });
                    return;
                }
                log.error("打开 class 失败: {}", node.getFullPath(), ex);
                Platform.runLater(() -> {
                    if (!isRequestCurrent(requestId, cancelPrevious)) {
                        viewFactory.removePendingTab(codeTabPane, pendingTabRef.get());
                        viewFactory.removeLoadingTab(codeTabPane, loadingTab);
                        return;
                    }
                    CodeEditorTab pendingTab = pendingTabRef.get();
                    if (pendingTab != null && isTabOpen(codeTabPane, pendingTab)) {
                        OpenFile failedFile = new OpenFile(className(node), node.getFullPath(),
                                failedSource(node, ex), DecompilerFactory.resolveAvailable(engine));
                        pendingTab.setOnClosed(null);
                        pendingTab.updateDecompiledContent(failedFile, emptyMetadata(), null);
                        pendingTab.setSourceReady(true);
                        viewFactory.bindCaretPosition(pendingTab);
                        viewFactory.installContextMenu(pendingTab, node, workspace, failedFile,
                                pendingTab.getClassBytes(), emptyMetadata());
                        clearCurrentPendingTab(pendingTab);
                        statusBar.clearTask();
                        return;
                    }
                    if (!isTabOpen(codeTabPane, loadingTab)) {
                        clearTaskIfCurrent(loadingTab);
                        return;
                    }
                    boolean clearTask = shouldClearTaskFor(loadingTab);
                    viewFactory.removeLoadingTab(codeTabPane, loadingTab);
                    showAlert(I18nUtil.getString("dialog.error.title"),
                            I18nUtil.getString("dialog.decompile.failed", errorReason(ex)));
                    if (clearTask) {
                        statusBar.clearTask();
                    }
                });
            }
        });
        taskRef.set(task);
        if (cancelPrevious) {
            currentDecompileTask = task;
        }
    }

    /**
     * 用新引擎重新反编译当前标签页(同位置替换)
     *
     * @param workspace          工作区
     * @param codeTabPane        代码标签页面板
     * @param currentTab         当前选中的标签页
     * @param engine             反编译引擎
     * @param lineNumbersEnabled 是否显示行号
     */
    public void refreshCurrentClassTab(Workspace workspace, TabPane codeTabPane, CodeEditorTab currentTab,
                                       DecompilerTypeEnum engine, boolean lineNumbersEnabled) {
        refreshCurrentClassTab(workspace, codeTabPane, currentTab, engine, lineNumbersEnabled, true);
    }

    public void refreshCurrentClassTab(Workspace workspace, TabPane codeTabPane, CodeEditorTab currentTab,
                                       DecompilerTypeEnum engine, boolean lineNumbersEnabled,
                                       boolean bypassCache) {
        refreshCurrentClassTab(workspace, codeTabPane, currentTab, engine, lineNumbersEnabled,
                bypassCache, true);
    }

    public void refreshCurrentClassTab(Workspace workspace, TabPane codeTabPane, CodeEditorTab currentTab,
                                       DecompilerTypeEnum engine, boolean lineNumbersEnabled,
                                       boolean bypassCache, boolean cancelPrevious) {
        String fullPath = currentTab.getOpenFile().fullPath();
        FileTreeNode node = workspace.findNodeByPath(fullPath);
        if (node == null) {
            statusBar.setFilePath(I18nUtil.getString("status.locateFailed", fullPath));
            return;
        }

        int tabIndex = codeTabPane.getTabs().indexOf(currentTab);
        DecompilerTypeEnum safeEngine = DecompilerFactory.resolveAvailable(engine);
        statusBar.setFilePath(I18nUtil.getString(
                "status.redecompiling", safeEngine.name(), fullPath));
        statusBar.setTask(I18nUtil.getString("task.decompiling"));

        long requestId = cancelPrevious ? refreshGeneration.incrementAndGet() : refreshGeneration.get();
        if (cancelPrevious) {
            BackgroundTasks.cancel(currentDecompileTask);
        }
        Future<?> task = runOpenTask("Redecompile-" + node.getName(), () -> {
            try {
                if (!isRequestCurrent(requestId, refreshGeneration, true)) {
                    return;
                }
                boolean nativeDex = ClassSourceService.usesDex(workspace, engine);
                byte[] bytes = nativeDex ? node.getCachedBytes() : readClassBytes(node, workspace);
                if (!isRequestCurrent(requestId, refreshGeneration, true)) {
                    return;
                }
                if (!nativeDex && bytes == null) {
                    Platform.runLater(() -> showAlert(I18nUtil.getString("dialog.error.title"),
                            I18nUtil.getString("dialog.read.unable", fullPath)));
                    Platform.runLater(statusBar::clearTask);
                    return;
                }

                String internalName = ClassDecompilePipeline.internalNameOf(fullPath);
                ClassDecompilePipeline.RenameBaseline renameBaseline =
                        decompilePipeline.captureRenameBaseline(workspace);
                ClassDecompilePipeline.DecompileResult result = decompilePipeline.decompile(
                        fullPath, engine, bytes, workspace, bypassCache,
                        () -> isRequestCurrent(requestId, refreshGeneration, true));
                if (!isRequestCurrent(requestId, refreshGeneration, true)) {
                    return;
                }
                ClassDecompilePipeline.AssembledSource assembled = decompilePipeline.assemble(
                        result, bytes, fullPath, internalName, workspace, renameBaseline);
                CodeMetadata metadata = assembled.metadata();
                DecompilerTypeEnum usedEngine = assembled.usedEngine();
                OpenFile openFile = assembled.openFile();

                Platform.runLater(() -> {
                    if (!isRequestCurrent(requestId, refreshGeneration, true)) {
                        return;
                    }
                    Consumer<CodeMetadata.Reference> onNavigate = createNavigationHandler(
                            workspace, codeTabPane, usedEngine, lineNumbersEnabled);
                    CodeEditorTab replacement = viewFactory.createCodeEditorTab(openFile, lineNumbersEnabled, bytes,
                            metadata, onNavigate);
                    replacement.setWorkspaceContext(workspace, node);
                    if (tabIndex < 0 || tabIndex >= codeTabPane.getTabs().size()
                            || codeTabPane.getTabs().get(tabIndex) != currentTab) {
                        statusBar.clearTask();
                        return;
                    }
                    if (nativeDex && DecompilerTypeEnum.BDEC.equals(engine) && result.failure()) {
                        replacement.getCodeViewPanel().getDeck().setSelected(CodeContentDeck.TAB_SMALI);
                    }
                    codeTabPane.getTabs().set(tabIndex, replacement);
                    codeTabPane.getSelectionModel().select(replacement);
                    viewFactory.bindCaretPosition(replacement);
                    viewFactory.installContextMenu(replacement, node, workspace, openFile, bytes, metadata);
                    statusBar.setFilePath(
                            WorkspaceTabManager.formatClassPath(fullPath));
                    statusBar.setEncoding("UTF-8");
                    statusBar.setEngine(result.engineLabel(workspace));
                    statusBar.clearTask();
                });
            } catch (Exception ex) {
                // 用户导航到其他类时任务被取消,中断异常是预期行为,不弹窗
                if (isInterruptRelated(ex)) {
                    Thread.interrupted();
                    return;
                }
                log.error("重新反编译 class 失败: {}", fullPath, ex);
                Platform.runLater(() -> showAlert(I18nUtil.getString("dialog.error.title"),
                        I18nUtil.getString("dialog.decompile.failed", errorReason(ex))));
                Platform.runLater(statusBar::clearTask);
            }
        });
        if (cancelPrevious) {
            currentDecompileTask = task;
        }
    }

    /** 取消当前运行的反编译任务(同时使主导航和刷新请求失效) */
    public void cancelCurrentTask() {
        decompileGeneration.incrementAndGet();
        refreshGeneration.incrementAndGet();
        BackgroundTasks.cancel(currentDecompileTask);
    }

    /** 以 Hex 视图打开任意文件(右键菜单入口,始终新建标签页) */
    public void openFileInHexView(FileTreeNode node, Workspace workspace, TabPane codeTabPane) {
        resourceTabOpener.openFileInHexView(node, workspace, codeTabPane);
    }

    /** 打开文本文件标签页(XML/JSON/YML/properties/.java 等) */
    public void openTextFileTab(FileTreeNode node, Workspace workspace, TabPane codeTabPane) {
        if ("resources.arsc".equals(node.getFullPath())
                && com.bingbaihanji.soka.service.android.AndroidResourceService.available(workspace)) {
            resourceNavigation.show(codeTabPane, workspace, "", false);
            return;
        }
        resourceTabOpener.openTextFileTab(node, workspace, codeTabPane);
    }

    // 资源引用按解码后的显示行定位.
    void openResourceAt(FileTreeNode node, Workspace workspace, TabPane pane, int line) {
        resourceTabOpener.openTextFileAt(node, workspace, pane, line);
    }

    /** 从事件来源而非当前主窗口确定目标分屏. */
    public void showResources(javafx.scene.Node source, Workspace workspace, String token, boolean usages) {
        for (var node = source; node != null; node = node.getParent()) {
            if (node instanceof TabPane pane) {
                resourceNavigation.show(pane, workspace, token, usages);
                return;
            }
        }
    }

    private Consumer<CodeMetadata.Reference> createNavigationHandler(Workspace workspace, TabPane codeTabPane,
                                                                     DecompilerTypeEnum engine,
                                                                     boolean lineNumbersEnabled) {
        return ref -> {
            if (ref.type() == CodeMetadata.RefType.CLASS_REF && ref.targetClass() != null) {
                FileTreeNode targetNode = ClassNodeLocator.findNodeForClassRef(workspace, ref.targetClass());
                if (targetNode != null) {
                    openClassTab(targetNode, workspace, codeTabPane, engine, lineNumbersEnabled);
                }
            }
        };
    }

    void clearCurrentLoadingTab(Tab loadingTab) {
        if (currentLoadingTab == loadingTab) {
            currentLoadingTab = null;
        }
    }

    void clearCurrentPendingTab(CodeEditorTab pendingTab) {
        if (currentPendingTab == pendingTab) {
            currentPendingTab = null;
        }
    }

    private boolean shouldClearTaskFor(Tab loadingTab) {
        boolean loadingCurrent = currentLoadingTab == null || currentLoadingTab == loadingTab;
        boolean pendingCurrent = currentPendingTab == null || currentPendingTab == loadingTab;
        return loadingCurrent && pendingCurrent;
    }

    void clearTaskIfCurrent(Tab loadingTab) {
        if (shouldClearTaskFor(loadingTab)) {
            statusBar.clearTask();
        }
    }

    boolean isRequestCurrent(long requestId, boolean guarded) {
        return isRequestCurrent(requestId, decompileGeneration, guarded);
    }

    private boolean isRequestCurrent(long requestId, AtomicLong counter, boolean guarded) {
        return !guarded || counter.get() == requestId;
    }

    /** 查找已打开的同名 class 标签页,移除不同引擎的重复标签页 */
    private Tab findOrRemoveOpenClassTab(TabPane codeTabPane, Workspace workspace, FileTreeNode node,
                                         DecompilerTypeEnum engine,
                                         boolean removeDifferentEngine) {
        List<Tab> toRemove = new ArrayList<>();
        for (Tab tab : codeTabPane.getTabs()) {
            // 跨窗口拖入的同路径标签可能属于另一份 JAR.
            Object bound = tab.getProperties().get("workspace");
            if (bound != null && bound != workspace) {
                continue;
            }
            // CodeEditorTab: 通过 OpenFile.fullPath 匹配
            if (tab instanceof CodeEditorTab codeTab
                    && codeTab.getOpenFile().fullPath().equals(node.getFullPath())) {
                if (codeTab.getOpenFile().engine().equals(engine)) {
                    return tab;
                }
                if (removeDifferentEngine) {
                    toRemove.add(tab);
                }
            } else if (node.getFullPath().equals(tab.getUserData())) {
                // 加载中的占位标签(ProgressIndicator),通过 userData 匹配
                return tab;
            }
        }
        codeTabPane.getTabs().removeAll(toRemove);
        return null;
    }

    /** 读取类字节码(依次尝试节点缓存 工作区索引 全局缓存 磁盘读取) */
    private byte[] readClassBytes(FileTreeNode node, Workspace workspace) throws IOException {
        byte[] bytes = WorkspaceByteReader.readNodeBytes(workspace, node, true);
        if (bytes != null) {
            return bytes;
        }
        String fullPath = node.getFullPath();
        String internalName = ClassDecompilePipeline.internalNameOf(fullPath);
        bytes = workspaceIndexForBackground(workspace).getClassBytes(internalName);
        if (bytes != null) {
            return bytes;
        }
        if (!workspace.isArchive()) {
            File source = workspace.getSourceFile();
            return Files.readAllBytes(new File(source, node.getFullPath()).toPath());
        }
        return null;
    }

    private void notifyRenameStateChanged(Workspace workspace) {
        Consumer<Workspace> callback = onRenameStateChanged;
        if (callback == null || workspace == null) {
            return;
        }
        Platform.runLater(() -> callback.accept(workspace));
    }

    /** 显示错误弹窗,优先以焦点窗口为 owner */
    private void showAlert(String title, String message) {
        Runnable action = () -> {
            javafx.stage.Window owner = resolveOwnerWindow();
            DialogHelper.showError(owner, title, message);
        };
        if (Platform.isFxApplicationThread()) {
            action.run();
        } else {
            Platform.runLater(action);
        }
    }

    private WorkspaceIndex workspaceIndexForBackground(Workspace workspace) {
        if (workspace == null) {
            return WorkspaceIndex.EMPTY;
        }
        if (workspace.isIndexReady()) {
            return workspace.getIndex();
        }
        return WorkspaceIndex.EMPTY;
    }

}
