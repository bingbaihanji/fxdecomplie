package com.bingbaihanji.soka.ui.uml;

import com.bingbaihanji.soka.api.util.ClassNameUtil;
import com.bingbaihanji.soka.model.workspace.WorkspaceIndex;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 从目标类出发 BFS 构建「聚焦」UML 类图(继承/实现层级).
 *
 * <p>向上:父类链(GENERALIZATION)+ 接口实现(REALIZATION)及接口继承(GENERALIZATION),均带成员;
 * 向下:仅目标类的直接子类 / 目标接口的实现者,各带成员.
 * 字段类型补充为关联(ASSOCIATION),方法参数/返回值与注解补充为依赖(DEPENDENCY).
 * JDK 类型不建节点;解析不到的类建「仅类名」标记框.</p>
 */
public final class UmlDiagramBuilder {

    /** 类节点数量上限 */
    public static final int MAX_CLASSES = 100;

    /** 关系展开深度上限 */
    public static final int MAX_DEPTH = 20;

    /** 非继承关系只从目标附近展开,避免大工程图爆炸 */
    private static final int MAX_MEMBER_RELATION_DEPTH = 1;

    private UmlDiagramBuilder() {
        throw new AssertionError("utility class");
    }

    /**
     * 构建 UML 类图.
     *
     * @param targetInternalName 目标类内部名称(如 com/example/OrderServiceImpl)
     * @param targetBytes        目标类字节码,优先于索引读取
     * @param index              工作区索引,可为 {@link WorkspaceIndex#EMPTY}
     * @return 类图;目标不可解析返回 null
     */
    public static UmlDiagram build(String targetInternalName, byte[] targetBytes, WorkspaceIndex index) {
        if (targetInternalName == null || targetInternalName.isBlank()) {
            return null;
        }
        String requested = ClassNameUtil.normalizeInternalName(targetInternalName);
        byte[] rootBytes = (targetBytes == null || targetBytes.length == 0)
                ? (index == null ? null : index.getClassBytes(requested))
                : targetBytes;
        if (rootBytes == null || rootBytes.length == 0) {
            return null;
        }

        // 编辑器传入的可能是 BOOT-INF/classes/...class. 节点, 关系和布局必须共用 this_class.
        var root = UmlClassExtractor.extract(requested, rootBytes);
        if (root == null) {
            return null;
        }
        String target = root.internalName();
        Map<String, UmlClass> byName = new LinkedHashMap<>();
        List<UmlRelation> relations = new ArrayList<>();
        Set<String> seenRelations = new LinkedHashSet<>();
        Set<String> queued = new LinkedHashSet<>();
        Map<String, Integer> depth = new HashMap<>();
        Deque<String> queue = new ArrayDeque<>();

        queued.add(target);
        depth.put(target, 0);
        queue.add(target);

        while (!queue.isEmpty() && byName.size() < MAX_CLASSES) {
            String name = queue.removeFirst();
            if (byName.containsKey(name)) {
                continue;
            }
            int d = depth.getOrDefault(name, 0);

            UmlClass uml = name.equals(target) ? root
                    : UmlClassExtractor.extract(name, index == null ? null : index.getClassBytes(name));
            if (uml == null) {
                byName.put(name, marker(name));
                continue;
            }
            byName.put(name, uml);
            if (d >= MAX_DEPTH) {
                continue; // 仅显示,不再向上/向下展开
            }

            // 向上:父类链(继承)
            if (uml.superName() != null && !UmlTypeNameUtil.isJdk(uml.superName())) {
                addRelation(relations, seenRelations, name, uml.superName(), RelationType.GENERALIZATION, null, null);
                enqueue(uml.superName(), d + 1, queued, queue, depth);
            }
            // 仅类到接口是实现. 子接口到父接口与类继承一样是泛化.
            RelationType interfaceEdge = uml.kind() == ClassKind.INTERFACE || uml.kind() == ClassKind.ANNOTATION
                    ? RelationType.GENERALIZATION : RelationType.REALIZATION;
            for (String itf : uml.interfaces()) {
                if (UmlTypeNameUtil.isJdk(itf)) {
                    continue;
                }
                addRelation(relations, seenRelations, name, itf, interfaceEdge, null, null);
                enqueue(itf, d + 1, queued, queue, depth);
            }
            if (d <= MAX_MEMBER_RELATION_DEPTH) {
                addMemberRelations(uml, d, target, index, relations, seenRelations, queued, queue, depth);
            }
            // 向下:仅目标类的直接子类/实现者
            if (index != null && d == 0) {
                for (String child : index.subclassesByParent().getOrDefault(name, List.of())) {
                    if (UmlTypeNameUtil.isJdk(child) || child.equals(name)) {
                        continue;
                    }
                    // 在处理子节点时按其真实类型建立边, 不根据父节点猜测.
                    enqueue(child, d + 1, queued, queue, depth);
                }
            }
        }
        /*
         * 节点上限、字节码读取失败或索引发生变化时，队列中可能仍有尚未落
         * 入 byName 的关系目标。渲染器无法为这类关系定位端点，不能把它们
         * 作为悬空连线输出。
         */
        Set<String> nodeNames = byName.keySet();
        // getter/setter 和字段指向同一类时保留关联, 不再叠加一条方法依赖.
        Set<Endpoints> structural = new LinkedHashSet<>();
        Set<Endpoints> many = new LinkedHashSet<>();
        for (var relation : relations) {
            var pair = new Endpoints(relation.from(), relation.to());
            if (relation.type() != RelationType.DEPENDENCY) {
                structural.add(pair);
            }
            if ("*".equals(relation.toCardinality())) {
                many.add(pair);
            }
        }
        List<UmlRelation> validRelations = relations.stream()
                .filter(r -> nodeNames.contains(r.from()) && nodeNames.contains(r.to()))
                .filter(r -> r.type() != RelationType.DEPENDENCY
                        || !structural.contains(new Endpoints(r.from(), r.to())))
                .filter(r -> r.type() != RelationType.ASSOCIATION || r.toCardinality() != null
                        || !many.contains(new Endpoints(r.from(), r.to())))
                .toList();
        return new UmlDiagram(target, List.copyOf(byName.values()), validRelations);
    }

