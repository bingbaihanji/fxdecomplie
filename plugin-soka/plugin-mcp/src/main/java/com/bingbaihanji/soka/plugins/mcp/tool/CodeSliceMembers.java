package com.bingbaihanji.soka.plugins.mcp.tool;

import com.bingbaihanji.soka.model.workspace.ClassIndexEntry;
import com.bingbaihanji.soka.model.workspace.Workspace;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;
import com.bingbaihanji.soka.service.navigation.JavaSymbolResolver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/** 按容器路径定位源码归属. 类摘要和成员页只使用索引元数据. */
final class CodeSliceMembers {
    // 单页签名字符预算, 超长描述符不能按半个签名返回.
    private static final int PAGE_CHARS = 16_000;

    // 禁止实例化.
    private CodeSliceMembers() {
        throw new AssertionError("utility class");
    }

    // 容器路径可能映射到同一内部名, 显式指定路径时以该条目为准.
    static ClassIndexEntry entry(WorkspaceIndex index, ClassResolver.ResolvedClass resolved) {
        return entry(index, resolved.fullPath());
    }

    // 索引别名可能先于实际路径注册, 不接受指向其他容器的别名.
    private static ClassIndexEntry entry(WorkspaceIndex index, String path) {
        var entry = index.findClass(path);
        if (entry != null && path.equals(entry.fullPath())) {
            return entry;
        }
        return index.classes().stream().filter(item -> path.equals(item.fullPath()))
                .findFirst().orElseThrow(() -> new McpToolException("CLASS_NOT_FOUND",
                        "Class is not indexed", Map.of("fullPath", path)));
    }

    // 只向外层定位器提供同一容器内的候选, 真正的父类关系仍由字节码属性决定.
    static String sourcePath(WorkspaceIndex index, String path) {
        var owner = entry(index, path);
        String name = owner.internalName();
        String suffix = name + ".class";
        if (owner.dexInfo() != null || !name.contains("$") || !path.endsWith(suffix)) {
            return path;
        }
        // 连同嵌套归档分隔符和 BOOT-INF/classes 等目录完整保留路径前缀.
        String prefix = path.substring(0, path.length() - suffix.length());
        var family = index.classes().stream().filter(candidate -> {
            String outer = candidate.internalName();
            if (outer.length() >= name.length()) {
                return candidate == owner;
            }
            return name.charAt(outer.length()) == '$' && name.startsWith(outer)
                    && candidate.fullPath().equals(prefix + outer + ".class");
        }).toList();
        return JavaSymbolResolver.sourcePath(WorkspaceIndex.buildFromCache(family), path);
    }

    // 文件树也会为嵌套归档注册短路径别名, 加载前再次确认没有切换容器.
    static ClassResolver.ResolvedClass resolveSource(Workspace workspace, String path) {
        var resolved = ClassResolver.resolve(workspace, path);
        if (!path.equals(resolved.fullPath())) {
            throw new McpToolException("AMBIGUOUS_CLASS", "Source path resolves to another container",
                    Map.of("fullPath", path));
        }
        return resolved;
    }

    // 每组分别限量, 防止大量方法挤掉字段和内部类摘要.
    static McpToolResult summary(WorkspaceIndex index, ClassIndexEntry owner, int maxItems) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("fullPath", owner.fullPath());
        data.put("internalName", owner.internalName());
        data.put("superName", owner.superName());
        group(data, "interfaces", owner.interfaces().stream(), maxItems);
        group(data, "methods", members(index, owner, "method").map(Member::signature), maxItems);
        group(data, "fields", members(index, owner, "field").map(Member::signature), maxItems);
        group(data, "innerClasses", members(index, owner, "inner").map(Member::name), maxItems);
        return McpToolResult.ok(data);
    }

    // 统计索引总数, 只保留预算内的签名前缀.
    private static void group(Map<String, Object> data, String key, Stream<String> values, int limit) {
        List<String> items = new ArrayList<>();
        int remaining = PAGE_CHARS / 4;
        int total = 0;
        var iterator = values.iterator();
        while (iterator.hasNext()) {
            String value = iterator.next();
            if (items.size() == total && total < limit && value.length() <= remaining) {
                items.add(value);
                remaining -= value.length();
            }
            total++;
        }
        data.put(key, items);
        data.put(key + "Total", total);
        data.put(key + "Truncated", total > items.size());
    }

    // 名称过滤在分页之前完成. 续读偏移按实际返回条数而不是请求上限计算.
    static McpToolResult list(WorkspaceIndex index, ClassIndexEntry owner, Map<String, Object> args) {
        String kind = McpArgs.optionalString(args, "kind", "all");
        String filter = McpArgs.optionalString(args, "filter", "").toLowerCase(Locale.ROOT);
        boolean namesOnly = McpArgs.booleanValue(args, "namesOnly", false);
        int offset = McpArgs.intValue(args, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = McpArgs.intValue(args, "limit", 50, 1, 200);
        List<Object> items = new ArrayList<>();
        int total = 0;
        int remaining = PAGE_CHARS;
        var iterator = members(index, owner, kind).iterator();
        while (iterator.hasNext()) {
            var member = iterator.next();
            if (!filter.isEmpty() && !member.name().toLowerCase(Locale.ROOT).contains(filter)) {
                continue;
            }
            if (total++ < offset || items.size() >= limit || remaining < 0) {
                continue;
            }
            remaining -= member.name().length() + (namesOnly ? 0 : member.descriptor().length());
            if (remaining >= 0) {
                items.add(namesOnly ? member.name() : member.data());
            } else if (items.isEmpty()) {
                throw new McpToolException("RESULT_TOO_LARGE", "Member exceeds page budget", Map.of("offset", offset));
            }
        }
        int end = offset + items.size();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("fullPath", owner.fullPath());
        data.put("internalName", owner.internalName());
        data.put("items", items);
        data.put("total", total);
        data.put("offset", offset);
        data.put("limit", limit);
        data.put("hasMore", end < total);
        data.put("nextOffset", end < total ? end : null);
        return McpToolResult.ok(data);
    }

    // 索引不含 InnerClasses 属性, 仅按二进制名称前缀列出候选, 不推断源码归属.
    private static Stream<Member> members(WorkspaceIndex index, ClassIndexEntry owner, String kind) {
        return switch (kind) {
            case "method" -> owner.methods().stream().map(m -> new Member(kind, m.name(), m.descriptor()));
            case "field" -> owner.fields().stream().map(m -> new Member(kind, m.name(), m.descriptor()));
            case "inner" -> {
                String prefix = owner.internalName() + "$";
                yield index.classes().stream().map(ClassIndexEntry::internalName).filter(n -> n.startsWith(prefix))
                        .map(n -> new Member(kind, n, ""));
            }
            case "all" -> Stream.concat(members(index, owner, "method"),
                    Stream.concat(members(index, owner, "field"), members(index, owner, "inner")));
            default -> throw new McpToolException("INVALID_ARGUMENT", "Unknown member kind", Map.of());
        };
    }

    /** 保留原始名称和描述符, 同名重载在分页时不合并. */
    private record Member(String kind, String name, String descriptor) {
        // 摘要签名可直接用于方法选择或拼接用法查询.
        private String signature() {
            return name + (kind.equals("field") ? ":" : "") + descriptor;
        }

        // 内部类直接以内部名定位, 不附带空描述符.
        private Map<String, String> data() {
            return descriptor.isEmpty() ? Map.of("kind", kind, "name", name)
                    : Map.of("kind", kind, "name", name, "descriptor", descriptor);
        }
    }
}
