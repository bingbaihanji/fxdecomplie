package com.bingbaihanji.soka.service.navigation;

import com.bingbaihanji.soka.model.search.UsageResult;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.rename.JavaSourceScanner;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.CompoundAssignmentTree;
import com.sun.source.tree.UnaryTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.io.StringWriter;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/** 在后台对显示源码做语义分析. 仅 parse/analyze, 不执行注解处理器, 不生成 class. */
public final class JavaSymbolResolver {
    private static final Logger log = LoggerFactory.getLogger(JavaSymbolResolver.class);
    private static final List<String> OPTIONS = List.of("-proc:none", "-implicit:none", "-Xlint:none");

    private JavaSymbolResolver() {
        throw new AssertionError("utility class");
    }

    /** owner 为二进制内部名. 空 name 表示类型, 方法与字段通过 JVM 描述符区分. */
    public record Symbol(String owner, String name, String descriptor) {
        /** 构造可直接交给用法查找的查询. */
        public String query() {
            return name.isEmpty() ? owner : owner + "#" + name + (descriptor.startsWith("(") ? "" : ":") + descriptor;
        }
    }

    /** 行从 1 开始, 列从 0 开始, 偏移为 UTF-16, end 不包含在声明范围内. */
    public record Declaration(int line, int column, int start, int end, int endLine) { }

    /** 局部符号只有本地声明, 外部符号只有 JVM 标识. */
    public record Target(Symbol symbol, Declaration local, boolean atDeclaration, List<Symbol> candidates) {
        public Target {
            candidates = List.copyOf(candidates);
        }

        public Target(Symbol symbol, Declaration local, boolean atDeclaration) {
            this(symbol, local, atDeclaration, List.of());
        }
    }

    /** 按点击位置解析引用. null 表示无可用编译器或分析失败, 空目标表示不应按文本猜测. */
    public static Target resolve(String source, WorkspaceIndex index, int line, int column) {
        return resolve(source, index, line, column, null);
    }

    /** 使用重命名后的显示源码定位, 返回原始 JVM 标识. */
    public static Target resolve(String source, WorkspaceIndex index, int line, int column, String workspaceHash) {
        return analyze(source, index, line, column, null, workspaceHash, null, false);
    }

    /** 在目标页按精确签名定位声明, 同时供 MCP 切片使用. */
    public static Declaration declaration(String source, WorkspaceIndex index, Symbol symbol) {
        return declaration(source, index, symbol, null);
    }

    /** 支持项目级别重命名. */
    public static Declaration declaration(String source, WorkspaceIndex index, Symbol symbol, String workspaceHash) {
        Target target = analyze(source, index, -1, -1, symbol, workspaceHash, null, false);
        return target == null ? null : target.local();
    }

