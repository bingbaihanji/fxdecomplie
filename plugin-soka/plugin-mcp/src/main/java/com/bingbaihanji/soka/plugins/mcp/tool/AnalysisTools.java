package com.bingbaihanji.soka.plugins.mcp.tool;

import com.bingbaihanji.soka.model.workspace.ClassIndexEntry;
import com.bingbaihanji.soka.model.comment.CommentScope;
import com.bingbaihanji.soka.model.search.SearchOptions;
import com.bingbaihanji.soka.model.search.UsageResult;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.model.reference.InheritanceReferenceGroup;
import com.bingbaihanji.soka.model.reference.InheritanceReferenceNode;
import com.bingbaihanji.soka.model.reference.InheritanceReferenceTree;
import com.bingbaihanji.soka.rename.RenameService;
import com.bingbaihanji.soka.service.search.UsageSearchService;
import com.bingbaihanji.soka.bytecode.ClassFileParser;
import com.bingbaihanji.soka.service.decompile.ClassSourceRequest;
import com.bingbaihanji.soka.service.decompile.ClassSourceResult;
import com.bingbaihanji.soka.service.navigation.ImplementationSearch;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver.Symbol;
import com.bingbaihanji.soka.service.workspace.WorkspaceIndexService;
import com.bingbaihanji.soka.service.reference.InheritanceReferenceIndexService;
import com.bingbaihanji.soka.service.reference.InheritanceReferenceService;
import com.bingbaihanji.soka.service.workspace.WorkspaceSession;
import com.bingbaihanji.soka.api.util.ClassNameUtil;
import com.bingbaihanji.soka.service.archive.WorkspaceByteReader;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 分析类 MCP 工具:继承,用法,符号/字节码/资源搜索.
 *
 * @author bingbaihanji
 */
public final class AnalysisTools {

    private AnalysisTools() {
        throw new AssertionError("utility class");
    }

    public static List<McpToolDefinition> definitions() {
        return List.of(inheritance(), findUsages(), searchSymbols(), resolveSymbol(), implementations(), methodCalls());
    }

    /** 与编辑器共享坐标和符号绑定, 输出可直接用于 find_usages 的查询. */
    private static McpToolDefinition resolveSymbol() {
        var schema = Map.<String, Object>of("type", "object", "properties", Map.of(
                "workspaceId", Map.of("type", "string"), "class", Map.of("type", "string"),
                "engine", Map.of("type", "string"), "line", Map.of("type", "integer", "minimum", 1),
                "column", Map.of("type", "integer", "minimum", 0),
                "options", Map.of("type", "object", "additionalProperties", Map.of("type", "string")),
                "includeComments", Map.of("type", "boolean"), "applyRenames", Map.of("type", "boolean")),
                "required", List.of("class", "line", "column"), "additionalProperties", false);
        return new McpToolDefinition("resolve_symbol",
                "Resolve a get_class_source position (1-based line, 0-based UTF-16 column) using the same options.",
                schema, (context, args) -> {
                    var resolved = ClassResolver.resolve(context, args);
                    var workspace = resolved.workspace();
                    int line = McpArgs.intValue(args, "line", 0, 1, Integer.MAX_VALUE);
                    int column = McpArgs.intValue(args, "column", -1, 0, Integer.MAX_VALUE);
                    var index = awaitIndex(workspace, 15);
                    var engine = ClassTools.parseEngine(args, context.config().decompiler().defaultEngine());
                    var result = context.classSource().load(new ClassSourceRequest(workspace, resolved.fullPath(),
                            ClassTools.sourceBytes(resolved, engine), engine, McpArgs.stringMap(args, "options"),
                            McpArgs.booleanValue(args, "includeComments", true),
                            McpArgs.booleanValue(args, "applyRenames", true), 30, () -> !workspace.isClosed()));
                    if (result.failure()) {
                        return McpToolResult.error("DECOMPILE_FAILED", "Source unavailable",
                                Map.of("engine", result.engine().name()));
                    }
                    var target = JavaSymbolResolver.resolve(result.sourceCode(), index, line, column,
                            McpArgs.booleanValue(args, "applyRenames", true) ? result.workspaceHash() : null);
                    if (target != null && !target.candidates().isEmpty()) {
                        return McpToolResult.error("AMBIGUOUS_SYMBOL", "Ambiguous reference",
                                Map.of("candidates", target.candidates().stream().limit(200).map(Symbol::query).toList()));
                    }
                    if (target == null || target.symbol() == null && target.local() == null) {
                        return McpToolResult.error("SYMBOL_NOT_RESOLVED", "No unique symbol at position",
                                Map.of("line", line, "column", column));
                    }
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("engine", result.engine().name());
                    data.put("requestedEngine", engine.name());
                    data.put("fallback", result.fallback());
                    data.put("inputFormat", result.nativeDex() ? "dex" : "class");
                    data.put("atDeclaration", target.atDeclaration());
                    if (target.symbol() != null) {
                        Symbol symbol = target.symbol();
                        data.put("owner", symbol.owner());
                        data.put("name", symbol.name());
                        data.put("descriptor", symbol.descriptor());
                        data.put("target", symbol.query());
                        var entry = index.findClass(symbol.owner());
                        if (entry != null) {
                            data.put("fullPath", entry.fullPath());
                        }
                    }
                    if (target.local() != null) {
                        data.put("fullPath", resolved.fullPath());
                        data.put("line", target.local().line());
                        data.put("column", target.local().column());
                    }
                    return McpToolResult.ok(data);
                });
    }

