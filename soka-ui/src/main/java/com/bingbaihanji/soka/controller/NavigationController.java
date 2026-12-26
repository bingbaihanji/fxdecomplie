package com.bingbaihanji.soka.controller;

import com.bingbaihanji.soka.ClassNodeResolver;
import com.bingbaihanji.soka.model.workspace.CodeMetadata;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.ui.workspace.WorkspaceView;
import com.bingbaihanji.soka.ui.code.CodeEditorTab;
import com.bingbaihanji.soka.ui.code.CodeViewContext;
import com.bingbaihanji.soka.util.i18n.I18nUtil;
import com.bingbaihanji.soka.util.text.JavaSourceAnalyzer;
import com.bingbaihanji.soka.service.navigation.ImplementationSearch;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver;
import javafx.scene.control.ChoiceDialog;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver.Declaration;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver.Symbol;
import com.bingbaihanji.soka.service.task.BackgroundTasks;
import com.bingbaihanji.soka.ui.usage.FindUsageDialog;
import javafx.application.Platform;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import java.util.concurrent.Future;

import java.util.List;

/**
 * 代码导航控制器:Ctrl+Click 跳转声明 引用解析 类名/令牌到文件树节点的多策略查找
 * <p>
 * 从 MainWindow 拆分而来,通过 owner 访问共享状态与协作者 (Mediator 模式)
 * 所有协作者均在调用时通过 owner 访问,以适应 tabManager/classTabOpener 延迟初始化
 *
 * @author bingbaihanji
 */
public final class NavigationController {

    private final MainWindow owner;
    private long generation;
    private Future<?> resolving;

    /** 仅在 JavaFX 线程创建和校验请求, 后台只使用源码快照和索引. */
    private record Jump(long id, WorkspaceView view, CodeViewContext context, CodeEditorTab origin,
                        int line, int column, String token, String source) { }

    public NavigationController(MainWindow owner) {
        this.owner = owner;
    }

    public void goToDeclaration(CodeMetadata.Reference reference) {
        if (reference == null || reference.targetClass() == null) {
            return;
        }
        WorkspaceView view = owner.tabManager().currentWorkspaceView();
        if (view == null) {
            return;
        }
        FileTreeNode node = ClassNodeResolver.findNodeForReference(view.workspace(), reference);
        if (node != null) {
            owner.classTabOpener().openClassTab(node, view.workspace(), view.codeTabPane(),
                    owner.currentEngine(), owner.lineNumbersEnabled());
        } else {
            owner.statusBar().setFilePath(I18nUtil.getString("status.locateFailed", reference.targetClass()));
        }
    }

    public void goToDeclaration(CodeViewContext context, int lineNumber, String token) {
        goToDeclaration(context, lineNumber, token, -1);
    }

    public void goToDeclaration(CodeViewContext context, int lineNumber, String token, int columnHint) {
        navigate(context, lineNumber, token, columnHint, false);
    }

    /** Ctrl+B 和 Ctrl+Alt+B 使用完全相同的符号绑定. */
    void navigate(CodeViewContext context, int lineNumber, String token, int columnHint, boolean implementation) {
        if (context == null || context.workspace() == null) {
            return;
        }
        var view = owner.workspaceViewFor(context.workspace());
        var origin = owner.tabManager().currentCodeTab();
        long request = ++generation;
        BackgroundTasks.cancel(resolving);
        if (columnHint < 0 || view == null || origin == null || context.openFile() == null
                || !origin.getOpenFile().fullPath().equals(context.openFile().fullPath())) {
            legacyNavigation(context, lineNumber, token, columnHint);
            return;
        }
        String source = origin.getCodeArea().getText();
        if (shouldPreferPackageNavigation(source, lineNumber, token)) {
            FileTreeNode pkg = ClassNodeResolver.findPackageNodeForToken(context.workspace(), token,
                    context.classInternalName(), source, lineNumber);
            if (pkg != null) {
                revealNodeInTree(context.workspace(), pkg);
                return;
            }
        }
        var jump = new Jump(request, view, context, origin, lineNumber, columnHint, token, source);
        owner.statusBar().setFilePath(I18nUtil.getString("status.locating", token));
        owner.searchController().withWorkspaceIndex(context.workspace(), index -> {
            if (!active(jump, origin, source)) {
                return;
            }
            resolving = BackgroundTasks.run("Resolve declaration", () -> {
                var result = JavaSymbolResolver.resolve(source, index, lineNumber, columnHint,
                        context.workspaceHash());
                if (implementation) {
                    var candidates = result == null || result.symbol() == null ? List.<Symbol>of()
                            : ImplementationSearch.find(index, result.symbol());
                    Platform.runLater(() -> choose(jump, index, candidates, false));
                } else {
                    Platform.runLater(() -> follow(jump, index, result));
                }
            });
        });
    }

