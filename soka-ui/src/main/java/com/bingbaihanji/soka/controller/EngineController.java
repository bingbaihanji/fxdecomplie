package com.bingbaihanji.soka.controller;

import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.api.util.ClassNameUtil;
import com.bingbaihanji.soka.config.DecompilerOptions;
import com.bingbaihanji.soka.decompiler.BdecDecompiler;
import com.bingbaihanji.soka.decompiler.DecompilerFactory;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.rename.RenameService;
import com.bingbaihanji.soka.service.decompile.DecompilerRunner;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver;
import com.bingbaihanji.soka.service.task.BackgroundTasks;
import com.bingbaihanji.soka.ui.code.CodeEditorTab;
import com.bingbaihanji.soka.ui.code.CodeViewContext;
import com.bingbaihanji.soka.ui.code.CodeViewPanel;
import com.bingbaihanji.soka.ui.code.SmaliContentPanel;
import com.bingbaihanji.soka.ui.graph.CfgAnalyzer;
import com.bingbaihanji.soka.ui.graph.CfgSourceMap;
import com.bingbaihanji.soka.ui.graph.DexCfgNavigation;
import com.bingbaihanji.soka.ui.graph.GraphDialog;
import com.bingbaihanji.soka.ui.graph.GraphService;
import com.bingbaihanji.soka.ui.inheritance.InheritanceService;
import com.bingbaihanji.soka.ui.uml.UmlClassDiagramDialog;
import com.bingbaihanji.soka.ui.uml.UmlDiagram;
import com.bingbaihanji.soka.ui.uml.UmlDiagramBuilder;
import com.bingbaihanji.soka.ui.workspace.WorkspaceView;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import javafx.application.Platform;
import javafx.scene.control.TabPane;
import jfx.incubator.scene.control.richtext.CodeArea;
import jfx.incubator.scene.control.richtext.TextPos;
import org.objectweb.asm.ClassReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 引擎切换与图形展示控制器:反编译引擎切换 当前标签页刷新 
 * 继承图 / 控制流图 / 方法调用图展示 多引擎对比
 * <p>
 * 从 MainWindow 拆分而来,通过 owner 访问共享状态与协作者 (Mediator 模式)
 * 所有协作者均在调用时通过 owner 访问,以适应 tabManager/classTabOpener 延迟初始化
 *
 * @author bingbaihanji
 */
public final class EngineController {

    private static final Logger log = LoggerFactory.getLogger(EngineController.class);

    private final MainWindow owner;

    public EngineController(MainWindow owner) {
        this.owner = owner;
    }

    /** 切换反编译引擎并重新反编译当前文件 */
    public void selectEngine(DecompilerTypeEnum engine) {
        DecompilerTypeEnum target = DecompilerFactory.resolveAvailable(engine);
        if (!target.equals(engine)) {
            log.warn("请求的反编译引擎不可用: {}, 回退到 {}", engine == null ? "null" : engine.name(), target.name());
        }
        if (owner.currentEngine().equals(target)) {
            return;
        }
        engine = target;
        log.info("切换反编译引擎: {} -> {}", owner.currentEngine(), engine);
        owner.setCurrentEngine(engine);
        owner.config().decompiler().defaultEngine(engine);
        if (owner.menuBar() != null) {
            owner.menuBar().setSelectedEngine(engine);
        }
        owner.tabManager().setCurrentEngineName(engine.name());
        owner.statusBar().setEngine(engine.name());
        owner.statusBar().setFilePath(I18nUtil.getString("status.currentEngine", engine.name()));

        WorkspaceView view = owner.tabManager().currentWorkspaceView();
        CodeEditorTab currentTab = owner.tabManager().currentCodeTab();
        if (view != null && currentTab != null) {
            TabPane targetPane = view.splitEditorPane().tabPaneFor(currentTab);
            if (targetPane == null) {
                targetPane = view.splitEditorPane().primaryTabPane();
            }
            owner.classTabOpener().cancelCurrentTask();
            owner.classTabOpener().refreshCurrentClassTab(
                    view.workspace(), targetPane, currentTab, engine, owner.lineNumbersEnabled());
        }
    }