    /** 在后台按 EnclosingMethod 和 InnerClasses 查找源码所在类. 不把合法的含 $ 顶层类当成内部类. */
    public static String sourcePath(WorkspaceIndex index, String classPath) {
        var entry = index.findClass(classPath);
        var seen = new HashSet<String>();
        String result = classPath;
        while (entry != null && entry.dexInfo() == null && entry.internalName().contains("$")
                && seen.add(entry.internalName()) && !Thread.currentThread().isInterrupted()) {
            byte[] bytes = entry.readBytes();
            if (bytes == null) {
                break;
            }
            try {
                var reader = new ClassReader(bytes);
                var enclosing = new ClassVisitor(Opcodes.ASM9) {
                    private String parent;

                    @Override
                    public void visitOuterClass(String owner, String name, String descriptor) {
                        parent = owner;
                    }

                    @Override
                    public void visitInnerClass(String name, String outerName, String innerName, int access) {
                        if (outerName != null && name.equals(reader.getClassName())) {
                            parent = outerName;
                        }
                    }
                };
                reader.accept(enclosing, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                if (enclosing.parent == null || !entry.internalName().startsWith(enclosing.parent + "$")) {
                    break;
                }
                entry = index.findClass(enclosing.parent);
                if (entry != null) {
                    result = entry.fullPath();
                }
            } catch (RuntimeException ex) {
                log.debug("读取内部类归属失败: {}", result, ex);
                break;
            }
        }
        return result;
    }

    /** 按包含成员和指令序号映射到当前源码. atDeclaration 表示仅能定位包含成员. */
    public static Target usage(String source, WorkspaceIndex index, UsageResult usage, String workspaceHash) {
        var site = usage.site();
        if (site == null || site.caller() == null) {
            return null;
        }
        var caller = site.caller();
        var symbol = new Symbol(caller.owner(), caller.name(), caller.descriptor());
        return analyze(source, index, -1, -1, symbol, workspaceHash, site, false);
    }

    /**
     * 按显示源码范围定位最内层方法, 包括声明, 方法体空白和静态初始化块.
     * 仅此入口在缺少依赖时保留 L?简单名; 占位符, 必须与实际类文件核对唯一签名后才能跳转.
     */
    public static Target enclosingMethod(String source, WorkspaceIndex index, int line, int column,
                                         String workspaceHash) {
        return analyze(source, index, line, column, null, workspaceHash, null, true);
    }

    /** 从 Java 光标或 Smali 的原始方法签名解析当前方法及语句, 只运行一次 javac. */
    public static JavaFlowSource flowSource(String source, WorkspaceIndex index, int line, int column,
                                             String workspaceHash, Symbol wanted) {
        var points = new ArrayList<JavaFlowSource.Point>();
        var target = analyze(source, index, line, column, wanted, workspaceHash, null, wanted == null, points);
        return new JavaFlowSource(target, List.copyOf(points));
    }

    /** 每次请求独占编译上下文, 不跨工作区保留符号或字节码. */
    private static Target analyze(String source, WorkspaceIndex index, int line, int column,
                                  Symbol wanted, String workspaceHash, UsageResult.Site site,
                                  boolean enclosing) {
        return analyze(source, index, line, column, wanted, workspaceHash, site, enclosing, null);
    }

    // 只为 CFG 收集目标方法的语句位置, 普通导航不创建额外列表.
    private static Target analyze(String source, WorkspaceIndex index, int line, int column,
                                  Symbol wanted, String workspaceHash, UsageResult.Site site,
                                  boolean enclosing, List<JavaFlowSource.Point> points) {
        if (source == null || source.isBlank() || Thread.currentThread().isInterrupted()) {
            return null;
        }
        String masked = enclosing ? source : JavaSourceScanner.maskCommentsAndStrings(source);
        int offset = wanted == null ? sourceOffset(masked, line, column, enclosing) : -1;
        if (wanted == null && offset < 0) {
            return new Target(null, null, false);
        }
        try {
            var compiler = ToolProvider.getSystemJavaCompiler();
            if (compiler == null) {
                return null;
            }
            var diagnostics = new DiagnosticCollector<JavaFileObject>();
            var input = new SimpleJavaFileObject(URI.create("mem:///Source.java"), JavaFileObject.Kind.SOURCE) {
                @Override
                public CharSequence getCharContent(boolean ignoreErrors) {
                    return source;
                }

                @Override
                public boolean isNameCompatible(String name, Kind kind) {
                    return kind == Kind.SOURCE;
                }
            };
            try (var manager = compiler.getStandardFileManager(diagnostics, Locale.ROOT, null)) {
                var names = new NavigationNames(workspaceHash);
                var files = new WorkspaceJavaFiles(manager, index == null ? WorkspaceIndex.EMPTY : index, names);
                var task = (JavacTask) compiler.getTask(new StringWriter(), files, diagnostics, OPTIONS, null,
                        List.of(input));
                var unit = task.parse().iterator().next();
                if (Thread.currentThread().isInterrupted()) {
                    return null;
                }
                task.analyze();
                var scanner = new Scanner(task, unit, masked, offset, wanted, names);
                if (points != null) {
                    Target target;
                    if (enclosing) {
                        target = scanner.enclosingMethod();
                    } else {
                        scanner.scan(unit, null);
                        target = scanner.result();
                    }
                    if (target != null && target.local() != null && scanner.matchPath != null) {
                        JavaFlowSource.collect(unit, scanner.trees, scanner.matchPath.getLeaf(), points);
                    }
                    return target;
                }
                if (enclosing) {
                    return scanner.enclosingMethod();
                }
                scanner.scan(unit, null);
                if (wanted == null && diagnostics.getDiagnostics().stream().anyMatch(d ->
                        d.getCode().contains("ambiguous") && d.getStartPosition() <= offset
                                && offset < d.getEndPosition())) {
                    return scanner.ambiguous(index);
                }
                return site == null ? scanner.result() : scanner.usage(site, diagnostics);
            }
        } catch (IOException | RuntimeException | LinkageError | StackOverflowError ex) {
            log.debug("源码符号分析不可用", ex);
            return null;
        }
    }

    /** 按编辑器字符偏移而非 javac 的 tab 展开列号定位. */
    private static int sourceOffset(String source, int line, int column, boolean enclosing) {
        if (line < 1 || column < 0) {
            return -1;
        }
        int start = 0;
        for (int i = 1; i < line; i++) {
            start = source.indexOf('\n', start) + 1;
            if (start == 0) {
                return -1;
            }
        }
        if (column > source.length() - start) {
            return -1;
        }
        int pos = start + column;
        if (enclosing) {
            int end = source.indexOf('\n', start);
            if (end < 0) {
                end = source.length();
            }
            if (pos > end) {
                return -1;
            }
            // 缩进处归到本行首个非空字符, 行尾光标归到最后一个字符.
            while (pos < end && Character.isWhitespace(source.charAt(pos))) {
                pos++;
            }
            return pos == end && pos > start ? pos - 1 : pos;
        }
        if (pos == source.length() || !Character.isJavaIdentifierPart(source.charAt(pos))) {
            pos--;
        }
        int lineEnd = source.indexOf('\n', start);
        return pos >= start && (lineEnd < 0 || pos < lineEnd)
                && Character.isJavaIdentifierPart(source.charAt(pos)) ? pos : -1;
    }

    /** 引用使用 javac 绑定的 Element, 声明只在自身头部查找标识符. */
    private static final class Scanner extends TreePathScanner<Void, Void> {
        private final JavacTask task;
        private final CompilationUnitTree unit;
        private final Trees trees;
        private final String source;
        private final int offset;
        private final Symbol wanted;
        private final NavigationNames names;
        private Element selected;
        private Declaration match;
        private boolean duplicate;
        // 只对命中方法的 AST 做第二次遍历, 不跨请求保存 javac 对象.
        private TreePath matchPath;
        private TypeElement receiverType;
        private int argumentCount = -1;

        Scanner(JavacTask task, CompilationUnitTree unit, String source, int offset, Symbol wanted,
                NavigationNames names) {
            this.task = task;
            this.unit = unit;
            this.trees = Trees.instance(task);
            this.source = source;
            this.offset = offset;
            this.wanted = wanted;
            this.names = names;
        }

        // 只遍历包含点击点的分支, 不把方法体内的调用误当成所属方法.
        private Target enclosingMethod() {
            new TreePathScanner<Void, Void>() {
                // 进入内部类时丢弃外层方法, 避免点击内部类字段时误选外层.
                @Override
                public Void scan(Tree tree, Void unused) {
                    if (tree == null || offset < start(tree) || offset >= end(tree)
                            || Thread.currentThread().isInterrupted()) {
                        return null;
                    }
                    if (tree instanceof ClassTree) {
                        matchPath = null;
                    } else if (tree instanceof MethodTree || tree instanceof BlockTree block && block.isStatic()) {
                        matchPath = new TreePath(getCurrentPath(), tree);
                    }
                    return super.scan(tree, unused);
                }
            }.scan(unit, null);
            if (matchPath == null) {
                return new Target(null, null, false);
            }
            Tree tree = matchPath.getLeaf();
            Symbol method = null;
            if (tree instanceof BlockTree && trees.getElement(matchPath.getParentPath()) instanceof TypeElement type) {
                method = new Symbol(internalName(type), "<clinit>", "()V");
            } else if (trees.getElement(matchPath) instanceof ExecutableElement element) {
                method = symbol(element);
            }
            return new Target(names.original(method), position(start(tree), start(tree), end(tree)), true);
        }

        /** javac 报告歧义时可能仍会返回首个 Element. 只展示同名候选, 不直接使用该绑定. */
        Target ambiguous(WorkspaceIndex index) {
            List<Symbol> candidates = List.of();
            if (selected instanceof ExecutableElement method && method.getEnclosingElement() instanceof TypeElement type) {
                var receiver = receiverType == null ? type : receiverType;
                candidates = task.getElements().getAllMembers(receiver).stream()
                        .filter(e -> e instanceof ExecutableElement && e.getSimpleName().equals(method.getSimpleName()))
                        .filter(e -> acceptsArity((ExecutableElement) e))
                        .map(this::symbol).map(names::original).filter(Objects::nonNull)
                        .filter(s -> !s.descriptor().contains("?"))
                        .distinct().toList();
            } else if (index != null) {
                int start = offset;
                int end = offset + 1;
                while (start > 0 && Character.isJavaIdentifierPart(source.charAt(start - 1))) {
                    start--;
                }
                while (end < source.length() && Character.isJavaIdentifierPart(source.charAt(end))) {
                    end++;
                }
                String token = source.substring(start, end);
                candidates = index.classes().stream().filter(c -> token.equals(c.simpleName()))
                        .map(c -> new Symbol(c.internalName(), "", "")).distinct().toList();
            }
            return new Target(null, null, false, candidates);
        }

        // 歧义候选排除参数数量不可能匹配的重载, 保留可变参数.
        private boolean acceptsArity(ExecutableElement method) {
            int size = method.getParameters().size();
            return argumentCount < 0 || size == argumentCount || method.isVarArgs() && argumentCount >= size - 1;
        }

        // 合成桥接, 表达式折叠和缺失依赖可能破坏一一对应, 此时只返回方法声明.
        private Target usage(UsageResult.Site site, DiagnosticCollector<JavaFileObject> diagnostics) {
            if (duplicate || match == null) {
                return null;
            }
            var ref = site.reference();
            if (ref != null && matchPath != null) {
                var expected = new Symbol(ref.owner(), ref.name(), ref.descriptor());
                var references = new References(expected);
                references.scan(matchPath, null);
                if (references.locations.size() == site.count() && site.occurrence() >= 0
                        && site.occurrence() < site.count()) {
                    var position = references.locations.get(site.occurrence());
                    boolean ambiguous = diagnostics.getDiagnostics().stream().anyMatch(d ->
                            d.getCode().contains("ambiguous") && d.getStartPosition() <= position.start()
                                    && position.start() < d.getEndPosition());
                    if (!ambiguous) {
                        return new Target(expected, position, false);
                    }
                }
            }
            return new Target(wanted, match, true);
        }

        /** 按 Java 求值顺序对齐指令, 嵌套调用先处理参数, 简单字段赋值最后处理写操作. */
        private final class References extends TreePathScanner<Void, Void> {
            private final Symbol expected;
            private final List<Declaration> locations = new ArrayList<>();

            References(Symbol expected) {
                this.expected = expected;
            }

            // 排除内部类和 lambda 独立生成的方法体.
            @Override
            public Void visitClass(ClassTree tree, Void unused) {
                return null;
            }

            @Override
            public Void visitLambdaExpression(com.sun.source.tree.LambdaExpressionTree tree, Void unused) {
                return null;
            }

            @Override
            public Void visitMethod(MethodTree tree, Void unused) {
                return scan(tree.getBody(), unused);
            }

            @Override
            public Void visitAssignment(AssignmentTree tree, Void unused) {
                var variable = tree.getVariable();
                if (variable instanceof MemberSelectTree member) {
                    var receiver = new References(expected);
                    var left = new TreePath(getCurrentPath(), variable);
                    receiver.scan(new TreePath(left, member.getExpression()), unused);
                    locations.addAll(receiver.locations);
                } else if (!(variable instanceof IdentifierTree)) {
                    return super.visitAssignment(tree, unused);
                }
                scan(tree.getExpression(), unused);
                add(new TreePath(getCurrentPath(), variable), variable);
                return null;
            }

            // 复合赋值和自增自减只有一个源码标识符, 但对应读写两条字段指令.
            @Override
            public Void visitCompoundAssignment(CompoundAssignmentTree tree, Void unused) {
                super.visitCompoundAssignment(tree, unused);
                addWrite(tree.getVariable());
                return null;
            }

            @Override
            public Void visitUnary(UnaryTree tree, Void unused) {
                super.visitUnary(tree, unused);
                switch (tree.getKind()) {
                    case PREFIX_INCREMENT, PREFIX_DECREMENT, POSTFIX_INCREMENT, POSTFIX_DECREMENT ->
                            addWrite(tree.getExpression());
                    default -> { /* 其它一元运算不写字段. */ }
                }
                return null;
            }

            // 数组元素写入不等于字段写入.
            private void addWrite(Tree variable) {
                if (variable instanceof IdentifierTree || variable instanceof MemberSelectTree) {
                    add(new TreePath(getCurrentPath(), variable), variable);
                }
            }

            @Override
            public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
                super.visitMethodInvocation(tree, unused);
                add(getCurrentPath(), tree.getMethodSelect());
                return null;
            }

            @Override
            public Void visitNewClass(NewClassTree tree, Void unused) {
                super.visitNewClass(tree, unused);
                Tree id = tree.getIdentifier();
                add(getCurrentPath(), id instanceof ParameterizedTypeTree t ? t.getType() : id);
                return null;
            }

            @Override
            public Void visitMemberReference(MemberReferenceTree tree, Void unused) {
                super.visitMemberReference(tree, unused);
                add(getCurrentPath(), tree);
                return null;
            }

            @Override
            public Void visitIdentifier(IdentifierTree tree, Void unused) {
                if (!expected.descriptor().startsWith("(")) {
                    add(getCurrentPath(), tree);
                }
                return null;
            }

            @Override
            public Void visitMemberSelect(MemberSelectTree tree, Void unused) {
                super.visitMemberSelect(tree, unused);
                if (!expected.descriptor().startsWith("(")) {
                    add(getCurrentPath(), tree);
                }
                return null;
            }

            // 只使用有真实源码范围的树, 不计 javac 注入的隐式 super 调用.
            private void add(TreePath path, Tree token) {
                int end = end(token);
                int at = start(token);
                if (at < 0 || end <= at || end > source.length()) {
                    return;
                }
                Element element = trees.getElement(path);
                if (element == null || !expected.equals(names.original(symbol(element)))) {
                    return;
                }
                if (token instanceof MemberSelectTree member) {
                    at = end - member.getIdentifier().length();
                } else if (token instanceof MemberReferenceTree reference) {
                    at = end - (reference.getMode() == MemberReferenceTree.ReferenceMode.NEW
                            ? 3 : reference.getName().length());
                }
                locations.add(position(at, at, end));
            }
        }

        /** 无显式默认构造器时定位到类声明. */
        Target result() {
            if (wanted != null) {
                return new Target(wanted, duplicate ? null : match, false);
            }
            if (selected == null) {
                return new Target(null, null, false);
            }
            Declaration local = declarationOf(selected);
            if (local == null && selected.getKind() == ElementKind.CONSTRUCTOR) {
                local = declarationOf(selected.getEnclosingElement());
            }
            Symbol symbol = symbol(selected);
            if (symbol != null && symbol.descriptor().contains("?")) {
                symbol = null;
            }
            return new Target(names.original(symbol), local, match != null);
        }

        private Declaration declarationOf(Element element) {
            TreePath path = trees.getPath(element);
            return path == null ? null : location(path.getLeaf(), element);
        }

        @Override
        public Void scan(Tree tree, Void unused) {
            if (tree == null || Thread.currentThread().isInterrupted()) {
                return null;
            }
            int start = start(tree);
            int end = end(tree);
            if (wanted != null && tree instanceof BlockTree block && !block.isStatic()
                    && !wanted.owner().contains("$")) {
                return null;
            }
            if (wanted == null && (offset < start || offset >= end)) {
                return null;
            }
            if (tree instanceof BlockTree block && block.isStatic() && wanted != null
                    && wanted.name().equals("<clinit>") && wanted.descriptor().equals("()V")
                    && trees.getElement(getCurrentPath()) instanceof TypeElement type
                    && names.map(wanted.owner()).equals(internalName(type))) {
                duplicate |= match != null;
                match = location(tree, type);
                matchPath = new TreePath(getCurrentPath(), tree);
            }
            if (tree instanceof ClassTree || tree instanceof MethodTree || tree instanceof VariableTree) {
                Element element = trees.getElement(new TreePath(getCurrentPath(), tree));
                if (element != null && (wanted == null || wanted.equals(names.original(symbol(element))))) {
                    Declaration location = location(tree, element);
                    if (location != null) {
                        if (wanted != null) {
                            duplicate |= match != null;
                            match = location;
                            matchPath = new TreePath(getCurrentPath(), tree);
                        } else if (isNameAt(location, element)) {
                            selected = element;
                            match = location;
                        }
                    }
                }
            }
            return super.scan(tree, unused);
        }

        /** 精确判断点击是否位于声明的名称上而非类型或参数上. */
        private boolean isNameAt(Declaration location, Element element) {
            int nameStart = (int) unit.getLineMap().getStartPosition(location.line()) + location.column();
            return offset >= nameStart && offset < nameStart + displayName(element).length();
        }

        @Override
        public Void visitIdentifier(IdentifierTree tree, Void unused) {
            if (wanted == null) {
                select(tree.getName().toString());
            }
            return null;
        }

        @Override
        public Void visitMemberSelect(MemberSelectTree tree, Void unused) {
            if (wanted == null && offset >= end(tree) - tree.getIdentifier().length()) {
                select(tree.getIdentifier().toString());
            }
            return super.visitMemberSelect(tree, unused);
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree tree, Void unused) {
            if (wanted == null && offset >= end(tree) - tree.getName().length()) {
                selected = trees.getElement(getCurrentPath());
            }
            return super.visitMemberReference(tree, unused);
        }

        /** new T(...) 选择构造器, this/super 作为接收者时选择类型. */
        private void select(String name) {
            TreePath path = getCurrentPath();
            if (path.getParentPath().getLeaf() instanceof ParameterizedTypeTree type
                    && type.getType() == path.getLeaf()) {
                path = path.getParentPath();
            }
            TreePath parent = path.getParentPath();
            if (parent.getLeaf() instanceof NewClassTree ctor && ctor.getIdentifier() == path.getLeaf()) {
                argumentCount = ctor.getArguments().size();
                // 匿名类的构造器由编译器生成, 点击显式类型应导航到基类或接口.
                selected = trees.getElement(ctor.getClassBody() == null ? parent : path);
                return;
            }
            if (parent.getLeaf() instanceof MethodInvocationTree invocation
                    && invocation.getMethodSelect() == path.getLeaf()) {
                argumentCount = invocation.getArguments().size();
                if (path.getLeaf() instanceof MemberSelectTree member) {
                    var mirror = trees.getTypeMirror(new TreePath(path, member.getExpression()));
                    if (mirror instanceof DeclaredType type && type.asElement() instanceof TypeElement receiver) {
                        receiverType = receiver;
                    }
                } else {
                    receiverType = trees.getScope(path).getEnclosingClass();
                }
            }
            selected = trees.getElement(getCurrentPath());
            if ((name.equals("this") || name.equals("super")) && !(selected instanceof ExecutableElement)) {
                selected = task.getTypes().asElement(trees.getTypeMirror(getCurrentPath()));
            }
        }

        private int start(Tree tree) {
            return (int) trees.getSourcePositions().getStartPosition(unit, tree);
        }

        private int end(Tree tree) {
            return (int) trees.getSourcePositions().getEndPosition(unit, tree);
        }

        private String displayName(Element element) {
            return (element.getKind() == ElementKind.CONSTRUCTOR ? element.getEnclosingElement() : element)
                    .getSimpleName().toString();
        }

        /** 范围由 AST 给定, 不按行数或花括号猜测方法边界. */
        private Declaration location(Tree tree, Element element) {
            int start = start(tree);
            int end = end(tree);
            if (start < 0 || end <= start || end > source.length()) {
                return null;
            }
            int limit = end;
            int from = start;
            String name = displayName(element);
            String prefix = "(?<!\\p{javaJavaIdentifierPart})";
            String suffix = "(?!\\p{javaJavaIdentifierPart})";
            if (tree instanceof MethodTree method) {
                suffix = "(?=\\s*\\()";
                if (method.getReturnType() != null && end(method.getReturnType()) > start) {
                    from = end(method.getReturnType());
                }
                if (method.getBody() != null) {
                    limit = start(method.getBody());
                }
            } else if (tree instanceof ClassTree && name.isEmpty()) {
                return position(start, start, end);
            } else if (tree instanceof ClassTree) {
                prefix = "(?:class|interface|enum|record)\\s+(";
                suffix = ")" + suffix;
            } else if (tree instanceof VariableTree variable && variable.getInitializer() != null) {
                limit = start(variable.getInitializer());
            } else if (tree instanceof BlockTree) {
                name = "static";
            }
            if (name.isEmpty() || limit < from) {
                return null;
            }
            var matcher = Pattern.compile(prefix + Pattern.quote(name) + suffix).matcher(source).region(from, limit);
            int at = -1;
            while (matcher.find()) {
                at = matcher.start(tree instanceof ClassTree ? 1 : 0);
                if (!(tree instanceof VariableTree)) {
                    break;
                }
            }
            if (at < 0) {
                return null;
            }
            return position(at, start, end);
        }

        // 行号从 1 开始, 列按 UTF-16 偏移计数.
        private Declaration position(int at, int start, int end) {
            var map = unit.getLineMap();
            int line = (int) map.getLineNumber(at);
            return new Declaration(line, at - (int) map.getStartPosition(line), start, end,
                    (int) map.getLineNumber(end - 1));
        }

        /** 局部变量不生成跨类查询, 避免同名字段混入结果. */
        private Symbol symbol(Element element) {
            if (element instanceof TypeElement type) {
                return type.asType().getKind() == TypeKind.ERROR ? null
                        : new Symbol(internalName(type), "", "");
            }
            if (!(element.getEnclosingElement() instanceof TypeElement owner)) {
                return null;
            }
            String name = element.getSimpleName().toString();
            if (element instanceof ExecutableElement method) {
                var descriptor = new StringBuilder("(");
                // 源码构造器签名不含外部实例及枚举的名称和序号.
                if (method.getKind() == ElementKind.CONSTRUCTOR) {
                    if (owner.getKind() == ElementKind.ENUM) {
                        descriptor.append("Ljava/lang/String;I");
                    } else if (owner.getNestingKind() == NestingKind.MEMBER
                            && !owner.getModifiers().contains(Modifier.STATIC)
                            && owner.getEnclosingElement() instanceof TypeElement enclosing) {
                        descriptor.append(descriptor(enclosing.asType()));
                    }
                }
                for (var parameter : method.getParameters()) {
                    descriptor.append(descriptor(parameter.asType()));
                }
                descriptor.append(')').append(descriptor(method.getReturnType()));
                return new Symbol(internalName(owner), name, descriptor.toString());
            }
            return element.getKind().isField() ? new Symbol(internalName(owner), name, descriptor(element.asType()))
                    : null;
        }

        private String internalName(TypeElement type) {
            return task.getElements().getBinaryName(type).toString().replace('.', '/');
        }

        /** 泛型按擦除后的 JVM 类型匹配, 可变参数视为数组. */
        private String descriptor(TypeMirror mirror) {
            var type = task.getTypes().erasure(mirror);
            return switch (type.getKind()) {
                case VOID -> "V";
                case BOOLEAN -> "Z";
                case BYTE -> "B";
                case CHAR -> "C";
                case DOUBLE -> "D";
                case FLOAT -> "F";
                case INT -> "I";
                case LONG -> "J";
                case SHORT -> "S";
                // 只有所属方法查询在未设置目标符号时保留 matchPath.
                case ERROR -> wanted == null && matchPath != null
                        ? "L?" + ((DeclaredType) type).asElement().getSimpleName() + ";" : "?";
                case ARRAY -> "[" + descriptor(((ArrayType) type).getComponentType());
                case DECLARED -> "L" + internalName((TypeElement) ((DeclaredType) type).asElement()) + ";";
                default -> "?";
            };
        }
    }
}