    /** 有多个候选时由用户选择, 不按字节码遍历顺序猜测. */
    private void choose(Jump jump, WorkspaceIndex index, List<Symbol> candidates, boolean ambiguous) {
        if (!active(jump, jump.origin(), jump.source())) {
            return;
        }
        if (candidates.isEmpty()) {
            owner.statusBar().setFilePath(I18nUtil.getString("status.locateFailed", jump.token()));
            return;
        }
        Symbol selected = candidates.getFirst();
        if (ambiguous || candidates.size() > 1) {
            var names = candidates.stream().map(Symbol::query).toList();
            var dialog = new ChoiceDialog<>(names.getFirst(), names);
            dialog.initOwner(owner.stage());
            dialog.setTitle(I18nUtil.getString("navigation.choose"));
            dialog.setHeaderText(jump.token());
            var choice = dialog.showAndWait();
            if (choice.isEmpty()) {
                return;
            }
            selected = candidates.get(names.indexOf(choice.get()));
        }
        follow(jump, index, new JavaSymbolResolver.Target(selected, null, false));
    }

    /** 切换标签, 关闭工作区, 重命名或后续导航均使旧请求失效. */
    private boolean active(Jump jump, CodeEditorTab tab, String source) {
        return jump.id() == generation && owner.tabManager().currentWorkspaceView() == jump.view()
                && !jump.view().workspace().isClosed() && tab.isSelected() && tab.getTabPane() != null
                && source.equals(tab.getCodeArea().getText());
    }

    /** 声明处查询用法, 局部符号直接定位, 跨类符号在目标源码就绪后匹配描述符. */
    private void follow(Jump jump, WorkspaceIndex index, JavaSymbolResolver.Target target) {
        if (!active(jump, jump.origin(), jump.source())) {
            return;
        }
        if (target == null) {
            legacyNavigation(jump.context(), jump.line(), jump.token(), jump.column());
            return;
        }
        if (!target.candidates().isEmpty()) {
            choose(jump, index, target.candidates(), true);
            return;
        }
        Symbol symbol = target.symbol();
        if (target.atDeclaration() && symbol != null) {
            FindUsageDialog.show(owner.stage(), index,
                    (path, line) -> openClassByPath(jump.view(), path, line), symbol.query());
            return;
        }
        if (target.local() != null) {
            reveal(jump, jump.origin(), jump.context().node(), target.local());
            return;
        }
        var entry = symbol == null ? null : index.findClass(symbol.owner());
        Workspace workspace = jump.view().workspace();
        FileTreeNode node = entry == null ? null : workspace.findNodeByPath(entry.fullPath());
        if (node == null) {
            owner.statusBar().setFilePath(I18nUtil.getString("status.locateFailed", jump.token()));
            return;
        }
        owner.classTabOpener().openClassAt(node, workspace, jump.origin().getTabPane(), owner.currentEngine(),
                owner.lineNumbersEnabled(), tab -> locateMember(jump, tab, node, index, symbol));
    }