    /** 用当前引擎重新反编译当前类 */
    public void refreshCurrentTab() {
        refreshCurrentTab(owner.currentEngine());
    }

    /** 用指定引擎重新反编译当前类 */
    void refreshCurrentTab(DecompilerTypeEnum engine) {
        WorkspaceView view = owner.tabManager().currentWorkspaceView();
        CodeEditorTab currentTab = owner.tabManager().currentCodeTab();
        if (view == null || currentTab == null) {
            owner.statusBar().setFilePath(I18nUtil.getString("toolbar.reload.disabled"));
            return;
        }
        TabPane targetPane = view.splitEditorPane().tabPaneFor(currentTab);
        if (targetPane == null) {
            targetPane = view.splitEditorPane().primaryTabPane();
        }
        owner.classTabOpener().cancelCurrentTask();
        owner.classTabOpener().refreshCurrentClassTab(
                view.workspace(), targetPane, currentTab, engine, owner.lineNumbersEnabled());
        owner.statusBar().setFilePath(I18nUtil.getString("status.reloading", currentTab.getOpenFile().fullPath()));
    }

    public void showInheritanceGraph(CodeViewContext context) {
        if (context == null) {
            return;
        }
        String fullPath = context.classInternalName();
        if (fullPath == null || fullPath.isBlank()) {
            showGraphFailed(fullPath, null);
            return;
        }
        Workspace workspace = context.workspace();
        WorkspaceIndex index = workspace != null && workspace.isIndexReady()
                ? workspace.getIndex()
                : context.workspaceIndex();
        owner.statusBar().setTask(I18nUtil.getString("task.loading"));
        owner.statusBar().setFilePath(I18nUtil.getString("graph.building", fullPath));
        log.info("请求查看继承图: {}", fullPath);
        runGraph(context, new GraphSpec(
                I18nUtil.getString("context.inheritanceGraph") + " - " + fullPath,
                "InheritanceGraph-" + fullPath,
                fullPath,
                classBytes -> {
                    WorkspaceIndex graphIndex = workspace != null
                            ? owner.searchController().awaitWorkspaceIndex(workspace)
                            : index;
                    if (graphIndex == WorkspaceIndex.EMPTY && index != null) {
                        graphIndex = index;
                    }
                    var tree = InheritanceService.buildTree(fullPath, graphIndex, classBytes);
                    return tree == null ? null : GraphService.toInheritanceDOT(tree);
                }));
    }

    /** 显示当前类的 UML 类图 */
    public void showUmlClassDiagram(CodeViewContext context) {
        if (context == null) {
            return;
        }
        String fullPath = context.classInternalName();
        if (fullPath == null || fullPath.isBlank()) {
            showGraphFailed(fullPath, null);
            return;
        }
        Workspace workspace = context.workspace();
        WorkspaceIndex index = workspace != null && workspace.isIndexReady()
                ? workspace.getIndex()
                : context.workspaceIndex();
        owner.statusBar().setTask(I18nUtil.getString("task.loading"));
        owner.statusBar().setFilePath(I18nUtil.getString("graph.building", fullPath));
        log.info("请求查看 UML 类图: {}", fullPath);

        UmlClassDiagramDialog dialog = new UmlClassDiagramDialog(owner.stage(),
                I18nUtil.getString("context.umlDiagram") + " - " + fullPath);
        dialog.show();
        BackgroundTasks.run("UmlClassDiagram-" + fullPath, () -> {
            try {
                byte[] classBytes = owner.classBytesForContext(context);
                WorkspaceIndex graphIndex = workspace != null
                        ? owner.searchController().awaitWorkspaceIndex(workspace)
                        : index;
                if (graphIndex == WorkspaceIndex.EMPTY && index != null) {
                    graphIndex = index;
                }
                UmlDiagram diagram = UmlDiagramBuilder.build(fullPath, classBytes, graphIndex);
                if (diagram == null || diagram.classes().isEmpty()) {
                    Platform.runLater(() -> {
                        owner.statusBar().clearTask();
                        owner.statusBar().setFilePath(I18nUtil.getString("graph.renderFailed"));
                        dialog.showMessage(I18nUtil.getString("uml.noData"));
                    });
                    return;
                }
                Platform.runLater(() -> {
                    owner.statusBar().clearTask();
                    dialog.showDiagram(diagram);
                });
            } catch (Exception e) {
                log.error("UML 类图构建失败: {}", fullPath, e);
                Platform.runLater(() -> {
                    owner.statusBar().clearTask();
                    owner.statusBar().setFilePath(I18nUtil.getString("graph.renderFailed"));
                    dialog.showMessage(I18nUtil.getString("uml.renderFailed"));
                });
            }
        });
    }