    /** 方向参与去重, 双向字段引用仍然是两条独立的关系. */
    private record Endpoints(String from, String to) { }

    // 字段持有类型属于关联, 仅出现在方法签名或注解中的类型属于依赖.
    private static void addMemberRelations(UmlClass uml, int d, String target, WorkspaceIndex index,
                                           List<UmlRelation> relations, Set<String> seenRelations,
                                           Set<String> queued, Deque<String> queue,
                                           Map<String, Integer> depth) {
        if (index == null || index == WorkspaceIndex.EMPTY) {
            return;
        }
        String source = uml.internalName();
        for (UmlField field : uml.fields()) {
            var targets = new LinkedHashSet<FieldTarget>();
            collectFieldTargets(field.type(), index, false, targets);
            for (var related : targets) {
                if (related.name().equals(source)) {
                    continue;
                }
                addRelation(relations, seenRelations, source, related.name(), related.kind(), null,
                        related.many() ? "*" : null);
                enqueueRelated(related.name(), d + 1, target, queued, queue, depth);
            }
        }
        for (UmlMethod method : uml.methods()) {
            for (String param : method.params()) {
                addDependency(source, param, d, target, index, relations, seenRelations, queued, queue, depth);
            }
            if (!method.isConstructor()) {
                addDependency(source, method.returnType(), d, target, index, relations, seenRelations, queued, queue, depth);
            }
        }
        for (String annotation : uml.annotationNames()) {
            String related = resolveType(annotation, index);
            if (related != null && !related.equals(source)) {
                addRelation(relations, seenRelations, source, related,
                        RelationType.DEPENDENCY, null, null);
                enqueueRelated(related, d + 1, target, queued, queue, depth);
            }
        }
    }

    /** 容器基数只传给直接持有的元素, 不是所有嵌套泛型参数. */
    private record FieldTarget(String name, RelationType kind, boolean many) { }

    // List<Box<Foo>> 持有多个 Box, 仅依赖 Foo. Optional<List<Foo>> 仍然持有多个 Foo.
    private static void collectFieldTargets(String type, WorkspaceIndex index, boolean multiple,
                                            Set<FieldTarget> targets) {
        String value = type.trim().replaceFirst("^\\? (?:extends|super) ", "");
        String raw = rawType(value);
        boolean many = multiple || value.endsWith("[]");
        String direct = resolveType(raw, index);
        if (direct != null && !isTypeVariableName(raw)) {
            targets.add(new FieldTarget(direct, RelationType.ASSOCIATION, many));
        }
        int start = value.indexOf('<');
        if (start < 0) {
            return;
        }
        boolean collection = UmlTypeNameUtil.isCollectionType(raw);
        if (!collection && !raw.equals("java.util.Optional")) {
            for (String parameter : relationTargets(value, index)) {
                if (!parameter.equals(direct)) {
                    targets.add(new FieldTarget(parameter, RelationType.DEPENDENCY, false));
                }
            }
            return;
        }
        int depth = 0;
        int first = start + 1;
        for (int i = first; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (depth == 0 && (ch == ',' || ch == '>')) {
                collectFieldTargets(value.substring(first, i), index, many || collection, targets);
                if (ch == '>') {
                    break;
                }
                first = i + 1;
            } else if (ch == '<') {
                depth++;
            } else if (ch == '>') {
                depth--;
            }
        }
    }