    /** 跨类定位始终基于最终显示的文本, 不依赖反编译耗时. */
    private void locateMember(Jump jump, CodeEditorTab tab, FileTreeNode node, WorkspaceIndex index, Symbol symbol) {
        String source = tab.getCodeArea().getText();
        if (!active(jump, tab, source)) {
            return;
        }
        resolving = BackgroundTasks.run("Locate member", () -> {
            String hash = jump.context().workspaceHash();
            Declaration member = JavaSymbolResolver.declaration(source, index, symbol, hash);
            // 隐式无参构造器没有可显示的方法体. 仅导航允许降到类声明, MCP 方法切片仍严格匹配.
            Declaration declaration = member == null && "<init>".equals(symbol.name())
                    && "()V".equals(symbol.descriptor())
                    ? JavaSymbolResolver.declaration(source, index, new Symbol(symbol.owner(), "", ""), hash)
                    : member;
            Platform.runLater(() -> {
                if (!active(jump, tab, source)) {
                    return;
                }
                if (declaration == null) {
                    owner.statusBar().setFilePath(I18nUtil.getString("status.locateFailed", symbol.query()));
                    return;
                }
                reveal(jump, tab, node, declaration);
            });
        });
    }

    /** 记录两端的准确行列. */
    private void reveal(Jump jump, CodeEditorTab tab, FileTreeNode node, Declaration declaration) {
        var history = jump.view().navigationService();
        if (history != null) {
            history.recordJump(jump.view().workspace(), jump.context().node(), jump.line(), jump.column(),
                    node, declaration.line(), declaration.column());
        }
        tab.revealPosition(declaration.line(), declaration.column());
        owner.statusBar().setFilePath(I18nUtil.getString("status.navigatedTo", tab.getOpenFile().fullPath(),
                declaration.line()));
    }

    /** 无编译器或旧版无列号调用保留原有导航路径. */
    private void legacyNavigation(CodeViewContext context, int lineNumber, String token, int columnHint) {
        String targetToken = JavaSourceAnalyzer.sanitizeDeclarationToken(token);

        // 当点击的是当前类声明名时,不跳转(避免同名类跨包误导航)
        if (isCurrentClassDeclaration(context, lineNumber, targetToken)) {
            return;
        }
        Workspace workspace = context.workspace();
        WorkspaceIndex index = workspace.isIndexReady() ? workspace.getIndex() : context.workspaceIndex();
        String sourceCode = context.openFile() == null ? "" : context.openFile().sourceCode();

        if (shouldPreferPackageNavigation(sourceCode, lineNumber, targetToken)) {
            FileTreeNode packageNode = ClassNodeResolver.findPackageNodeForToken(workspace, targetToken,
                    context.classInternalName(), sourceCode, lineNumber);
            if (packageNode != null) {
                revealNodeInTree(workspace, packageNode);
                return;
            }
        }

        if (context.metadata() != null) {
            var refs = context.metadata().getRefsAtLine(lineNumber);
            if (!refs.isEmpty()) {
                // 计算点击处的列号,用于同名类精确匹配
                int column = columnHint >= 0 ? columnHint : computeClickColumn(context, lineNumber, token);
                CodeMetadata.Reference selected = selectReference(refs, token, column);
                if (openReferenceInWorkspace(context.workspace(), selected)) {
                    return;
                }
            }
        }

        if (targetToken.isBlank()) {
            owner.statusBar().setFilePath(I18nUtil.getString("status.locateFailed", ""));
            return;
        }

        owner.statusBar().setFilePath(I18nUtil.getString("status.locating", targetToken));

        boolean preferClassNavigation = JavaSourceAnalyzer.shouldPreferClassNavigation(targetToken)
                || JavaSourceAnalyzer.looksLikeClassUsageAtLine(sourceCode, lineNumber, targetToken);
        FileTreeNode node = null;
        if (preferClassNavigation) {
            node = ClassNodeResolver.findNodeForToken(workspace, index, targetToken,
                    context.classInternalName(), sourceCode, true);
            if (node != null) {
                openNodeInWorkspace(workspace, node);
                return;
            }
        }

        if (revealDeclarationInCurrentTab(context, lineNumber, targetToken)) {
            return;
        }

        FileTreeNode packageNode = ClassNodeResolver.findPackageNodeForToken(workspace, targetToken,
                context.classInternalName(), sourceCode, lineNumber);
        if (packageNode != null) {
            revealNodeInTree(workspace, packageNode);
            return;
        }

        if (!preferClassNavigation) {
            if (JavaSourceAnalyzer.shouldSearchWorkspaceForClassToken(targetToken)) {
                node = ClassNodeResolver.findNodeForToken(workspace, index, targetToken,
                        context.classInternalName(), sourceCode, true);
            }
        }
        if (node != null) {
            openNodeInWorkspace(workspace, node);
            return;
        }

        owner.statusBar().setFilePath(I18nUtil.getString("status.locateFailed", targetToken));
    }