    /** 兼容未提供位置的旧入口, 仅允许关联到同一份上下文的活动标签. */
    public void showControlFlowGraph(CodeViewContext context) {
        CodeEditorTab tab = owner.tabManager().currentCodeTab();
        if (context != null && tab != null && tab.getCodeViewPanel().getContextMenuContext() == context) {
            CodeArea area = tab.getCodeArea();
            showControlFlowGraph(context, area, area.getCaretPosition());
        }
    }

    /** 在 FX 线程获取显示源码快照和来源窗口, 后台执行 javac 归因和字节码分析. */
    public void showControlFlowGraph(CodeViewContext context, CodeArea area, TextPos position) {
        if (context == null || area == null || position == null) {
            return;
        }
        var window = area.getScene() == null ? owner.stage() : area.getScene().getWindow();
        var dialog = new GraphDialog(window, I18nUtil.getString("context.cfg"));
        dialog.show();
        boolean dex = context.workspace() != null && context.workspace().kind().isAndroid();
        var view = CodeViewPanel.forEditor(area);
        var origin = new WeakReference<>(view);
        var smali = dex && view != null && view.getDeck().getActivePanel() instanceof SmaliContentPanel p
                && p.getCodeArea() == area ? p : null;
        var raw = smali == null ? null : smali.methodAt(position.index());
        if (smali != null && raw == null) {
            dialog.showMessage(I18nUtil.getString("cfg.outside"));
            return;
        }
        var sourceArea = raw == null ? area : view.getSourceCodeArea();
        String source = sourceArea == null ? "" : sourceArea.getText();
        long revision = view == null ? -1 : view.sourceRevision();
        String unresolved = dex ? "cfg.dexUnresolved" : "cfg.unresolved";
        var work = BackgroundTasks.run("CFG", () -> {
            try {
                var index = context.workspaceIndex();
                if (raw == null) {
                    var current = owner.searchController().awaitWorkspaceIndex(context.workspace());
                    if (current != WorkspaceIndex.EMPTY || index == null) {
                        index = current;
                    }
                }
                if (dex) {
                    var symbol = raw == null ? null : new JavaSymbolResolver.Symbol(
                            ClassNameUtil.normalizeInternalName(context.classInternalName()),
                            raw.name(), raw.descriptor());
                    showDexCfg(context, dialog, origin, source, revision, index, position, symbol);
                    return;
                }
                var target = JavaSymbolResolver.enclosingMethod(source, index, position.index() + 1,
                        position.offset(), context.workspaceHash());
                if (target == null || target.symbol() == null) {
                    cfgMessage(dialog, target != null && target.local() == null ? "cfg.outside" : unresolved);
                    return;
                }
                var method = target.symbol();
                byte[] bytes = owner.classBytesForContext(context);
                boolean sameClass = bytes != null && bytes.length > 0
                        && method.owner().equals(new ClassReader(bytes).getClassName());
                if (!sameClass) {
                    bytes = index.getClassBytes(method.owner());
                    if (bytes == null || !method.owner().equals(new ClassReader(bytes).getClassName())) {
                        cfgMessage(dialog, unresolved);
                        return;
                    }
                }
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                var graph = CfgAnalyzer.analyze(bytes, method.name(), method.descriptor());
                String key = method.name() + graph.descriptor();
                showCfgResult(dialog, graph, method.owner(), key, sameClass, origin, new WeakReference<>(context));
            } catch (CfgAnalyzer.UnavailableException e) {
                cfgMessage(dialog, switch (e.problem()) {
                    case NO_CODE -> "cfg.noCode";
                    case TOO_LARGE -> "cfg.tooLarge";
                    case LEGACY_SUBROUTINE -> "cfg.legacy";
                    default -> unresolved;
                });
            } catch (Exception ex) {
                log.error("控制流图构建失败: {}", context.classInternalName(), ex);
                cfgMessage(dialog, "graph.renderFailed");
            }
        }, rejected -> cfgMessage(dialog, "graph.busy"));
        dialog.setOnHidden(e -> BackgroundTasks.cancel(work));
    }

