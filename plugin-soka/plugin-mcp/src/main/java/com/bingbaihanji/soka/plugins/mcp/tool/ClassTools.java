package com.bingbaihanji.soka.plugins.mcp.tool;

import com.bingbaihanji.soka.bytecode.ClassFileMetadata;
import com.bingbaihanji.soka.bytecode.ClassFileParser;
import com.bingbaihanji.soka.api.decompiler.DecompilerTypeEnum;
import com.bingbaihanji.soka.model.workspace.ClassIndexEntry;
import com.bingbaihanji.soka.model.comment.CommentData;
import com.bingbaihanji.soka.model.comment.CommentScope;
import com.bingbaihanji.soka.model.workspace.FileTreeNode;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.service.android.AndroidXmlService;
import com.bingbaihanji.soka.service.android.DexDisassembly;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.rename.RenameService;
import com.bingbaihanji.soka.service.comment.CommentManager;
import com.bingbaihanji.soka.service.archive.WorkspaceByteReader;
import com.bingbaihanji.soka.service.decompile.ClassSourceRequest;
import com.bingbaihanji.soka.service.decompile.ClassSourceResult;
import com.bingbaihanji.soka.service.decompile.ClassSourceService;
import com.bingbaihanji.soka.service.workspace.ClassViewMode;
import com.bingbaihanji.soka.service.workspace.ClassViewRequest;
import com.bingbaihanji.soka.service.workspace.WorkspaceSession;
import com.bingbaihanji.soka.api.util.ClassNameUtil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 类读取相关 MCP 工具:列表,元数据,源码,字节码/十六进制,资源.
 *
 * @author bingbaihanji
 */
public final class ClassTools {

    private static final int MAX_SOURCE_CHARS = 200_000;

    private static final int MAX_BYTECODE_CHARS = 200_000;

    private static final int MAX_HEX_BYTES = 65_536;

    private ClassTools() {
        throw new AssertionError("utility class");
    }

    public static List<McpToolDefinition> definitions() {
        return List.of(listClasses(), classInfo(), classSource(), classBytecode(), resource(),
                openClassView());
    }