    private boolean shouldPreferPackageNavigation(String sourceCode, int lineNumber, String token) {
        if (sourceCode == null || sourceCode.isBlank() || token == null || token.isBlank()) {
            return false;
        }
        String[] lines = sourceCode.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        if (lineNumber < 1 || lineNumber > lines.length) {
            return false;
        }
        String line = JavaSourceAnalyzer.stripLineComment(lines[lineNumber - 1]).strip();
        if (line.startsWith("package ")) {
            return true;
        }
        if (!line.startsWith("import ")) {
            return false;
        }
        if (line.endsWith(".*;")) {
            return true;
        }
        String clean = JavaSourceAnalyzer.sanitizeDeclarationToken(token);
        String imported = line.substring("import ".length()).strip();
        if (imported.startsWith("static ")) {
            imported = imported.substring("static ".length()).strip();
        }
        if (imported.endsWith(";")) {
            imported = imported.substring(0, imported.length() - 1).strip();
        }
        String simpleImportName = JavaSourceAnalyzer.tokenSimpleName(imported);
        return imported.contains(".") && !simpleImportName.equals(clean);
    }

    /**
     * 判断点击处是否为当前类的声明名
     * 防止同名类跨包误导航(如 com.pig4cloud.service.a 和 com.pig4cloud.domain.a)
     */
    private boolean isCurrentClassDeclaration(CodeViewContext context, int lineNumber, String token) {
        if (token == null || token.isBlank() || context.classInternalName() == null) {
            return false;
        }
        String currentSimpleName = JavaSourceAnalyzer.classLeafName(context.classInternalName());
        if (!token.equals(currentSimpleName)) {
            return false;
        }
        String sourceCode = context.openFile() == null ? "" : context.openFile().sourceCode();
        if (sourceCode.isBlank()) {
            return false;
        }
        String[] lines = sourceCode.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        if (lineNumber < 1 || lineNumber > lines.length) {
            return false;
        }
        String line = JavaSourceAnalyzer.stripLineComment(lines[lineNumber - 1]).strip();
        return line.contains("class " + token) || line.contains("interface " + token)
                || line.contains("enum " + token) || line.contains("record " + token)
                || line.contains("@interface " + token);
    }

    public void openClass(String fullPath, int line) {
        WorkspaceView view = owner.tabManager().currentWorkspaceView();
        if (view == null || fullPath == null) {
            return;
        }
        openClassByPath(view, fullPath, line);
    }

    /** 根据引用信息在工作区中定位并打开目标类 */
    private boolean openReferenceInWorkspace(Workspace workspace, CodeMetadata.Reference reference) {
        FileTreeNode node = ClassNodeResolver.findNodeForReference(workspace, reference);
        if (node != null) {
            openNodeInWorkspace(workspace, node);
            return true;
        }
        return false;
    }

    /**
     * 计算用户点击处 token 在源码行中的起始列号
     *
     * <p>从反编译源码中定位指定行,找到 token 在该行中首次出现的位置
     * 用于在多个同名引用中精确匹配用户点击的那一个 </p>
     *
     * @param context    代码视图上下文
     * @param lineNumber 行号(从 1 开始)
     * @param token      点击处的标识符
     * @return token 在行中的起始列号(从 0 开始),-1 表示未找到
     */
    private int computeClickColumn(CodeViewContext context, int lineNumber, String token) {
        if (context == null || context.openFile() == null || token == null || token.isBlank()) {
            return -1;
        }
        String sourceCode = context.openFile().sourceCode();
        if (sourceCode == null || sourceCode.isBlank()) {
            return -1;
        }
        String[] lines = sourceCode.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        if (lineNumber < 1 || lineNumber > lines.length) {
            return -1;
        }
        String line = lines[lineNumber - 1];
        String cleanToken = JavaSourceAnalyzer.sanitizeDeclarationToken(token);
        if (cleanToken.isBlank()) {
            return -1;
        }
        int best = -1;
        int searchFrom = 0;
        while (searchFrom < line.length()) {
            int idx = line.indexOf(cleanToken, searchFrom);
            if (idx < 0) {
                break;
            }
            int end = idx + cleanToken.length();
            boolean leftBoundary = idx == 0 || !Character.isJavaIdentifierPart(line.charAt(idx - 1));
            boolean rightBoundary = end >= line.length() || !Character.isJavaIdentifierPart(line.charAt(end));
            if (leftBoundary && rightBoundary) {
                int tokenSimpleStart = cleanToken.lastIndexOf('.') + 1;
                if (tokenSimpleStart <= 0 || idx + tokenSimpleStart >= line.length()) {
                    return idx;
                }
                return idx + tokenSimpleStart;
            }
            searchFrom = idx + cleanToken.length();
        }
        return best;
    }