    // 源码入口按光标确定方法, Smali 入口始终以原始签名为准, 不要求 Java 语义分析成功.
    private void showDexCfg(CodeViewContext context, GraphDialog dialog, WeakReference<CodeViewPanel> origin,
                            String source, long revision, WorkspaceIndex index, TextPos position,
                            JavaSymbolResolver.Symbol raw) throws java.io.IOException {
        var java = JavaSymbolResolver.flowSource(source, index, position.index() + 1, position.offset(),
                context.workspaceHash(), raw);
        var target = java.target();
        if (raw == null && (target == null || target.symbol() == null)) {
            cfgMessage(dialog, target != null && target.local() == null ? "cfg.outside" : "cfg.dexUnresolved");
            return;
        }
        var method = raw != null ? raw : target.symbol();
        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        String path = context.classInternalName();
        String ownerName = ClassNameUtil.normalizeInternalName(path);
        var input = context.workspace().dexInput(method.owner());
        if (input.isEmpty()) {
            cfgMessage(dialog, "cfg.dexUnresolved");
            return;
        }
        byte[] dex = input.get().source().read();
        var flow = CfgAnalyzer.dexMethod(dex, method.owner(), method.name(), method.descriptor());
        var graph = CfgAnalyzer.analyzeDex(method.owner(), method.name(), flow);
        String key = method.name() + graph.descriptor();
        var links = new CfgSourceMap(graph);
        var engine = context.openFile().engine();
        var preview = DecompilerTypeEnum.BDEC.equals(engine)
                ? BdecDecompiler.previewWorkspace(context.workspace(), dex, method.owner(), method.name(), flow)
                : Optional.<BdecDecompiler.MethodPreview>empty();
        if (!source.isBlank() && !DecompilerRunner.isFailureOutput(source)) {
            try {
                var options = DecompilerOptions.forEngine(owner.config(), engine);
                var positions = DecompilerRunner.dexSourceMap(context.workspace(), path, engine, options,
                        method.owner(), key, flow);
                positions.ifPresent(map -> {
                    String generated = RenameService.applyRenames(map.source(), context.workspaceHash(), ownerName, engine);
                    links.addPositions(flow, method.owner(), key, source, generated, map.positions());
                });
            } catch (RuntimeException | LinkageError ex) {
                log.debug("忽略不可用的引擎位置: {}", path, ex);
            }
            links.addStructure(flow, java);
        }
        var request = new WeakReference<>(context);
        boolean sameClass = ownerName.equals(method.owner());
        Platform.runLater(() -> {
            if (!dialog.isShowing()) {
                return;
            }
            dialog.setTitle("CFG - " + method.owner().replace('/', '.') + "." + key);
            var navigation = new DexCfgNavigation(dialog, graph, key, links, origin, request, revision,
                    sameClass ? null : (panel, ready) -> showNestedSmali(panel, method.owner(), ready));
            navigation.show(raw != null, position.index());
            preview.ifPresent(navigation::installPreview);
        });
    }