    private static void addDependency(String source, String type, int d, String target, WorkspaceIndex index,
                                      List<UmlRelation> relations, Set<String> seenRelations,
                                      Set<String> queued, Deque<String> queue,
                                      Map<String, Integer> depth) {
        for (String related : relationTargets(type, index)) {
            if (related.equals(source)) {
                continue;
            }
            addRelation(relations, seenRelations, source, related,
                    RelationType.DEPENDENCY, null, null);
            enqueueRelated(related, d + 1, target, queued, queue, depth);
        }
    }

    private static List<String> relationTargets(String type, WorkspaceIndex index) {
        if (type == null || type.isBlank()) {
            return List.of();
        }
        Set<String> targets = new LinkedHashSet<>();
        for (String candidate : typeCandidates(type)) {
            String resolved = resolveType(candidate, index);
            if (resolved != null && !UmlTypeNameUtil.isJdk(resolved)) {
                targets.add(resolved);
            }
        }
        return List.copyOf(targets);
    }

    // 删除泛型实参但保留内部类的二进制名称, 例如 Outer<T>$Inner<U>.
    private static String rawType(String type) {
        var result = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < type.length(); i++) {
            char ch = type.charAt(i);
            if (ch == '<') {
                depth++;
            } else if (ch == '>') {
                depth--;
            } else if (depth == 0 && ch != '[' && ch != ']') {
                result.append(ch);
            }
        }
        return result.toString();
    }

    private static List<String> typeCandidates(String type) {
        String normalized = type.replace("[]", "");
        List<String> result = new ArrayList<>();
        if (normalized.contains(">$")) {
            result.add(rawType(normalized));
        }
        StringBuilder token = new StringBuilder();
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            if (Character.isJavaIdentifierPart(ch) || ch == '.' || ch == '/' || ch == '$') {
                token.append(ch);
            } else {
                addTypeCandidate(result, token);
            }
        }
        addTypeCandidate(result, token);
        return result;
    }

    private static void addTypeCandidate(List<String> result, StringBuilder token) {
        if (token.isEmpty()) {
            return;
        }
        String value = token.toString();
        token.setLength(0);
        /*
         * 单字符大写标识符是 Java 泛型类型变量的常见形式(T/E/K/V/X)，
         * 不应因为工作区恰好存在同名 class 而创建幽灵关系。其它裸名称仍
         * 保留，兼容默认包中的真实类。
         */
        if (!isTypeVariableName(value) && UmlTypeNameUtil.isUMLClassType(value)) {
            result.add(value);
        }
    }

    private static boolean isTypeVariableName(String value) {
        return value.length() == 1 && Character.isUpperCase(value.charAt(0));
    }

    private static String resolveType(String type, WorkspaceIndex index) {
        if (index == null || type == null || type.isBlank()) {
            return null;
        }
        String internal = normalize(UmlTypeNameUtil.getElementType(type));
        if (internal.isBlank() || UmlTypeNameUtil.isJdk(internal)) {
            return null;
        }
        var entry = index.findClass(internal);
        return entry == null ? null : entry.internalName();
    }

    private static void enqueueRelated(String name, int d, String target, Set<String> queued,
                                       Deque<String> queue, Map<String, Integer> depth) {
        if (queued.size() >= MAX_CLASSES || name.equals(target)) {
            return;
        }
        enqueue(name, d, queued, queue, depth);
    }

    private static void addRelation(List<UmlRelation> relations, Set<String> seenRelations,
                                    String from, String to, RelationType type,
                                    String fromCardinality, String toCardinality) {
        String key = from + "|" + to + "|" + type + "|"
                + (fromCardinality == null ? "" : fromCardinality) + "|"
                + (toCardinality == null ? "" : toCardinality);
        if (seenRelations.add(key)) {
            relations.add(new UmlRelation(from, to, type, fromCardinality, toCardinality));
        }
    }

    private static void enqueue(String name, int d, Set<String> queued,
                                Deque<String> queue, Map<String, Integer> depth) {
        if (queued.add(name)) {
            depth.put(name, d);
            queue.add(name);
        }
    }

    /** 解析不到的类:仅类名标记框 */
    private static UmlClass marker(String internalName) {
        String simple = internalName;
        int idx = internalName.lastIndexOf('/');
        if (idx >= 0) {
            simple = internalName.substring(idx + 1);
        }
        return new UmlClass(internalName, "", simple, ClassKind.CLASS, false, false, false,
                List.of(), List.of(), null, List.of(), List.of());
    }

    /** 归一化为 JVM 内部名称:反斜杠转斜杠,点转斜杠(点分 FQCN → 内部名) */
    private static String normalize(String name) {
        return name.replace('\\', '/').replace('.', '/');
    }
}
