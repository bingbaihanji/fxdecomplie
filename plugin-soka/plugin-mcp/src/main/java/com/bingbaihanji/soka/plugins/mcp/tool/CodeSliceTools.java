package com.bingbaihanji.soka.plugins.mcp.tool;

import com.bingbaihanji.soka.bytecode.ClassFileParser;
import com.bingbaihanji.soka.model.workspace.ClassIndexEntry;
import com.bingbaihanji.soka.plugins.mcp.tool.ClassResolver.ResolvedClass;
import com.bingbaihanji.soka.plugins.mcp.tool.JavaMethodExtractor.MethodMatch;
import com.bingbaihanji.soka.service.decompile.ClassSourceRequest;
import com.bingbaihanji.soka.service.decompile.ClassSourceResult;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver.Symbol;
import com.bingbaihanji.soka.service.search.UsageSearchService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** MCP 轻量类索引和源码切片入口, 不启动全工作区反编译. */
public final class CodeSliceTools {
    // 每次请求的源码字符总预算, 不随命中次数放大.
    private static final int MAX_CHARS = 24_000;

    // 禁止实例化.
    private CodeSliceTools() {
        throw new AssertionError("utility class");
    }

    /** 提供独立工具定义, 由宿主统一注册. */
    public static List<McpToolDefinition> definitions() {
        return List.of(classSummary(), listMembers(), codeSlice(), methodContext(), searchSnippets());
    }

    // 摘要仅展示每组开头的签名, 长列表由 list_members 继续读取.
    private static McpToolDefinition classSummary() {
        var properties = classProperties();
        properties.put("maxItems", integer(1, 50));
        return new McpToolDefinition("get_class_summary",
                "Indexed hierarchy and signature previews (maxItems per group, default 12). "
                        + "Inner classes are binary-name prefix candidates. No decompilation.",
                schema(properties, "class"), (context, args) -> {
                    int limit = McpArgs.intValue(args, "maxItems", 12, 1, 50);
                    var resolved = ClassResolver.resolve(context, args);
                    var index = AnalysisTools.awaitIndex(resolved.workspace(), 15);
                    return CodeSliceMembers.summary(index, CodeSliceMembers.entry(index, resolved), limit);
                });
    }

    // 只声明索引实际支持的筛选条件.
    private static McpToolDefinition listMembers() {
        var properties = classProperties();
        properties.put("kind", Map.of("type", "string", "enum", List.of("all", "method", "field", "inner")));
        properties.put("filter", Map.of("type", "string"));
        properties.put("namesOnly", Map.of("type", "boolean"));
        properties.put("offset", integer(0, Integer.MAX_VALUE));
        properties.put("limit", integer(1, 200));
        return new McpToolDefinition("list_members",
                "Page indexed members (kind=all, limit=50). Filter by case-insensitive name substring. "
                        + "Inner candidates use the owner$ binary prefix. Use name+descriptor for method selection.",
                schema(properties, "class"), (context, args) -> {
                    var resolved = ClassResolver.resolve(context, args);
                    var index = AnalysisTools.awaitIndex(resolved.workspace(), 15);
                    return CodeSliceMembers.list(index, CodeSliceMembers.entry(index, resolved), args);
                });
    }

    // 单点窗口与用法映射复用相同的行列约定.
    private static McpToolDefinition codeSlice() {
        var properties = sourceProperties();
        properties.put("line", integer(1, Integer.MAX_VALUE));
        properties.put("column", integer(0, Integer.MAX_VALUE));
        properties.put("contextLines", integer(0, 50));
        properties.put("before", integer(0, 50));
        properties.put("after", integer(0, 50));
        return new McpToolDefinition("get_code_slice",
                "Read around a displayed source line (1-based, optional 0-based UTF-16 column). "
                        + "before and after independently override contextLines (default 5). Default 8000 chars.",
                schema(properties, "class", "line"), (context, args) -> {
                    int line = McpArgs.intValue(args, "line", 0, 1, Integer.MAX_VALUE);
                    int column = McpArgs.intValue(args, "column", 0, 0, Integer.MAX_VALUE);
                    int radius = McpArgs.intValue(args, "contextLines", 5, 0, 50);
                    int before = McpArgs.intValue(args, "before", radius, 0, 50);
                    int after = McpArgs.intValue(args, "after", radius, 0, 50);
                    int budget = maxChars(args);
                    var source = load(context, args, ClassResolver.resolve(context, args));
                    var text = new CodeSliceText(source.result().sourceCode());
                    return source.response(text.around(line, column, before, after, budget));
                });
    }