    // 图可以独立于标签存在, 不通过回调长期保留工作区和编辑器.
    private void showCfgResult(GraphDialog dialog, CfgAnalyzer.Graph graph, String className, String key,
                               boolean sameClass, WeakReference<CodeViewPanel> origin,
                               WeakReference<CodeViewContext> request) {
        Platform.runLater(() -> {
            if (!dialog.isShowing()) {
                return;
            }
            dialog.setTitle("CFG - " + className.replace('/', '.') + "." + key);
            dialog.showCfg(graph, range -> {
                var panel = origin.get();
                var context = request.get();
                // 原标签已关闭或已替换时, 仍可在图内查看指令快照.
                if (panel == null || panel.getScene() == null || context == null
                        || panel.getContextMenuContext() != context) {
                    return;
                }
                if (sameClass) {
                    panel.getDeck().showInstructions(key, range.start(), range.end());
                }
            });
        });
    }

    // 反编译源码可能内联匿名类. 在来源分屏打开真正拥有该方法的类, 不向外层类套用其行号.
    private void showNestedSmali(CodeViewPanel panel, String className, Consumer<CodeViewPanel> ready) {
        var context = panel.getContextMenuContext();
        var workspace = context.workspace();
        if (workspace.isClosed()) {
            return;
        }
        for (var parent = panel.getParent(); parent != null; parent = parent.getParent()) {
            if (!(parent instanceof TabPane pane)) {
                continue;
            }
            String path = className + ".class";
            var node = workspace.findNodeByPath(path);
            if (node != null && path.equals(node.getFullPath())) {
                owner.classTabOpener().openClassAt(node, workspace, pane, context.openFile().engine(),
                        owner.lineNumbersEnabled(), tab -> {
                            if (tab.isSelected() && tab.getTabPane() == pane && !workspace.isClosed()
                                    && path.equals(tab.getOpenFile().fullPath())) {
                                ready.accept(tab.getCodeViewPanel());
                            }
                        });
            }
            return;
        }
    }

    // 已关闭的弹窗不再更新.
    private static void cfgMessage(GraphDialog dialog, String key) {
        Platform.runLater(() -> {
            if (dialog.isShowing()) {
                dialog.showMessage(I18nUtil.getString(key));
            }
        });
    }

    public void showMethodGraph(CodeViewContext context) {
        if (context == null) {
            return;
        }
        String fullPath = context.classInternalName();
        if (fullPath == null || fullPath.isBlank()) {
            showGraphFailed(fullPath, null);
            return;
        }
        owner.statusBar().setTask(I18nUtil.getString("task.loading"));
        owner.statusBar().setFilePath(I18nUtil.getString("graph.building", fullPath));
        log.info("请求查看方法图: {}", fullPath);
        runGraph(context, new GraphSpec(
                I18nUtil.getString("context.methodGraph") + " - " + fullPath,
                "MethodGraph-" + fullPath,
                fullPath,
                classBytes -> {
                    var graph = GraphService.parseMethodCalls(classBytes);
                    return graph.methods().isEmpty() ? null : GraphService.toMethodDOT(graph);
                }));
    }

    private void showGraphFailed(String fullPath, Throwable error) {
        showGraphFailed(null, fullPath, error);
    }

    private void showGraphFailed(GraphDialog dialog, String fullPath, Throwable error) {
        owner.statusBar().clearTask();
        owner.statusBar().setFilePath(I18nUtil.getString("graph.renderFailed"));
        String message = I18nUtil.getString("graph.renderFailed")
                + (fullPath == null || fullPath.isBlank() ? "" : ": " + fullPath);
        if (error != null) {
            message += System.lineSeparator() + error.getMessage();
        }
        if (dialog != null) {
            dialog.showMessage(message);
            return;
        }
        if (error == null) {
            owner.showWarning(I18nUtil.getString("dialog.warning.title"), message);
        } else {
            owner.showError(message);
        }
    }

