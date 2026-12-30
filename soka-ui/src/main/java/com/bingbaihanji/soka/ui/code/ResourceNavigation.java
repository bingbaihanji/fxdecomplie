package com.bingbaihanji.soka.ui.code;

import com.bingbaihanji.soka.api.android.AndroidResources.Usage;
import com.bingbaihanji.soka.api.util.ClassNameUtil;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.AndroidResourceService;
import com.bingbaihanji.soka.service.android.AndroidXmlService;
import com.bingbaihanji.soka.service.task.BackgroundTasks;
import com.bingbaihanji.soka.service.workspace.NavigationService;
import com.bingbaihanji.soka.ui.android.ResourceBrowser;
import com.bingbaihanji.soka.ui.hex.highlight.DexHexLayout;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.control.TabPane;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;

/** 资源浏览器与编辑器之间的定位. 目标始终绑定到发起请求的窗口和工作区. */
final class ResourceNavigation {
    private static final Logger LOG = LoggerFactory.getLogger(ResourceNavigation.class);
    private final ClassTabOpener opener;

    // 与普通类跳转共用打开器及缓存.
    ResourceNavigation(ClassTabOpener opener) {
        this.opener = opener;
    }

    // 直接打开单一布局, 多变体或查找用法时交给资源浏览器选择.
    void show(TabPane pane, Workspace workspace, String token, boolean usages) {
        if (pane.getScene() == null || !AndroidResourceService.available(workspace)) {
            return;
        }
        if (!usages && !token.isEmpty()) {
            try {
                var entry = AndroidResourceService.table(workspace).resolve(token).orElse(null);
                if (entry != null && entry.type().equals("layout") && entry.variants().size() == 1) {
                    String path = entry.variants().getFirst().path();
                    if (!path.isEmpty() && workspace.findNodeByPath(path) != null) {
                        open(pane, workspace, new Usage(entry.id(), path, "", -1, 0, "file", false), false);
                        return;
                    }
                }
            } catch (IOException closed) {
                LOG.debug("工作区资源已释放", closed);
                return;
            }
        }
        ResourceBrowser.show(pane.getScene().getWindow(), workspace, token, usages,
                (hit, smali) -> open(pane, workspace, hit, smali));
    }

    // 通过现有历史服务打开文件, 拒绝路径别名和跨工作区请求.
    private void open(TabPane pane, Workspace workspace, Usage hit, boolean smali) {
        if (workspace.isClosed() || pane.getScene() == null) {
            return;
        }
        var node = workspace.findNodeByPath(hit.path());
        if (node == null || !node.getFullPath().equals(hit.path()) || node.isClassFile() != (hit.instruction() >= 0)) {
            return;
        }
        var history = history(pane, workspace);
        var config = opener.config().decompiler();
        if (node.isClassFile()) {
            history.openPath(history.classPath(workspace, node), workspace, pane,
                    (target, tabs) -> opener.openClassAt(target, workspace, tabs, config.defaultEngine(),
                            config.lineNumbersEnabled(), editor -> locate(editor, workspace, hit, smali)), null);
        } else if (node.isBinaryFile() && !node.isImageFile() && !AndroidXmlService.isResource(workspace, node)) {
            opener.openFileInHexView(node, workspace, pane);
        } else if (node.isImageFile()) {
            opener.openTextFileTab(node, workspace, pane);
        } else {
            history.openPath(history.resourcePath(workspace, node), workspace, pane, null,
                    (target, tabs) -> opener.openResourceAt(target, workspace, tabs, hit.line()));
        }
    }

    // 独立窗口优先使用自身历史, 主窗口使用分屏容器的工作区历史.
    private static NavigationService history(TabPane pane, Workspace workspace) {
        var window = CodeOnlyWindow.of(pane);
        if (window != null) {
            return window.history(workspace);
        }
        for (Node node = pane; node != null; node = node.getParent()) {
            if (node.getProperties().get(NavigationService.class) instanceof NavigationService service) {
                return service;
            }
        }
        return new NavigationService();
    }

    // 只使用精确且唯一的源码位置. 引擎没有来源表时直接选中 Smali 指令.
    private static void locate(CodeEditorTab editor, Workspace workspace, Usage hit, boolean smali) {
        var panel = editor.getCodeViewPanel();
        var context = panel.getContextMenuContext();
        if (context == null || context.workspace() != workspace || !hit.path().equals(context.classInternalName())) {
            return;
        }
        editor.getProperties().remove(ResourceNavigation.class);
        if (smali || editor.getCodeArea() == null) {
            panel.getDeck().showInstructions(hit.method(), hit.instruction(), hit.instruction() + 1);
            return;
        }
        String source = editor.getCodeArea().getText();
        long revision = panel.sourceRevision();
        int generation = panel.getDeck().cancelGeneration();
        Object request = new Object();
        editor.getProperties().put(ResourceNavigation.class, request);
        BackgroundTasks.run("Resource source mapping", () -> {
            int row = sourceRow(context, hit, source);
            Platform.runLater(() -> {
                if (workspace.isClosed() || panel.sourceRevision() != revision || editor.getTabPane() == null
                        || !editor.isSelected() || panel.getDeck().cancelGeneration() != generation
                        || !editor.getProperties().remove(ResourceNavigation.class, request)) {
                    return;
                }
                if (row >= 0) {
                    panel.getDeck().setSelected(CodeContentDeck.TAB_CODE);
                    editor.revealLine(row + 1);
                } else {
                    panel.getDeck().showInstructions(hit.method(), hit.instruction(), hit.instruction() + 1);
                }
            });
        });
    }

    // 与 HEX 面板复用指令地址和源码对齐规则.
    private static int sourceRow(CodeViewContext context, Usage hit, String source) {
        try {
            String owner = ClassNameUtil.normalizeInternalName(hit.path());
            var input = context.workspace().dexInput(owner).orElseThrow(IOException::new);
            var layout = DexHexLayout.load(input, owner);
            var body = layout.methods().getOrDefault(hit.method(), List.of());
            if (hit.instruction() < body.size()) {
                var links = DexHexSource.find(context, layout, source, -1, body.get(hit.instruction()));
                if (links.size() == 1) {
                    return links.getFirst().row();
                }
            }
        } catch (IOException | RuntimeException error) {
            LOG.debug("资源用法无精确源码映射: {}", hit.method(), error);
        }
        return -1;
    }
}