    // 在 GUI 打开类源码或 Hex 标签页
    private static McpToolDefinition openClassView() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of(
                "workspaceId", Map.of("type", "string"),
                "class", Map.of("type", "string"),
                "view", Map.of("type", "string", "enum", List.of("source", "hex")),
                "engine", Map.of("type", "string",
                        "description", "Engine name, e.g. bdec (call get_server_info for available engines)")));
        schema.put("required", List.of("class"));
        schema.put("additionalProperties", false);
        return new McpToolDefinition(
                "open_class_view",
                "Open a class in the GUI: a source tab with an optional engine, or a hex/bytecode tab. "
                        + "Use open_workspace first if the JAR is not open.",
                schema,
                (context, args) -> {
                    WorkspaceSession session = ClassResolver.session(context, args);
                    ClassResolver.ResolvedClass resolved = ClassResolver.resolve(context, args);
                    String viewValue = McpArgs.optionalString(args, "view", "source")
                            .toLowerCase(Locale.ROOT);
                    if (!viewValue.equals("source") && !viewValue.equals("hex")) {
                        throw new McpToolException("INVALID_ARGUMENT",
                                "view must be source or hex", Map.of("view", viewValue));
                    }
                    ClassViewMode mode = viewValue.equals("hex")
                            ? ClassViewMode.HEX : ClassViewMode.SOURCE;
                    DecompilerTypeEnum engine = null;
                    if (mode == ClassViewMode.SOURCE) {
                        engine = parseEngine(args, context.config().decompiler().defaultEngine());
                    }
                    boolean opened;
                    try {
                        opened = Boolean.TRUE.equals(context.sessions().requestClassView(
                                new ClassViewRequest(resolved.workspace(), resolved.fullPath(),
                                        engine, mode)).get(5, TimeUnit.SECONDS));
                    } catch (java.util.concurrent.TimeoutException e) {
                        throw new McpToolException("VIEW_OPEN_TIMEOUT",
                                "GUI did not acknowledge the class view request in time",
                                Map.of("class", resolved.fullPath()));
                    } catch (Exception e) {
                        throw new McpToolException("VIEW_OPEN_FAILED",
                                e.getMessage() == null
                                        ? e.getClass().getSimpleName() : e.getMessage(),
                                Map.of("class", resolved.fullPath()));
                    }
                    if (!opened) {
                        throw new McpToolException("VIEW_OPEN_FAILED",
                                "Workspace tab or class node is not available in the GUI",
                                Map.of("class", resolved.fullPath(),
                                        "workspaceId", session.id()));
                    }
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("workspaceId", session.id());
                    data.put("fullPath", resolved.fullPath());
                    data.put("internalName", resolved.internalName());
                    data.put("displayName", resolved.displayName());
                    data.put("view", viewValue);
                    if (engine != null) {
                        data.put("engine", engine.name());
                    }
                    data.put("opened", true);
                    return McpToolResult.ok(data);
                });
    }

    private static McpToolDefinition listClasses() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of(
                "workspaceId", Map.of("type", "string"),
                "packagePrefix", Map.of("type", "string",
                        "description", "Package prefix, e.g. com/example or com.example"),
                "query", Map.of("type", "string",
                        "description", "Case-insensitive substring over class/display name"),
                "offset", Map.of("type", "integer", "minimum", 0),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 500)));
        schema.put("additionalProperties", false);
        return new McpToolDefinition(
                "list_classes",
                "List classes in a workspace, filtered by package prefix or name substring.",
                schema,
                (context, args) -> {
                    WorkspaceSession session = ClassResolver.session(context, args);
                    Workspace workspace = session.workspace();
                    String prefix = McpArgs.optionalString(args, "packagePrefix", "")
                            .replace('\\', '/').replace('.', '/');
                    if (prefix.endsWith(".class")) {
                        prefix = prefix.substring(0, prefix.length() - 6);
                    }
                    String query = McpArgs.optionalString(args, "query", "")
                            .toLowerCase(Locale.ROOT);
                    int offset = McpArgs.intValue(args, "offset", 0, 0, Integer.MAX_VALUE - 1);
                    int limit = McpArgs.intValue(args, "limit", 100, 1, 500);
                    List<FileTreeNode> nodes = ClassResolver.classNodes(workspace);
                    List<FileTreeNode> filtered = new ArrayList<>();
                    String hash = CommentScope.workspaceHash(workspace);
                    String prefixBoundary = prefix.isBlank() || prefix.endsWith("/")
                            ? prefix : prefix + "/";
                    for (FileTreeNode node : nodes) {
                        String internal = ClassNameUtil.normalizeInternalName(node.getFullPath());
                        if (!prefix.isBlank()
                                && !internal.startsWith(prefixBoundary)
                                && !internal.equals(prefix)) {
                            continue;
                        }
                        if (!query.isBlank()) {
                            String simple = internal.substring(internal.lastIndexOf('/') + 1);
                            String display = RenameService.displayClassName(internal, hash);
                            if (!internal.toLowerCase(Locale.ROOT).contains(query)
                                    && !simple.toLowerCase(Locale.ROOT).contains(query)
                                    && !display.toLowerCase(Locale.ROOT).contains(query)) {
                                continue;
                            }
                        }
                        filtered.add(node);
                    }
                    filtered.sort(java.util.Comparator.comparing(
                            node -> ClassNameUtil.normalizeInternalName(node.getFullPath())));
                    int total = filtered.size();
                    int end = (int) Math.min(total, (long) offset + limit);
                    List<Map<String, Object>> items = offset >= total
                            ? List.of() : ClassResolver.toItems(filtered.subList(offset, end), workspace);
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("items", items);
                    data.put("total", total);
                    data.put("offset", offset);
                    data.put("limit", limit);
                    data.put("hasMore", end < total);
                    data.put("nextOffset", end < total ? end : null);
                    data.put("indexReady", workspace.isIndexReady());
                    return McpToolResult.ok(data);
                });
    }

    private static McpToolDefinition classInfo() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of(
                "workspaceId", Map.of("type", "string"),
                "class", Map.of("type", "string",
                        "description", "Class path, internal name, simple name or display name"),
                "format", Map.of("type", "string", "enum", List.of("class", "dex"),
                        "description", "Default class; dex reads raw Android signatures without conversion, excluding annotations and dependencies"),
                "includeMembers", Map.of("type", "boolean"),
                "includeDependencies", Map.of("type", "boolean"),
                "includeComments", Map.of("type", "boolean"),
                "includeAnnotations", Map.of("type", "boolean"),
                "maxItems", Map.of("type", "integer", "minimum", 1, "maximum", 500)));
        schema.put("required", List.of("class"));
        schema.put("additionalProperties", false);
        return new McpToolDefinition(
                "get_class_info",
                "Return class metadata, superclass/interfaces, fields, methods, optional dependencies and comments.",
                schema,
                (context, args) -> {
                    ClassResolver.ResolvedClass resolved = ClassResolver.resolve(context, args);
                    String format = McpArgs.optionalString(args, "format", "class");
                    if (format.equals("dex")) {
                        return dexClassInfo(resolved, args);
                    }
                    if (!format.equals("class")) {
                        throw new McpToolException("INVALID_ARGUMENT", "Expected class or dex", Map.of());
                    }
                    byte[] bytes = readClassBytes(resolved);
                    ClassFileMetadata meta = ClassFileParser.tryParse(bytes)
                            .orElseThrow(() -> new McpToolException("CLASS_NOT_FOUND",
                                    "Unable to parse class: " + resolved.fullPath(), Map.of()));
                    int maxItems = McpArgs.intValue(args, "maxItems", 200, 1, 500);
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("fullPath", resolved.fullPath());
                    data.put("internalName", meta.internalName());
                    data.put("displayName", resolved.displayName());
                    data.put("superName", meta.superName());
                    data.put("interfaces", meta.interfaces());
                    data.put("majorVersion", meta.majorVersion());
                    data.put("javaVersion", ClassFileParser.javaVersion(meta.majorVersion()));
                    data.put("accessFlags", meta.accessFlags());
                    data.put("constantPoolCount", meta.constantPoolCount());
                    if (McpArgs.booleanValue(args, "includeMembers", true)) {
                        data.put("fields", members(meta.fields(), maxItems));
                        data.put("methods", members(meta.methods(), maxItems));
                        data.put("fieldsTruncated", meta.fields().size() > maxItems);
                        data.put("methodsTruncated", meta.methods().size() > maxItems);
                    }
                    if (McpArgs.booleanValue(args, "includeDependencies", false)) {
                        data.put("dependencies", dependencies(resolved.workspace(),
                                meta.referencedClasses(), maxItems));
                    }
                    if (McpArgs.booleanValue(args, "includeComments", false)) {
                        data.put("comments", comments(resolved, maxItems));
                    }
                    if (McpArgs.booleanValue(args, "includeAnnotations", true)
                            && resolved.workspace().isIndexReady()) {
                        try {
                            var scan = new com.bingbaihanji.soka.service.classscan
                                    .ClassGraphClassScanService().scan(
                                    new com.bingbaihanji.soka.service.classscan
                                            .ClassScanRequest(
                                            resolved.workspace(),
                                            name -> name.equals(resolved.internalName()),
                                            com.bingbaihanji.soka.service.classscan
                                                    .ClassScanOptions.CLASS_LEVEL_ONLY));
                            var metadata = scan.getClass(resolved.internalName());
                            if (metadata.isPresent()) {
                                data.put("annotations", metadata.get().annotations().stream()
                                        .map(annotation -> annotation.className())
                                        .toList());
                            }
                        } catch (RuntimeException ignored) {
                            // 注释解析失败不应让整个类信息查询失败
                        }
                    }
                    return McpToolResult.ok(data);
                });
    }

    // DEX 只返回原始元数据, 不伪造 Java 版本或常量池大小.
    private static McpToolResult dexClassInfo(ClassResolver.ResolvedClass resolved, Map<String, Object> args) {
        if (!resolved.workspace().kind().isAndroid() || McpArgs.booleanValue(args, "includeDependencies", false)
                || McpArgs.booleanValue(args, "includeAnnotations", false)) {
            throw new McpToolException("INVALID_ARGUMENT",
                    "DEX signatures require an Android workspace and do not include dependencies or annotations", Map.of());
        }
        var entry = AnalysisTools.awaitIndex(resolved.workspace(), 15).findClass(resolved.internalName());
        if (entry == null || entry.dexInfo() == null) {
            throw new McpToolException("CLASS_NOT_FOUND", "DEX metadata unavailable", Map.of());
        }
        var dex = entry.dexInfo();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("inputFormat", "dex");
        data.put("dexEntryName", dex.dexEntryName());
        data.put("fullPath", dex.fullPath());
        data.put("internalName", dex.internalName());
        data.put("displayName", resolved.displayName());
        data.put("superName", dex.superName());
        data.put("interfaces", dex.interfaces());
        data.put("accessFlags", dex.accessFlags());
        int maxItems = McpArgs.intValue(args, "maxItems", 200, 1, 500);
        if (McpArgs.booleanValue(args, "includeMembers", true)) {
            data.put("fields", members(dex.fieldSignatures(), maxItems));
            data.put("methods", members(dex.methodSignatures(), maxItems));
            data.put("fieldsTruncated", dex.fields().size() > maxItems);
            data.put("methodsTruncated", dex.methods().size() > maxItems);
        }
        if (McpArgs.booleanValue(args, "includeComments", false)) {
            data.put("comments", comments(resolved, maxItems));
        }
        return McpToolResult.ok(data);
    }

    private static McpToolDefinition classSource() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        Map<String, Object> properties = new LinkedHashMap<>(Map.of(
                "workspaceId", Map.of("type", "string"),
                "class", Map.of("type", "string"),
                "engine", Map.of("type", "string",
                        "description", "Engine name, e.g. bdec (call get_server_info for available engines)"),
                "options", Map.of("type", "object",
                        "description", "Optional engine option overrides"),
                "method", Map.of("type", "string",
                        "description", "Optional method name, name+descriptor, or JVM descriptor"),
                "includeComments", Map.of("type", "boolean"),
                "applyRenames", Map.of("type", "boolean"),
                "startLine", Map.of("type", "integer", "minimum", 1),
                "lineCount", Map.of("type", "integer", "minimum", 1, "maximum", 1000),
                "maxChars", Map.of("type", "integer", "minimum", 1000, "maximum", MAX_SOURCE_CHARS)));
        properties.put("startColumn", Map.of("type", "integer", "minimum", 0));
        schema.put("properties", properties);
        schema.put("required", List.of("class"));
        schema.put("additionalProperties", false);
        return new McpToolDefinition(
                "get_class_source",
                "Decompile a class and return a paginated source slice. Renames are already applied.",
                schema,
                (context, args) -> {
                    ClassResolver.ResolvedClass resolved = ClassResolver.resolve(context, args);
                    DecompilerTypeEnum engine = parseEngine(args,
                            context.config().decompiler().defaultEngine());
                    Map<String, String> options = McpArgs.stringMap(args, "options");
                    String method = McpArgs.optionalString(args, "method", "");
                    boolean includeComments = McpArgs.booleanValue(args, "includeComments", true);
                    boolean applyRenames = McpArgs.booleanValue(args, "applyRenames", true);
                    int startLine = McpArgs.intValue(args, "startLine", 1, 1, Integer.MAX_VALUE);
                    int startColumn = McpArgs.intValue(args, "startColumn", 0, 0, Integer.MAX_VALUE);
                    int lineCount = McpArgs.intValue(args, "lineCount", 200, 1, 1000);
                    int maxChars = McpArgs.intValue(args, "maxChars", 100_000, 1000,
                            MAX_SOURCE_CHARS);
                    ClassSourceResult result = context.classSource().load(
                            new ClassSourceRequest(resolved.workspace(), resolved.fullPath(), sourceBytes(resolved, engine),
                                    engine, options, includeComments, applyRenames,
                                    30, () -> true));
                    if (result.failure()) {
                        return McpToolResult.error("DECOMPILE_FAILED",
                                "Decompiler returned failure output",
                                Map.of("engine", result.engine().name(),
                                        "output", truncate(result.sourceCode(), 20_000)));
                    }
                    Map<String, Object> data = new LinkedHashMap<>();
                    if (!method.isBlank()) {
                        var index = AnalysisTools.awaitIndex(resolved.workspace(), 15);
                        String owner = resolved.internalName();
                        JavaMethodExtractor.MethodMatch match;
                        if (result.nativeDex()) {
                            var entry = index.findClass(owner);
                            if (entry == null || entry.dexInfo() == null) {
                                throw new McpToolException("CLASS_NOT_FOUND", "DEX metadata unavailable", Map.of());
                            }
                            match = JavaMethodExtractor.resolveMembers(entry.dexInfo().methodSignatures(), method);
                        } else {
                            var metadata = ClassFileParser.tryParse(readClassBytes(resolved))
                                    .orElseThrow(() -> new McpToolException("CLASS_NOT_FOUND",
                                            "Unable to parse class metadata", Map.of()));
                            match = JavaMethodExtractor.resolve(metadata, method);
                            owner = metadata.internalName();
                        }
                        JavaMethodExtractor.SourceSlice methodSlice = JavaMethodExtractor.extractSource(
                                result.sourceCode(), owner, match, null, index,
                                applyRenames ? result.workspaceHash() : null);
                        // 方法切片仍使用整份源码的绝对行号. 未指定行数时保留旧版整方法返回行为.
                        int count = args.containsKey("lineCount") ? lineCount : Integer.MAX_VALUE;
                        data.putAll(sourceSlice(methodSlice.content(), methodSlice.startLine(), startLine,
                                startColumn, count, maxChars));
                        data.put("totalLines", lineCount(result.sourceCode()));
                        data.put("method", match.name());
                        data.put("methodDescriptor", match.descriptor());
                    } else {
                        data.putAll(sourceSlice(result.sourceCode(), 1, startLine, startColumn,
                                lineCount, maxChars));
                    }
                    data.put("fullPath", resolved.fullPath());
                    data.put("internalName", resolved.internalName());
                    data.put("displayName", result.displayName());
                    data.put("engine", result.engine().name());
                    data.put("requestedEngine", engine.name());
                    data.put("fallback", result.fallback());
                    data.put("inputFormat", result.nativeDex() ? "dex" : "class");
                    data.put("cacheHit", result.cacheHit());
                    data.put("applyRenames", applyRenames);
                    return McpToolResult.ok(data);
                });
    }

    private static McpToolDefinition classBytecode() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of(
                "workspaceId", Map.of("type", "string"),
                "class", Map.of("type", "string"),
                "method", Map.of("type", "string",
                        "description", "Optional method name, name+descriptor, or JVM descriptor"),
                "format", Map.of("type", "string", "enum", List.of("asm", "hex", "smali")),
                "offset", Map.of("type", "integer", "minimum", 0),
                "length", Map.of("type", "integer", "minimum", 1, "maximum", MAX_HEX_BYTES),
                "startLine", Map.of("type", "integer", "minimum", 1),
                "startColumn", Map.of("type", "integer", "minimum", 0),
                "lineCount", Map.of("type", "integer", "minimum", 1, "maximum", 1000),
                "maxChars", Map.of("type", "integer", "minimum", 1000,
                        "maximum", MAX_BYTECODE_CHARS)));
        schema.put("required", List.of("class"));
        schema.put("additionalProperties", false);
        return new McpToolDefinition(
                "get_class_bytecode",
                "Read JVM ASM/hex or original DEX smali. For asm or smali, select a method by name+descriptor. "
                        + "Smali line numbers remain absolute within the class.",
                schema,
                (context, args) -> {
                    ClassResolver.ResolvedClass resolved = ClassResolver.resolve(context, args);
                    String format = McpArgs.optionalString(args, "format", "asm")
                            .toLowerCase(Locale.ROOT);
                    if (!format.equals("asm") && !format.equals("hex") && !format.equals("smali")) {
                        throw new McpToolException("INVALID_ARGUMENT",
                                "format must be asm, hex or smali", Map.of("format", format));
                    }
                    String method = McpArgs.optionalString(args, "method", "");
                    if (!method.isBlank() && format.equals("hex")) {
                        throw new McpToolException("INVALID_ARGUMENT", "method requires format=asm or smali",
                                Map.of("format", format));
                    }
                    if ("hex".equals(format)) {
                        byte[] bytes = readClassBytes(resolved);
                        int offset = McpArgs.intValue(args, "offset", 0, 0,
                                Math.max(0, bytes.length));
                        int length = McpArgs.intValue(args, "length", 8192, 1, MAX_HEX_BYTES);
                        int end = (int) Math.min(bytes.length, (long) offset + length);
                        String dump = hexDump(bytes, offset, end);
                        Map<String, Object> data = new LinkedHashMap<>();
                        data.put("fullPath", resolved.fullPath());
                        data.put("format", "hex");
                        data.put("totalBytes", bytes.length);
                        data.put("offset", offset);
                        data.put("length", end - offset);
                        data.put("hasMore", end < bytes.length);
                        data.put("nextOffset", end < bytes.length ? end : null);
                        data.put("content", dump);
                        return McpToolResult.ok(data);
                    }
                    int startLine = McpArgs.intValue(args, "startLine", 1, 1, Integer.MAX_VALUE);
                    int startColumn = McpArgs.intValue(args, "startColumn", 0, 0, Integer.MAX_VALUE);
                    int lineCount = McpArgs.intValue(args, "lineCount", 200, 1, 1000);
                    int maxChars = McpArgs.intValue(args, "maxChars", 100_000, 1000,
                            MAX_BYTECODE_CHARS);
                    if (format.equals("smali")) {
                        if (!resolved.workspace().kind().isAndroid()) {
                            throw new McpToolException("NOT_ANDROID_WORKSPACE", "Smali requires APK or DEX", Map.of());
                        }
                        // 不先读 class, 即使 dex2jar 转换失败仍可查看原始指令.
                        try {
                            Map<String, Object> data;
                            if (method.isBlank()) {
                                String smali = resolved.workspace().readSmali(resolved.internalName());
                                data = sourceSlice(smali, 1, startLine, startColumn, lineCount, maxChars);
                            } else {
                                var listing = DexDisassembly.listing(resolved.workspace(), resolved.fullPath());
                                data = smaliMethod(listing, method, startLine, startColumn, lineCount, maxChars);
                            }
                            data.put("fullPath", resolved.fullPath());
                            data.put("format", format);
                            return McpToolResult.ok(data);
                        } catch (IOException e) {
                            throw new McpToolException("SMALI_UNAVAILABLE", "Cannot read original DEX instructions",
                                    Map.of("fullPath", resolved.fullPath()));
                        }
                    }
                    byte[] bytes = readClassBytes(resolved);
                    String text;
                    JavaMethodExtractor.MethodMatch match = null;
                    if (!method.isBlank()) {
                        ClassFileMetadata metadata = ClassFileParser.tryParse(bytes)
                                .orElseThrow(() -> new McpToolException("CLASS_NOT_FOUND",
                                        "Unable to parse class metadata", Map.of()));
                        match = JavaMethodExtractor.resolve(metadata, method);
                        text = JavaMethodExtractor.extractBytecode(bytes, match);
                    } else {
                        ClassIndexEntry entry = new ClassIndexEntry(resolved.fullPath(),
                                resolved.internalName(),
                                resolved.internalName().substring(
                                        resolved.internalName().lastIndexOf('/') + 1),
                                bytes, List.of(), List.of());
                        text = entry.bytecodeText();
                    }
                    Map<String, Object> data = new LinkedHashMap<>(
                            sourceSlice(text, 1, startLine, startColumn, lineCount, maxChars));
                    data.put("fullPath", resolved.fullPath());
                    data.put("format", "asm");
                    if (match != null) {
                        data.put("method", match.name());
                        data.put("methodDescriptor", match.descriptor());
                    }
                    return McpToolResult.ok(data);
                });
    }

    private static McpToolDefinition resource() {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", Map.of(
                "workspaceId", Map.of("type", "string"),
                "path", Map.of("type", "string",
                        "description", "Resource path inside the workspace"),
                "maxChars", Map.of("type", "integer", "minimum", 1000,
                        "maximum", MAX_SOURCE_CHARS),
                "decodeXml", Map.of("type", "boolean", "description", "Decode APK res/*.xml via an installed plugin"),
                "includeBinary", Map.of("type", "boolean")));
        schema.put("required", List.of("path"));
        schema.put("additionalProperties", false);
        return new McpToolDefinition(
                "get_resource",
                "Read a text resource, or return metadata/base64 for a binary resource.",
                schema,
                (context, args) -> {
                    WorkspaceSession session = ClassResolver.session(context, args);
                    Workspace workspace = session.workspace();
                    String path = McpArgs.requireString(args, "path");
                    FileTreeNode node = workspace.findNodeByPath(path);
                    if (node == null) {
                        throw new McpToolException("RESOURCE_NOT_FOUND",
                                "Resource not found: " + path, Map.of("path", path));
                    }
                    byte[] bytes = readNodeBytes(workspace, node);
                    int maxChars = McpArgs.intValue(args, "maxChars", 100_000, 1000,
                            MAX_SOURCE_CHARS);
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("path", node.getFullPath());
                    data.put("size", bytes.length);
                    data.put("textFile", node.isTextFile());
                    String xml = McpArgs.booleanValue(args, "decodeXml", false)
                            ? AndroidXmlService.decode(workspace, node, bytes) : null;
                    if (node.isTextFile() || xml != null) {
                        String text = xml != null ? xml : new String(bytes, StandardCharsets.UTF_8);
                        data.put("decodedXml", xml != null);
                        data.put("totalChars", text.length());
                        boolean truncated = text.length() > maxChars;
                        if (truncated) {
                            text = text.substring(0, maxChars);
                        }
                        data.put("content", text);
                        data.put("truncated", truncated);
                    } else if (McpArgs.booleanValue(args, "includeBinary", false)
                            && bytes.length <= MAX_HEX_BYTES) {
                        data.put("base64", Base64.getEncoder().encodeToString(bytes));
                    }
                    return McpToolResult.ok(data);
                });
    }

    // 普通 class 读取保留原 MCP 错误码, 原生 DEX 不在反编译前要求 class 可用.
    static byte[] sourceBytes(ClassResolver.ResolvedClass resolved, DecompilerTypeEnum engine) {
        return ClassSourceService.usesDex(resolved.workspace(), engine)
                && resolved.workspace().dexInput(resolved.fullPath()).isPresent() ? null : readClassBytes(resolved);
    }

    private static byte[] readClassBytes(ClassResolver.ResolvedClass resolved) {
        byte[] bytes = readNodeBytes(resolved.workspace(), resolved.node());
        if (bytes == null || bytes.length == 0) {
            throw new McpToolException("CLASS_NOT_FOUND",
                    "Unable to read class bytes: " + resolved.fullPath(), Map.of());
        }
        return bytes;
    }

    private static byte[] readNodeBytes(Workspace workspace, FileTreeNode node) {
        try {
            byte[] bytes = WorkspaceByteReader.readNodeBytes(workspace, node, true);
            return bytes == null ? new byte[0] : bytes;
        } catch (IOException e) {
            throw new McpToolException("RESOURCE_NOT_FOUND",
                    "Unable to read resource: " + node.getFullPath(), Map.of());
        }
    }

    static DecompilerTypeEnum parseEngine(Map<String, Object> args,
                                                  DecompilerTypeEnum fallback) {
        String value = McpArgs.optionalString(args, "engine", "");
        if (value.isBlank()) {
            return fallback == null ? DecompilerTypeEnum.BDEC : fallback;
        }
        return McpArgs.parseEngine(value);
    }

    private static List<Map<String, Object>> members(List<ClassFileMetadata.MemberInfo> members,
                                                     int maxItems) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (ClassFileMetadata.MemberInfo member : members.subList(0, Math.min(maxItems,
                members.size()))) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", member.name());
            item.put("descriptor", member.descriptor());
            item.put("accessFlags", member.accessFlags());
            result.add(item);
        }
        return result;
    }

    private static List<Map<String, Object>> dependencies(Workspace workspace,
                                                          List<String> referenced, int maxItems) {
        List<Map<String, Object>> result = new ArrayList<>();
        WorkspaceIndex index = workspace.getIndex();
        for (String internalName : referenced.subList(0, Math.min(maxItems, referenced.size()))) {
            boolean present = workspace.findNodeByPath(internalName + ".class") != null
                    || (index != WorkspaceIndex.EMPTY && index.findClass(internalName) != null);
            result.add(Map.of("internalName", internalName, "inWorkspace", present));
        }
        return result;
    }

    private static List<Map<String, Object>> comments(ClassResolver.ResolvedClass resolved,
                                                      int maxItems) {
        String hash = CommentScope.workspaceHash(resolved.workspace());
        List<CommentData> comments = CommentManager.load(hash, resolved.fullPath());
        List<Map<String, Object>> result = new ArrayList<>();
        for (CommentData comment : comments.subList(0, Math.min(maxItems, comments.size()))) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("line", comment.line());
            item.put("memberSignature", comment.memberSignature());
            item.put("style", comment.style().name());
            item.put("text", comment.text());
            item.put("author", comment.author());
            item.put("time", comment.time());
            result.add(item);
        }
        return result;
    }

    // 只在反汇编器记录的真实方法区间内分页, 不按文本猜测重载或结束位置.
    private static Map<String, Object> smaliMethod(DexDisassembly.Listing listing, String method, int startLine,
                                                    int startColumn, int lineCount, int maxChars) {
        int paren = method.indexOf('(');
        String name = paren < 0 ? method : method.substring(0, paren).strip();
        String descriptor = paren < 0 ? "" : method.substring(paren);
        // 歧义提示不回传整类所有重载, 也不为行表虚构访问标志.
        var candidates = listing.methods().stream()
                .filter(item -> name.isEmpty() || item.name().equals(name))
                .filter(item -> descriptor.isEmpty() || item.descriptor().equals(descriptor))
                .limit(10).toList();
        if (candidates.isEmpty()) {
            throw new McpToolException("METHOD_NOT_FOUND", "No matching DEX method", Map.of());
        }
        if (candidates.size() > 1) {
            var preview = candidates.stream().filter(item -> item.name().length() + item.descriptor().length() <= 1000)
                    .map(item -> Map.of("name", item.name(), "descriptor", item.descriptor())).toList();
            throw new McpToolException("AMBIGUOUS_METHOD", "Specify DEX method name+descriptor",
                    Map.of("candidates", preview));
        }
        var range = candidates.getFirst();
        // 行表为零基半开区间, MCP 使用从 1 开始的绝对行号.
        String text = String.join("\n", listing.text().lines().skip(range.start())
                .limit(range.end() - range.start()).toList());
        var data = sourceSlice(text, range.start() + 1, startLine, startColumn, lineCount, maxChars);
        data.put("totalLines", lineCount(listing.text()));
        data.put("method", range.name());
        data.put("methodDescriptor", range.descriptor());
        return data;
    }

    // 统计源码行数
    static int lineCount(String source) {
        if (source == null || source.isEmpty()) {
            return 0;
        }
        return (int) source.lines().count() + (source.endsWith("\n") || source.endsWith("\r") ? 1 : 0);
    }

    // 优先按整行分页. 超长单行以 UTF-16 列续读, 不跳过被 maxChars 截断的内容.
    static Map<String, Object> sourceSlice(String source, int firstLine, int startLine, int startColumn,
                                           int lineCount, int maxChars) {
        String[] lines = source.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        int start = Math.clamp(startLine - firstLine, 0, lines.length);
        int limit = (int) Math.min(lines.length, (long) start + lineCount);
        int next = start;
        int column = 0;
        var content = new StringBuilder();
        while (next < limit) {
            String line = lines[next];
            int from = next == start ? startColumn : 0;
            if (from > line.length()) {
                throw new McpToolException("INVALID_ARGUMENT", "startColumn exceeds line length", Map.of());
            }
            int remaining = maxChars - content.length();
            if (next > start) {
                if (line.length() >= remaining) {
                    break;
                }
                content.append('\n');
            } else if (line.length() - from > remaining) {
                column = from + remaining;
                if (Character.isHighSurrogate(line.charAt(column - 1))) {
                    column--;
                }
                content.append(line, from, column);
                break;
            }
            content.append(line, from, line.length());
            next++;
        }
        boolean more = next < lines.length;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("content", content.toString());
        data.put("startLine", firstLine + start);
        data.put("startColumn", startColumn);
        data.put("endLine", firstLine + next - (column == 0 ? 1 : 0));
        data.put("totalLines", lines.length);
        data.put("truncated", next < limit);
        data.put("hasMore", more);
        data.put("nextStartLine", more ? firstLine + next : null);
        data.put("nextStartColumn", more ? column : null);
        return data;
    }

    private static String hexDump(byte[] bytes, int start, int end) {
        StringBuilder builder = new StringBuilder();
        for (int offset = start; offset < end; offset += 16) {
            builder.append(String.format("%08x  ", offset));
            for (int i = 0; i < 16; i++) {
                if (offset + i < end) {
                    builder.append(String.format("%02x ", bytes[offset + i]));
                } else {
                    builder.append("   ");
                }
                if (i == 7) {
                    builder.append(' ');
                }
            }
            builder.append(" |");
            for (int i = 0; i < 16 && offset + i < end; i++) {
                int value = bytes[offset + i] & 0xFF;
                builder.append(value >= 0x20 && value <= 0x7E ? (char) value : '.');
            }
            builder.append("|\n");
        }
        return builder.toString();
    }

    private static String truncate(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "\n...[truncated]";
    }
}