    /**
     * 图形渲染统一骨架:创建并显示对话框 → 后台取类字节 → 构建 DOT → FX 线程显示 → 失败处理
     * dotBuilder 返回 null 表示无内容,走失败提示
     */
    private void runGraph(CodeViewContext context, GraphSpec spec) {
        GraphDialog dialog = new GraphDialog(owner.stage(), spec.title());
        dialog.show();
        BackgroundTasks.run(spec.taskName(), () -> {
            try {
                byte[] classBytes = owner.classBytesForContext(context);
                if (classBytes == null || classBytes.length == 0) {
                    Platform.runLater(() -> showGraphFailed(dialog, spec.failurePath(), null));
                    return;
                }
                String dot = spec.dotBuilder().apply(classBytes);
                if (dot == null) {
                    Platform.runLater(() -> showGraphFailed(dialog, spec.failurePath(), null));
                    return;
                }
                Platform.runLater(() -> {
                    owner.statusBar().clearTask();
                    dialog.showDot(dot);
                });
            } catch (Exception e) {
                log.error("图形渲染失败: {}", spec.taskName(), e);
                Platform.runLater(() -> showGraphFailed(dialog, spec.failurePath(), e));
            }
        });
    }

    /** 用全部引擎反编译当前类并排打开标签页,方便对比输出 */
    public void compareEngines() {
        WorkspaceView view = owner.requireWorkspaceOrWarn(I18nUtil.getString("menu.engine.compareAll"),
                I18nUtil.getString("dialog.needOpenFile"));
        if (view == null) {
            return;
        }
        CodeEditorTab currentTab = owner.tabManager().currentCodeTab();
        if (currentTab == null) {
            owner.showWarning(I18nUtil.getString("menu.engine.compareAll"),
                    I18nUtil.getString("dialog.needOpenFile"));
            return;
        }

        String fullPath = currentTab.getOpenFile().fullPath();
        FileTreeNode node = view.workspace().findNodeByPath(fullPath);
        if (node == null) {
            owner.statusBar().setFilePath(I18nUtil.getString("status.locateFailed", fullPath));
            return;
        }

        owner.statusBar().setFilePath(I18nUtil.getString("status.compareAllEngines", node.getFullPath()));
        List<DecompilerTypeEnum> engines = DecompilerFactory.availableTypes();
        // 第一个引擎在主 panel 打开 其余引擎通过 splitRight 分布到不同分屏
        for (int i = 0; i < engines.size(); i++) {
            final TabPane targetPane;
            if (i == 0) {
                targetPane = view.splitEditorPane().primaryTabPane();
            } else {
                TabPane newCell = view.splitEditorPane().splitRight(null);
                if (newCell != null) {
                    targetPane = newCell;
                } else {
                    // 已达最大分屏数,剩余引擎放入最右侧 cell
                    var panes = view.splitEditorPane().allTabPanes();
                    targetPane = panes.get(panes.size() - 1);
                }
            }
            owner.classTabOpener().openClassTab(node, view.workspace(), targetPane,
                    engines.get(i), owner.lineNumbersEnabled(), i == 0, i == 0);
        }
    }

    /** 获取当前活动代码标签页实际使用的反编译引擎 */
    public DecompilerTypeEnum activeCodeTabEngine() {
        CodeEditorTab currentTab = owner.tabManager() == null ? null : owner.tabManager().currentCodeTab();
        if (currentTab == null || currentTab.getOpenFile() == null) {
            return owner.currentEngine();
        }
        return currentTab.getOpenFile().engine();
    }

    /** 一次图形渲染请求:对话框标题 后台任务名 失败提示路径 以及从类字节构建 DOT 的闭包 */
    private record GraphSpec(String title, String taskName, String failurePath,
                             Function<byte[], String> dotBuilder) {
    }
}