    // 只搜索指定类. 跨类搜索由异步全文任务负责.
    private static McpToolDefinition searchSnippets() {
        var properties = sourceProperties();
        properties.put("query", Map.of("type", "string", "maxLength", 256));
        properties.put("caseSensitive", Map.of("type", "boolean"));
        properties.put("startLine", integer(1, Integer.MAX_VALUE));
        properties.put("contextLines", integer(0, 10));
        properties.put("limit", integer(1, 50));
        return new McpToolDefinition("search_code_snippets",
                "Literal search within one class. Defaults: ignore case, 10 matching lines, 2 context lines, "
                        + "8000 chars total. Adjacent windows merge. Resume at nextStartLine (1-based). "
                        + "For workspace search use start_full_text_search.",
                schema(properties, "class", "query"), (context, args) -> {
                    // 字面搜索保留关键字两端有意义的空格.
                    if (!(args.get("query") instanceof String query) || query.isBlank() || query.length() > 256
                            || query.contains("\n") || query.contains("\r")) {
                        throw new McpToolException("INVALID_ARGUMENT", "Expected one line up to 256 chars", Map.of());
                    }
                    boolean sensitive = McpArgs.booleanValue(args, "caseSensitive", false);
                    int flags = sensitive ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
                    var pattern = Pattern.compile(query, Pattern.LITERAL | flags);
                    int start = McpArgs.intValue(args, "startLine", 1, 1, Integer.MAX_VALUE);
                    int radius = McpArgs.intValue(args, "contextLines", 2, 0, 10);
                    int limit = McpArgs.intValue(args, "limit", 10, 1, 50);
                    int budget = maxChars(args);
                    var source = load(context, args, ClassResolver.resolve(context, args));
                    var text = new CodeSliceText(source.result().sourceCode());
                    return source.response(text.search(pattern, start, radius, limit, budget));
                });
    }

    // 要求完整签名, 不对同名重载做近似匹配.
    private static McpToolDefinition methodContext() {
        var properties = sourceProperties();
        properties.put("method", Map.of("type", "string", "description", "Exact JVM name+descriptor, e.g. run(I)V"));
        properties.put("includeCalls", Map.of("type", "boolean"));
        properties.put("startLine", integer(1, Integer.MAX_VALUE));
        properties.put("startColumn", integer(0, Integer.MAX_VALUE));
        return new McpToolDefinition("get_method_context",
                "Exact method source (up to 200 lines, default 8000 chars) and up to 12 distinct outgoing JVM "
                        + "targets. includeCalls defaults off for native DEX to avoid conversion. "
                        + "Use target with find_usages for incoming references. Lines refer to fullPath.",
                schema(properties, "class", "method"), CodeSliceTools::readMethod);
    }

    // 先验证索引中的原始签名, 再定位显示文件. 内部类与外层类可能共享同一个源码页.
    private static McpToolResult readMethod(McpToolContext context, Map<String, Object> args) {
        String method = McpArgs.requireString(args, "method");
        int paren = method.indexOf('(');
        if (paren <= 0 || method.length() > 4096) {
            throw new McpToolException("INVALID_ARGUMENT", "Expected method name+descriptor", Map.of());
        }
        var match = new MethodMatch(method.substring(0, paren), method.substring(paren));
        int start = McpArgs.intValue(args, "startLine", 1, 1, Integer.MAX_VALUE);
        int column = McpArgs.intValue(args, "startColumn", 0, 0, Integer.MAX_VALUE);
        int budget = maxChars(args);
        var resolved = ClassResolver.resolve(context, args);
        var index = AnalysisTools.awaitIndex(resolved.workspace(), 15);
        var owner = CodeSliceMembers.entry(index, resolved);
        // 短名可能命中文件树中的首个别名, 存在同名定义时要求指定完整容器路径.
        String requested = McpArgs.requireString(args, "class").replace('\\', '/');
        if (!owner.fullPath().equals(requested) && !owner.fullPath().equals(requested + ".class")
                && index.classes().stream().anyMatch(other -> other != owner
                && other.internalName().equals(owner.internalName()))) {
            throw new McpToolException("AMBIGUOUS_CLASS", "Specify the full class path including its container",
                    Map.of("internalName", owner.internalName()));
        }
        if (owner.methods().stream().noneMatch(m -> m.name().equals(match.name())
                && m.descriptor().equals(match.descriptor()))) {
            throw new McpToolException("METHOD_NOT_FOUND", "No matching indexed method", Map.of("method", method));
        }
        String path = CodeSliceMembers.sourcePath(index, owner.fullPath());
        var source = load(context, args, path.equals(resolved.fullPath()) ? resolved
                : CodeSliceMembers.resolveSource(resolved.workspace(), path));
        var result = source.result();
        var slice = JavaMethodExtractor.extractSource(result.sourceCode(), owner.internalName(), match, null,
                index, source.request().applyRenames() ? result.workspaceHash() : null);
        var data = ClassTools.sourceSlice(slice.content(), slice.startLine(), start, column, 200, budget);
        var target = new Symbol(owner.internalName(), match.name(), match.descriptor());
        data.put("target", target.query());
        data.put("ownerPath", owner.fullPath());
        data.put("method", match.name());
        data.put("methodDescriptor", match.descriptor());
        data.put("totalLines", ClassTools.lineCount(result.sourceCode()));
        data.put("methodStartLine", slice.startLine());
        data.put("methodEndLine", slice.endLine());
        if (McpArgs.booleanValue(args, "includeCalls", !result.nativeDex())) {
            addCalls(data, source.request(), owner, target);
        }
        return source.response(data);
    }