    /**
     * 从引用列表中选择与 token 匹配的引用,支持按列位置精确匹配
     *
     * <p>当同一行有多个同简单名的引用(如混淆后的多个 {@code a} 类)时,
     * 列位置匹配可以精确选择用户点击的那个引用,避免误导航 </p>
     *
     * @param refs   行上的所有引用
     * @param token  点击处的标识符
     * @param column 点击处的列号(从 0 开始,-1 表示未知)
     * @return 匹配的引用
     */
    private CodeMetadata.Reference selectReference(List<CodeMetadata.Reference> refs,
                                                   String token, int column) {
        if (refs == null || refs.isEmpty()) {
            return null;
        }
        String targetToken = JavaSourceAnalyzer.sanitizeDeclarationToken(token);
        if (!targetToken.isBlank()) {
            String simpleToken = JavaSourceAnalyzer.tokenSimpleName(targetToken);
            // 分两轮匹配:第一轮找有精确列位置的引用,第二轮找无列位置的引用
            // 这样字节码增强的引用(有 columnStart)优先于正则提取的引用(columnStart=-1)
            CodeMetadata.Reference bestWithColumn = null;
            int closestDistance = Integer.MAX_VALUE;
            CodeMetadata.Reference fallbackNoColumn = null;

            for (CodeMetadata.Reference ref : refs) {
                if (ref.targetClass() == null) {
                    continue;
                }
                String normalized = ref.targetClass().replace('.', '/');
                // 完全限定名精确匹配(最高优先级)
                if (ref.targetClass().equals(targetToken)
                        || normalized.equals(targetToken.replace('.', '/'))) {
                    return ref;
                }
                // 简单名匹配
                if (JavaSourceAnalyzer.tokenSimpleName(normalized).equals(simpleToken)) {
                    if (ref.columnStart() >= 0) {
                        // 有列位置的引用(来自字节码增强):按距离选最近的
                        int distance = column >= 0
                                ? Math.abs(ref.columnStart() - column)
                                : 0; // 无点击列信息时,取第一个有列位置的
                        if (bestWithColumn == null || distance < closestDistance) {
                            closestDistance = distance;
                            bestWithColumn = ref;
                        }
                    } else if (fallbackNoColumn == null) {
                        // 无列位置的引用(来自正则提取):仅作为兜底
                        fallbackNoColumn = ref;
                    }
                }
            }
            // 优先返回有列位置的匹配(字节码增强的精确引用)
            if (bestWithColumn != null) {
                return bestWithColumn;
            }
            return fallbackNoColumn;
        }
        return refs.getFirst();
    }

    /** 在当前工作区中打开指定树节点对应的类标签页 */
    private void openNodeInWorkspace(Workspace workspace, FileTreeNode node) {
        WorkspaceView view = owner.workspaceViewFor(workspace);
        if (view == null || node == null) {
            return;
        }
        owner.classTabOpener().openClassTab(node, workspace, view.codeTabPane(),
                owner.currentEngine(), owner.lineNumbersEnabled());
    }

    private void revealNodeInTree(Workspace workspace, FileTreeNode node) {
        WorkspaceView view = owner.workspaceViewFor(workspace);
        if (view == null || node == null) {
            return;
        }
        owner.tabManager().selectTreeNodeByPath(node.getFullPath());
        owner.statusBar().setFilePath(I18nUtil.getString("status.navigatedTo",
                node.getFullPath(), 1));
    }