    /** 查询单个方法的出站调用, 入站引用继续由 find_usages 提供. */
    private static McpToolDefinition methodCalls() {
        var schema = Map.<String, Object>of("type", "object", "properties", Map.of(
                "workspaceId", Map.of("type", "string"), "class", Map.of("type", "string"),
                "method", Map.of("type", "string", "description", "Method name or name+descriptor"),
                "compact", Map.of("type", "boolean", "description", "Page unique target signatures only"),
                "offset", Map.of("type", "integer", "minimum", 0),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 500)),
                "required", List.of("class", "method"), "additionalProperties", false);
        return new McpToolDefinition("get_method_calls",
                "Return outgoing bytecode calls and invokedynamic argument handles. Lines are original debug lines.",
                schema, (context, args) -> {
                    var resolved = ClassResolver.resolve(context, args);
                    byte[] bytes = readBytes(resolved);
                    var metadata = ClassFileParser.tryParse(bytes).orElseThrow(() ->
                            new McpToolException("INVALID_CLASS", "Unable to parse class metadata", Map.of()));
                    var match = JavaMethodExtractor.resolve(metadata, McpArgs.requireString(args, "method"));
                    var caller = new Symbol(metadata.internalName(), match.name(), match.descriptor());
                    int offset = McpArgs.intValue(args, "offset", 0, 0, Integer.MAX_VALUE);
                    int limit = McpArgs.intValue(args, "limit", 100, 1, 500);
                    var calls = UsageSearchService.calls(bytes, caller);
                    if (McpArgs.booleanValue(args, "compact", false)) {
                        // 按首次调用顺序去重后分页, 不改变原有逐调用点模式的总数和游标.
                        var targets = callTargets(calls);
                        var items = compactPage(targets, offset, limit, 16_000);
                        if (items.isEmpty() && offset < targets.size()) {
                            return McpToolResult.error("RESULT_TOO_LARGE", "Call exceeds page budget", Map.of());
                        }
                        return page(caller, items, offset, limit, targets.size(), offset + items.size());
                    }
                    int total = calls.size();
                    int end = (int) Math.min(total, (long) offset + limit);
                    var items = calls.subList(Math.min(offset, total), end).stream()
                            .map(site -> Map.of("target", site.callee().query(), "kind", site.kind(),
                                    "lineNumber", site.line())).toList();
                    return page(caller, items, offset, limit, total, end);
                });
    }

    // 先按符号去重, 避免对重复调用反复拼接完整描述符.
    static List<Symbol> callTargets(List<UsageSearchService.CallSite> calls) {
        return calls.stream().map(UsageSearchService.CallSite::callee).distinct().toList();
    }

    // 紧凑页只返回完整签名, 以实际条目数推进游标.
    static List<String> compactPage(List<Symbol> targets, int offset, int limit, int remaining) {
        List<String> items = new ArrayList<>();
        for (int i = offset; i < targets.size() && items.size() < limit; i++) {
            String query = targets.get(i).query();
            if (query.length() > remaining) {
                break;
            }
            items.add(query);
            remaining -= query.length();
        }
        return items;
    }

    /** 传递子类型及指定方法的精确实现声明. */
    private static McpToolDefinition implementations() {
        var schema = Map.<String, Object>of("type", "object", "properties", Map.of(
                "workspaceId", Map.of("type", "string"), "class", Map.of("type", "string"),
                "method", Map.of("type", "string", "description", "Optional name or name+descriptor"),
                "offset", Map.of("type", "integer", "minimum", 0),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 500)),
                "required", List.of("class"), "additionalProperties", false);
        return new McpToolDefinition("find_implementations",
                "List workspace subtypes or concrete overrides of a JVM method, including indirect descendants.",
                schema, (context, args) -> {
                    var resolved = ClassResolver.resolve(context, args);
                    String method = McpArgs.optionalString(args, "method", "");
                    Symbol target = new Symbol(resolved.internalName(), "", "");
                    if (!method.isEmpty()) {
                        var metadata = ClassFileParser.tryParse(readBytes(resolved)).orElse(null);
                        var match = JavaMethodExtractor.resolve(metadata, method);
                        target = new Symbol(resolved.internalName(), match.name(), match.descriptor());
                    }
                    int offset = McpArgs.intValue(args, "offset", 0, 0, Integer.MAX_VALUE);
                    int limit = McpArgs.intValue(args, "limit", 100, 1, 500);
                    var matches = ImplementationSearch.find(awaitIndex(resolved.workspace(), 15), target);
                    int total = matches.size();
                    int end = (int) Math.min(total, (long) offset + limit);
                    var items = matches.subList(Math.min(offset, total), end).stream().map(Symbol::query).toList();
                    return page(target, items, offset, limit, total, end);
                });
    }

    /** 统一符号关系列表的分页信封. */
    private static McpToolResult page(Symbol target, List<?> items, int offset, int limit, int total, int end) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("target", target.query());
        data.put("items", items);
        data.put("total", total);
        data.put("offset", offset);
        data.put("limit", limit);
        data.put("hasMore", end < total);
        data.put("nextOffset", end < total ? end : null);
        return McpToolResult.ok(data);
    }

    private static McpToolDefinition inheritance() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of(
                "workspaceId", Map.of("type", "string"),
                "class", Map.of("type", "string"),
                "maxNodes", Map.of("type", "integer", "minimum", 1, "maximum", 500)));
        schema.put("required", List.of("class"));
        schema.put("additionalProperties", false);
        return new McpToolDefinition(
                "get_inheritance",
                "Return the inheritance reference tree: superclass, interfaces, annotations, subclasses and overrides.",
                schema,
                (context, args) -> {
                    ClassResolver.ResolvedClass resolved = ClassResolver.resolve(context, args);
                    Workspace workspace = resolved.workspace();
                    WorkspaceIndexService.ensureIndexingStarted(workspace);
                    InheritanceReferenceIndexService.getOrStart(workspace);
                    try {
                        InheritanceReferenceIndexService.getFuture(workspace)
                                .get(15, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                        // 索引仍在构建时返回 partial 结果
                    }
                    byte[] bytes = readBytes(resolved);
                    InheritanceReferenceTree tree = InheritanceReferenceService.buildTree(
                            workspace, resolved.fullPath(), bytes);
                    int maxNodes = McpArgs.intValue(args, "maxNodes", 300, 1, 500);
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("fullPath", resolved.fullPath());
                    data.put("displayName", resolved.displayName());
                    data.put("partial", tree.partial());
                    data.put("statusMessage", tree.statusMessage());
                    data.put("indexReady", workspace.isIndexReady());
                    data.put("root", node(tree.root()));
                    data.put("groups", groups(tree.groups(), maxNodes));
                    return McpToolResult.ok(data);
                });
    }

    private static McpToolDefinition findUsages() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of(
                "workspaceId", Map.of("type", "string"),
                "target", Map.of("type", "string",
                        "description", "Class internal name, class#member, class#method(I)V or class#field:I"),
                "contextLines", Map.of("type", "integer", "minimum", 0, "maximum", 5,
                        "description", "Lines before/after each mapped site. Positive values imply mapSource=true"),
                "mapSource", Map.of("type", "boolean", "description", "Resolve up to 5 sites to displayed source"),
                "engine", Map.of("type", "string"),
                "offset", Map.of("type", "integer", "minimum", 0),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 500)));
        schema.put("required", List.of("target"));
        schema.put("additionalProperties", false);
        return new McpToolDefinition(
                "find_usages",
                "Find bytecode usages. bytecodeLine=0 means missing debug info. With mapSource=true (limit <= 5), "
                        + "sourceLine (1-based) and sourceColumn (0-based) refer to mappedSourcePath. "
                        + "contextRef is the zero-based index in items of the first identical source window.",
                schema,
                (context, args) -> {
                    WorkspaceSession session = ClassResolver.session(context, args);
                    Workspace workspace = session.workspace();
                    WorkspaceIndex index = awaitIndex(workspace, 15);
                    String target = McpArgs.requireString(args, "target").replace('\\', '/');
                    int hash = target.indexOf('#');
                    // 类路径可能带有容器前缀, 字节码引用使用索引记录的真实 JVM 内部名.
                    String className = hash < 0 ? target : target.substring(0, hash);
                    var owner = ClassResolver.resolve(workspace, className);
                    String internalName = CodeSliceMembers.entry(index, owner).internalName();
                    target = hash < 0 ? internalName : internalName + target.substring(hash);
                    int offset = McpArgs.intValue(args, "offset", 0, 0, Integer.MAX_VALUE - 1);
                    int radius = McpArgs.intValue(args, "contextLines", 0, 0, 5);
                    boolean mapSource = McpArgs.booleanValue(args, "mapSource", radius > 0);
                    if (radius > 0 && !mapSource) {
                        throw new McpToolException("INVALID_ARGUMENT", "contextLines requires mapSource", Map.of());
                    }
                    int limit = McpArgs.intValue(args, "limit", mapSource ? 5 : 100, 1, mapSource ? 5 : 500);
                    List<UsageResult> usages = UsageSearchService.findUsages(index, target);
                    int total = usages.size();
                    int end = (int) Math.min(total, (long) offset + limit);
                    List<Map<String, Object>> items = new ArrayList<>();
                    // 多个内部类或调用点可能落在同一显示文件, 请求结束即释放源码和行表.
                    Map<String, String> sourcePaths = new LinkedHashMap<>();
                    Map<String, ClassSourceResult> sources = new LinkedHashMap<>();
                    Map<String, CodeSliceText> windows = new LinkedHashMap<>();
                    Map<List<?>, Integer> contextIndices = new LinkedHashMap<>();
                    for (UsageResult usage : usages.subList(Math.min(offset, total), end)) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("sourcePath", usage.sourcePath());
                        item.put("lineNumber", usage.lineNumber());
                        item.put("bytecodeLine", usage.site().bytecodeLine());
                        item.put("caller", usage.site().caller());
                        item.put("occurrence", usage.site().occurrence());
                        if (mapSource) {
                            var engine = ClassTools.parseEngine(args, context.config().decompiler().defaultEngine());
                            String path = sourcePaths.computeIfAbsent(usage.sourcePath(),
                                    key -> CodeSliceMembers.sourcePath(index, key));
                            item.put("mappedSourcePath", path);
                            var source = sources.computeIfAbsent(path, key -> {
                                var resolved = CodeSliceMembers.resolveSource(workspace, key);
                                return context.classSource().load(new ClassSourceRequest(workspace, key,
                                        ClassTools.sourceBytes(resolved, engine), engine, Map.of(), true, true, 30,
                                        () -> !workspace.isClosed()));
                            });
                            item.put("engine", source.engine().name());
                            var match = source.failure() ? null : JavaSymbolResolver.usage(source.sourceCode(), index,
                                    usage, source.workspaceHash());
                            if (match != null && match.local() != null) {
                                item.put("sourceLine", match.local().line());
                                item.put("sourceColumn", match.local().column());
                                item.put("mapping", match.atDeclaration() ? "declaration" : "reference");
                                if (radius > 0) {
                                    var text = windows.computeIfAbsent(path,
                                            key -> new CodeSliceText(source.sourceCode()));
                                    var slice = text.around(match.local().line(), match.local().column(),
                                            radius, radius, 2_000);
                                    // 只复用同一文件同一范围的正文, 每个调用点仍保留独立的行列和序号.
                                    var key = List.of(path, slice.get("startLine"), slice.get("endLine"),
                                            slice.get("startColumn"), slice.get("content"));
                                    Integer first = contextIndices.putIfAbsent(key, items.size());
                                    if (first == null) {
                                        item.put("context", slice);
                                    } else {
                                        item.put("contextRef", first);
                                    }
                                }
                            } else {
                                item.put("mapping", "unavailable");
                            }
                        }
                        item.put("type", usage.type().name());
                        item.put("displayText", usage.displayText());
                        items.add(item);
                    }
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("target", target);
                    data.put("items", items);
                    data.put("total", total);
                    data.put("offset", offset);
                    data.put("limit", limit);
                    data.put("hasMore", end < total);
                    data.put("nextOffset", end < total ? end : null);
                    return McpToolResult.ok(data);
                });
    }

    private static McpToolDefinition searchSymbols() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of(
                "workspaceId", Map.of("type", "string"),
                "query", Map.of("type", "string"),
                "scopes", Map.of("type", "array",
                        "items", Map.of("type", "string",
                                "enum", List.of("class", "member", "bytecode", "resource"))),
                "regex", Map.of("type", "boolean"),
                "caseSensitive", Map.of("type", "boolean"),
                "wholeWord", Map.of("type", "boolean"),
                "offset", Map.of("type", "integer", "minimum", 0),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 200)));
        schema.put("required", List.of("query"));
        schema.put("additionalProperties", false);
        return new McpToolDefinition(
                "search_symbols",
                "Search class names, members, bytecode text and text resources. Use start_full_text_search for source/comment text.",
                schema,
                (context, args) -> {
                    WorkspaceSession session = ClassResolver.session(context, args);
                    Workspace workspace = session.workspace();
                    WorkspaceIndex index = awaitIndex(workspace, 15);
                    String query = McpArgs.requireString(args, "query");
                    SearchOptions options = new SearchOptions(
                            McpArgs.booleanValue(args, "regex", false),
                            McpArgs.booleanValue(args, "caseSensitive", false),
                            McpArgs.booleanValue(args, "wholeWord", false));
                    List<String> scopes = McpArgs.stringList(args, "scopes");
                    if (scopes.isEmpty()) {
                        scopes = List.of("class", "member");
                    }
                    for (String scope : scopes) {
                        if (!List.of("class", "member", "bytecode", "resource")
                                .contains(scope)) {
                            throw new McpToolException("INVALID_ARGUMENT",
                                    "Unknown scope: " + scope, Map.of("scope", scope));
                        }
                    }
                    int offset = McpArgs.intValue(args, "offset", 0, 0, Integer.MAX_VALUE - 1);
                    int limit = McpArgs.intValue(args, "limit", 50, 1, 200);
                    int maxCollect = 5001; // 固定候选集, 额外取一条判断是否截断.
                    LineMatcher matcher = new LineMatcher(query, options);
                    List<Map<String, Object>> all = new ArrayList<>();
                    if (scopes.contains("class")) {
                        searchClasses(index, workspace, matcher, all, maxCollect);
                    }
                    if (scopes.contains("member")) {
                        searchMembers(index, matcher, all, maxCollect);
                    }
                    if (scopes.contains("bytecode")) {
                        searchBytecode(index, matcher, all, maxCollect);
                    }
                    if (scopes.contains("resource")) {
                        searchResources(index, matcher, all, maxCollect);
                    }
                    all.sort(Comparator.comparingInt((Map<String, Object> item) ->
                                    ((Number) item.get("rank")).intValue())
                            .thenComparing(item -> item.get("fullPath").toString()));
                    int total = Math.min(all.size(), maxCollect - 1);
                    int end = (int) Math.min(total, (long) offset + limit);
                    List<Map<String, Object>> items = all.subList(Math.min(offset, total), end)
                            .stream().peek(item -> item.remove("rank")).toList();
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("query", query);
                    data.put("items", items);
                    data.put("total", total);
                    data.put("offset", offset);
                    data.put("limit", limit);
                    data.put("hasMore", end < total);
                    data.put("nextOffset", end < total ? end : null);
                    data.put("resultCapped", all.size() > total);
                    return McpToolResult.ok(data);
                });
    }

    private static void searchClasses(WorkspaceIndex index, Workspace workspace,
                                      LineMatcher matcher, List<Map<String, Object>> out,
                                      int maxCollect) {
        String hash = CommentScope.workspaceHash(workspace);
        for (String path : index.classPaths()) {
            if (out.size() >= maxCollect) {
                return;
            }
            String internal = ClassNameUtil.normalizeInternalName(path);
            String simple = internal.substring(internal.lastIndexOf('/') + 1);
            String display = RenameService.displayClassName(internal, hash);
            if (matcher.matches(internal) || matcher.matches(simple)
                    || matcher.matches(display)) {
                out.add(item(path, display, 1, "CLASS_NAME", 0));
            }
        }
    }

    private static void searchMembers(WorkspaceIndex index, LineMatcher matcher,
                                      List<Map<String, Object>> out, int maxCollect) {
        for (ClassIndexEntry cls : index.classes()) {
            if (out.size() >= maxCollect) {
                return;
            }
            for (var member : cls.methods()) {
                if (out.size() >= maxCollect) {
                    return;
                }
                if (matcher.matches(member.displayName())
                        || matcher.matches(member.name())) {
                    out.add(item(member.ownerPath(), member.displayName(), 1, "METHOD_NAME", 1));
                }
            }
            for (var member : cls.fields()) {
                if (out.size() >= maxCollect) {
                    return;
                }
                if (matcher.matches(member.displayName())
                        || matcher.matches(member.name())) {
                    out.add(item(member.ownerPath(), member.displayName(), 1, "FIELD_NAME", 2));
                }
            }
        }
    }

    private static void searchBytecode(WorkspaceIndex index, LineMatcher matcher,
                                       List<Map<String, Object>> out, int maxCollect) {
        for (ClassIndexEntry cls : index.classes()) {
            if (out.size() >= maxCollect) {
                return;
            }
            String text = cls.bytecodeText();
            String[] lines = text.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (matcher.matches(lines[i])) {
                    out.add(item(cls.fullPath(), lines[i].trim(), i + 1, "BYTECODE_TEXT", 3));
                    break;
                }
            }
        }
    }

    private static void searchResources(WorkspaceIndex index, LineMatcher matcher,
                                        List<Map<String, Object>> out, int maxCollect) {
        for (var resource : index.resources()) {
            if (out.size() >= maxCollect) {
                return;
            }
            if (!resource.text()) {
                continue;
            }
            String text = new String(resource.bytes(), StandardCharsets.UTF_8);
            String[] lines = text.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (matcher.matches(lines[i])) {
                    out.add(item(resource.fullPath(), lines[i].trim(), i + 1,
                            "RESOURCE_TEXT", 4));
                    break;
                }
            }
        }
    }

    /** 单次搜索预构建的行匹配器,避免逐行转换查询大小写或重复编译 Pattern. */
    private static final class LineMatcher {

        private final String query;
        private final boolean regex;
        private final boolean caseSensitive;
        private final String needle;
        private final Pattern pattern;

        private LineMatcher(String query, SearchOptions options) {
            this.query = query;
            this.regex = options.regex();
            this.caseSensitive = options.caseSensitive();
            if (query == null) {
                this.needle = null;
                this.pattern = null;
                return;
            }
            String normalized = options.caseSensitive()
                    ? query : query.toLowerCase(Locale.ROOT);
            if (options.regex()) {
                Pattern compiled;
                try {
                    int flags = options.caseSensitive() ? 0 : Pattern.CASE_INSENSITIVE;
                    compiled = Pattern.compile(query, flags);
                } catch (PatternSyntaxException e) {
                    throw new McpToolException("INVALID_ARGUMENT",
                            "Invalid regex: " + e.getMessage(), Map.of("query", query));
                }
                this.pattern = compiled;
                this.needle = null;
            } else if (options.wholeWord()) {
                this.pattern = Pattern.compile("(?<![\\p{javaJavaIdentifierPart}])"
                        + Pattern.quote(normalized)
                        + "(?![\\p{javaJavaIdentifierPart}])");
                this.needle = null;
            } else {
                this.pattern = null;
                this.needle = normalized;
            }
        }

        private boolean matches(String text) {
            if (text == null || query == null) {
                return false;
            }
            if (regex) {
                return pattern.matcher(text).find();
            }
            String value = caseSensitive ? text : text.toLowerCase(Locale.ROOT);
            if (pattern != null) {
                return pattern.matcher(value).find();
            }
            return value.contains(needle);
        }
    }

    private static Map<String, Object> item(String fullPath, String line, int lineNumber,
                                            String matchType, int rank) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("fullPath", fullPath);
        item.put("matchLine", line);
        item.put("lineNumber", lineNumber);
        item.put("matchType", matchType);
        item.put("rank", rank);
        return item;
    }

    static WorkspaceIndex awaitIndex(Workspace workspace, int seconds) {
        if (workspace.isClosed()) {
            throw new McpToolException("WORKSPACE_CLOSED", "Workspace is closed", Map.of());
        }
        if (workspace.isIndexReady()) {
            return workspace.getIndex();
        }
        WorkspaceIndexService.ensureIndexingStarted(workspace);
        try {
            WorkspaceIndex index = workspace.getIndexFuture().get(seconds, TimeUnit.SECONDS);
            if (index != null && index != WorkspaceIndex.EMPTY) {
                return index;
            }
        } catch (Exception e) {
            if (workspace.isClosed()) {
                throw new McpToolException("WORKSPACE_CLOSED", "Workspace is closed", Map.of());
            }
        }
        var progress = WorkspaceIndexService.getProgressSnapshot();
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("indexReady", workspace.isIndexReady());
        if (progress != null) {
            details.put("phase", progress.phase());
            details.put("processed", progress.processed());
            details.put("total", progress.total());
            details.put("progress", progress.progress());
        }
        throw new McpToolException("INDEX_BUILDING", "Workspace index is still building", details);
    }

    private static byte[] readBytes(ClassResolver.ResolvedClass resolved) {
        try {
            byte[] bytes = com.bingbaihanji.soka.service.archive.WorkspaceByteReader
                    .readNodeBytes(resolved.workspace(), resolved.node(), true);
            if (bytes == null || bytes.length == 0) {
                throw new McpToolException("CLASS_NOT_FOUND",
                        "Unable to read class bytes: " + resolved.fullPath(), Map.of());
            }
            return bytes;
        } catch (java.io.IOException e) {
            throw new McpToolException("CLASS_NOT_FOUND",
                    "Unable to read class bytes: " + resolved.fullPath(), Map.of());
        }
    }

    private static Map<String, Object> node(InheritanceReferenceNode node) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("className", node.className());
        item.put("displayName", node.displayName());
        item.put("kind", node.kind().name());
        item.put("fullPath", node.fullPath());
        item.put("depth", node.depth());
        item.put("navigable", node.navigable());
        item.put("descriptor", node.descriptor());
        item.put("ownerClassName", node.ownerClassName());
        item.put("lineNumber", node.lineNumber());
        return item;
    }

    private static List<Map<String, Object>> groups(List<InheritanceReferenceGroup> groups,
                                                    int maxNodes) {
        List<Map<String, Object>> result = new ArrayList<>();
        int remaining = maxNodes;
        for (InheritanceReferenceGroup group : groups) {
            List<Map<String, Object>> children = new ArrayList<>();
            for (InheritanceReferenceNode child : group.children()) {
                if (remaining <= 0) {
                    break;
                }
                children.add(node(child));
                remaining--;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("kind", group.kind().name());
            item.put("title", group.title());
            item.put("collapsible", group.collapsible());
            item.put("children", children);
            result.add(item);
            if (remaining <= 0) {
                break;
            }
        }
        return result;
    }
}