    // 调用关系只取本方法的直接出站目标. 转换缺失不应丢弃已成功定位的原生源码.
    private static void addCalls(Map<String, Object> data, ClassSourceRequest request, ClassIndexEntry owner,
                                 Symbol target) {
        byte[] bytes = owner.fullPath().equals(request.fullPath()) ? request.classBytes() : null;
        if (bytes == null) {
            bytes = owner.readBytes();
        }
        var metadata = bytes == null ? null : ClassFileParser.tryParse(bytes).orElse(null);
        if (metadata == null || !metadata.internalName().equals(target.owner()) || metadata.methods().stream()
                .noneMatch(m -> target.name().equals(m.name()) && target.descriptor().equals(m.descriptor()))) {
            data.put("callsAvailable", false);
            return;
        }
        var targets = AnalysisTools.callTargets(UsageSearchService.calls(bytes, target));
        var calls = AnalysisTools.compactPage(targets, 0, 12, 4_000);
        data.put("callsAvailable", true);
        data.put("calls", calls);
        data.put("callsTotal", targets.size());
        data.put("callsTruncated", calls.size() < targets.size());
    }

    // 每次请求只走一次共享源码服务, 保持与 get_class_source 相同的显示选项.
    private static Source load(McpToolContext context, Map<String, Object> args, ResolvedClass resolved) {
        var engine = ClassTools.parseEngine(args, context.config().decompiler().defaultEngine());
        var request = new ClassSourceRequest(resolved.workspace(), resolved.fullPath(),
                ClassTools.sourceBytes(resolved, engine), engine, McpArgs.stringMap(args, "options"),
                McpArgs.booleanValue(args, "includeComments", true), McpArgs.booleanValue(args, "applyRenames", true),
                30, () -> !resolved.workspace().isClosed());
        var result = context.classSource().load(request);
        if (result.failure()) {
            throw new McpToolException("DECOMPILE_FAILED", "Source unavailable",
                    Map.of("fullPath", resolved.fullPath(), "engine", result.engine().name()));
        }
        return new Source(request, result);
    }

    /** 请求和实际结果共同确定源码坐标所属的文件与引擎. */
    private record Source(ClassSourceRequest request, ClassSourceResult result) {
        // 引擎或输入发生回退时明确返回实际值.
        private McpToolResult response(Map<String, Object> data) {
            data.put("fullPath", request.fullPath());
            data.put("engine", result.engine().name());
            data.put("requestedEngine", request.engine().name());
            data.put("inputFormat", result.nativeDex() ? "dex" : "class");
            data.put("fallback", result.fallback());
            data.put("cacheHit", result.cacheHit());
            data.put("applyRenames", request.applyRenames());
            data.put("includeComments", request.includeComments());
            return McpToolResult.ok(data);
        }
    }

    // 统一控制单次请求返回的源码字符数.
    private static int maxChars(Map<String, Object> args) {
        return McpArgs.intValue(args, "maxChars", 8_000, 512, MAX_CHARS);
    }

    // 类定位参数与现有 MCP 工具保持一致.
    private static Map<String, Object> classProperties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("workspaceId", Map.of("type", "string"));
        properties.put("class", Map.of("type", "string"));
        return properties;
    }

    // 仅源码类工具接受引擎和显示选项.
    private static Map<String, Object> sourceProperties() {
        var properties = classProperties();
        properties.put("engine", Map.of("type", "string"));
        properties.put("options", Map.of("type", "object", "additionalProperties", Map.of("type", "string")));
        properties.put("includeComments", Map.of("type", "boolean"));
        properties.put("applyRenames", Map.of("type", "boolean"));
        properties.put("maxChars", integer(512, MAX_CHARS));
        return properties;
    }

    // 声明整数闭区间.
    private static Map<String, Object> integer(int min, int max) {
        return Map.of("type", "integer", "minimum", min, "maximum", max);
    }

    // 限定每个工具的可用参数.
    private static Map<String, Object> schema(Map<String, Object> properties, String... required) {
        return Map.of("type", "object", "properties", properties, "required", List.of(required),
                "additionalProperties", false);
    }
}