    /** 尝试在当前代码标签页中定位并滚动到 token 的声明行 */
    private boolean revealDeclarationInCurrentTab(CodeViewContext context, int clickedLine,
                                                  String token) {
        if (context == null || token == null || token.isBlank()
                || context.openFile() == null) {
            return false;
        }
        String source = context.openFile().sourceCode();
        int declarationLine = JavaSourceAnalyzer.findDeclarationLine(source, token, clickedLine);
        if (declarationLine <= 0) {
            return false;
        }
        WorkspaceView view = owner.workspaceViewFor(context.workspace());
        if (view == null) {
            return false;
        }
        String fullPath = context.openFile().fullPath();
        for (TabPane pane : view.splitEditorPane().allTabPanes()) {
            for (Tab tab : pane.getTabs()) {
                if (tab instanceof CodeEditorTab codeTab
                        && fullPath.equals(codeTab.getOpenFile().fullPath())
                        && context.openFile().engine() == codeTab.getOpenFile().engine()) {
                    pane.getSelectionModel().select(codeTab);
                    codeTab.revealLine(declarationLine);
                    owner.statusBar().setFilePath(I18nUtil.getString(
                            "status.navigatedTo", fullPath, declarationLine));
                    return true;
                }
            }
        }
        return false;
    }

    /** BFS 遍历整个文件树按简单类名查找节点(委托 {@link ClassNodeResolver},保留供 RenameController 调用) */
    public FileTreeNode findNodeBySimpleNameInTree(Workspace workspace, String token,
                                                   String currentClassName) {
        return ClassNodeResolver.findNodeBySimpleNameInTree(workspace, token, currentClassName);
    }

    /** 导航历史:后退 */
    public void goBack() {
        WorkspaceView view = owner.tabManager().currentWorkspaceView();
        if (view == null || view.navigationService() == null) {
            return;
        }
        generation++;
        view.navigationService().goBack(view.workspace(), view.codeTabPane(),
                (node, pane) -> restore(view, pane, node),
                (node, pane) -> owner.classTabOpener().openTextFileTab(
                        node, view.workspace(), pane));
    }

    /** 导航历史:前进 */
    public void goForward() {
        WorkspaceView view = owner.tabManager().currentWorkspaceView();
        if (view == null || view.navigationService() == null) {
            return;
        }
        generation++;
        view.navigationService().goForward(view.workspace(), view.codeTabPane(),
                (node, pane) -> restore(view, pane, node),
                (node, pane) -> owner.classTabOpener().openTextFileTab(
                        node, view.workspace(), pane));
    }

    /** 定位当前文件在文件树中的位置 */
    public void locateCurrentFile() {
        WorkspaceView view = owner.tabManager().currentWorkspaceView();
        if (view == null) {
            return;
        }
        CodeEditorTab codeTab = owner.tabManager().currentCodeTab();
        if (codeTab == null || codeTab.getOpenFile() == null) {
            return;
        }
        String fullPath = codeTab.getOpenFile().fullPath();
        owner.tabManager().selectTreeNodeByPath(fullPath);
    }

    /** 历史前进和后退不重复压栈. */
    private void restore(WorkspaceView view, TabPane pane, FileTreeNode node) {
        var location = view.navigationService().currentLocation();
        long request = generation;
        owner.classTabOpener().openClassAt(node, view.workspace(), pane, owner.currentEngine(),
                owner.lineNumbersEnabled(), tab -> {
                    if (request == generation && location != null && location.line() > 0) {
                        tab.revealPosition(location.line(), location.column());
                    }
                });
    }

    /** 搜索与用法双击等待源码就绪, 不轮询占位标签. */
    public void openClassByPath(WorkspaceView view, String fullPath, int lineNumber) {
        FileTreeNode node = view.workspace().findNodeByPath(fullPath);
        if (node != null) {
            long request = ++generation;
            owner.classTabOpener().openClassAt(node, view.workspace(), view.codeTabPane(),
                    owner.currentEngine(), owner.lineNumbersEnabled(), tab -> {
                        if (request == generation && lineNumber > 0 && owner.tabManager().isWorkspaceActive(view)) {
                            tab.revealLine(lineNumber);
                        }
                    });
        }
    }
}
