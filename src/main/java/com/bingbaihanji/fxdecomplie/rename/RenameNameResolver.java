package com.bingbaihanji.fxdecomplie.rename;

import com.bingbaihanji.fxdecomplie.constants.RenameTypes;
import com.bingbaihanji.fxdecomplie.util.collection.ArraySet;
import com.bingbaihanji.fxdecomplie.util.jvm.ClassNameUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 重命名名称解析:标识符校验、内部名规范化、显示名/原始名与链式映射解析
 *
 * @author bingbaihanji
 * @date 2026-07-03
 */
final class RenameNameResolver {

    /** Java 保留关键字/字面量集合,这些名称不能作为标识符使用 */
    static final Set<String> RESERVED_NAMES = Set.of(
            "_", "abstract", "assert", "boolean", "break", "byte", "case", "catch",
            "char", "class", "const", "continue", "default", "do", "double", "else",
            "enum", "extends", "false", "final", "finally", "float", "for", "goto",
            "if", "implements", "import", "instanceof", "int", "interface", "long",
            "native", "new", "null", "package", "private", "protected", "public",
            "return", "short", "static", "strictfp", "super", "switch", "synchronized",
            "this", "throw", "throws", "transient", "true", "try", "void", "volatile",
            "while");

    private RenameNameResolver() {
        throw new AssertionError("utility class");
    }

    /** 校验 Java 标识符合法性 */
    static boolean isValidName(String name) {
        if (name == null || name.isEmpty() || RESERVED_NAMES.contains(name)) {
            return false;
        }
        int offset = 0;
        int first = name.codePointAt(offset);
        if (!Character.isJavaIdentifierStart(first)) {
            return false;
        }
        offset += Character.charCount(first);
        while (offset < name.length()) {
            int codePoint = name.codePointAt(offset);
            if (!Character.isJavaIdentifierPart(codePoint)) {
                return false;
            }
            offset += Character.charCount(codePoint);
        }
        return true;
    }

    static String normalizeInternalName(String className) {
        return ClassNameUtil.normalizeInternalName(className);
    }

    static boolean sameInternalClassName(String left, String right) {
        return ClassNameUtil.sameInternalName(left, right);
    }

    static String stripContainerClassPrefix(String internalName) {
        return ClassNameUtil.stripContainerClassPrefix(internalName);
    }

    static String simpleClassName(String internalName) {
        return ClassNameUtil.simpleName(internalName);
    }

    static String packageName(String internalName) {
        return ClassNameUtil.packageName(internalName);
    }

    static String visibleClassLeaf(String internalName) {
        String simple = simpleClassName(internalName);
        int dollar = simple.lastIndexOf('$');
        return dollar >= 0 ? simple.substring(dollar + 1) : simple;
    }

    /**
     * 应用类重命名:将内部名中的旧名替换为新名
     *
     * <p>支持两种情况:
     * <ol>
     *   <li>简单名完全匹配 oldName → 整体替换(内部类时保留外部类前缀 $)</li>
     *   <li>简单名的最后一节($ 后)匹配 oldName → 只替换最后一段</li>
     * </ol>
     * 替换后保持包路径不变</p>
     */
    static String renamedClassInternalName(String internalName, String oldName, String newName) {
        int slash = internalName.lastIndexOf('/');
        String pkg = slash >= 0 ? internalName.substring(0, slash + 1) : "";
        String simple = slash >= 0 ? internalName.substring(slash + 1) : internalName;
        String renamedSimple;
        if (simple.equals(oldName)) {
            // 简单名完全匹配:替换整体,内部类保留 $ 前缀
            int dollar = oldName.lastIndexOf('$');
            renamedSimple = dollar >= 0 ? oldName.substring(0, dollar + 1) + newName : newName;
        } else {
            // 只匹配最后一节(内部类最内层名)
            int dollar = simple.lastIndexOf('$');
            if (dollar >= 0 && simple.substring(dollar + 1).equals(oldName)) {
                renamedSimple = simple.substring(0, dollar + 1) + newName;
            } else {
                renamedSimple = newName;
            }
        }
        return pkg + renamedSimple;
    }

    /**
     * 解析多层类重命名链,返回最终的内部名
     *
     * <p>例如:a → B → C,输入内部名包含 "a" 时,依次应用映射直到不再变化
     * 使用 seen 集合防止循环引用导致的无限循环</p>
     */
    static String renamedInternalName(String internalName, List<RenameEntry> entries) {
        String result = normalizeInternalName(internalName);
        if (result.isBlank() || entries == null || entries.isEmpty()) {
            return result;
        }
        Set<String> seen = new ArraySet<>();
        for (int step = 0; step < entries.size(); step++) {
            String key = normalizeInternalName(result);
            if (!seen.add(key)) {
                break; // 检测到循环,终止
            }
            RenameEntry entry = findLastClassEntryTargeting(entries, result);
            if (entry == null) {
                break;
            }
            String next = normalizeInternalName(renamedClassInternalName(
                    result, entry.oldName(), entry.newName()));
            if (sameInternalClassName(next, result)) {
                break; // 替换后无变化,终止
            }
            result = next;
        }
        return result;
    }

    private static RenameEntry findLastClassEntryTargeting(List<RenameEntry> entries,
                                                           String internalName) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            RenameEntry entry = entries.get(i);
            if (RenameTypes.CLASS.equals(entry.type())
                    && classEntryTargetsInternalName(entry, internalName)) {
                return entry;
            }
        }
        return null;
    }

    /**
     * 判断 class rename 条目是否针对给定的内部类名
     *
     * <p>仅按 className 字段精确匹配不按 oldName(简单名)回退匹配,
     * 因为混淆代码中大量类共享相同简单名(如 a b),会导致跨包误匹配</p>
     */
    static boolean classEntryTargetsInternalName(RenameEntry entry, String internalName) {
        if (entry == null || !RenameTypes.CLASS.equals(entry.type())) {
            return false;
        }
        String normalized = normalizeInternalName(internalName);
        String entryClass = normalizeInternalName(entry.className());
        return !entryClass.isBlank() && sameInternalClassName(entryClass, normalized);
    }

    /**
     * 构建显示名 → 原始内部名候选列表的映射
     *
     * <p>该映射用于反向查找:给定一个显示类名,找出所有可能的原始内部名
     * 会注册多个别名变体(斜杠形 包名+新名 叶子名),以应对短名冲突场景</p>
     */
    static Map<String, List<String>> buildOriginalByDisplayName(List<RenameEntry> entries) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        Set<String> originals = new LinkedHashSet<>();
        Map<String, List<RenameEntry>> classEntriesByOriginal = new LinkedHashMap<>();
        for (RenameEntry entry : entries) {
            if (!RenameTypes.CLASS.equals(entry.type()) || entry.className().isBlank()) {
                continue;
            }
            String original = normalizeInternalName(entry.className());
            originals.add(original);
            classEntriesByOriginal.computeIfAbsent(original, key -> new ArrayList<>()).add(entry);
        }
        for (String original : originals) {
            String renamed = normalizeInternalName(renamedInternalName(original, entries));
            putOriginalAlias(result, renamed, original);
            putOriginalAlias(result, renamed.replace('$', '/'), original);
            putOriginalAlias(result, visibleClassLeaf(renamed), original);
            String pkg = packageName(original);
            for (RenameEntry entry : classEntriesByOriginal.getOrDefault(original, List.of())) {
                putOriginalAlias(result, entry.newName(), original);
                if (!pkg.isBlank()) {
                    putOriginalAlias(result, pkg + "/" + entry.newName(), original);
                }
            }
        }
        Map<String, List<String>> immutable = new LinkedHashMap<>();
        result.forEach((alias, candidates) -> immutable.put(alias, List.copyOf(candidates)));
        return Collections.unmodifiableMap(immutable);
    }

    private static void putOriginalAlias(Map<String, List<String>> result, String alias, String original) {
        String normalizedAlias = normalizeInternalName(alias);
        String normalizedOriginal = normalizeInternalName(original);
        if (!normalizedAlias.isBlank() && !normalizedOriginal.isBlank()) {
            result.computeIfAbsent(normalizedAlias, key -> new ArrayList<>());
            List<String> originals = result.get(normalizedAlias);
            if (!originals.contains(normalizedOriginal)) {
                originals.add(normalizedOriginal);
            }
        }
    }

    /** 返回显示类名可能对应的真实 class 内部名,短名冲突时保留所有候选 */
    static List<String> originalInternalNameCandidates(String internalName,
                                                       Map<String, List<String>> originalByDisplay) {
        String normalized = normalizeInternalName(internalName);
        if (normalized.isBlank()) {
            return List.of();
        }
        Map<String, List<String>> byDisplay = originalByDisplay == null ? Map.of() : originalByDisplay;
        List<String> direct = byDisplay.get(normalized);
        if (direct != null && !direct.isEmpty()) {
            return direct;
        }
        String slashVariant = normalized.replace('$', '/');
        direct = byDisplay.get(slashVariant);
        if (direct != null && !direct.isEmpty()) {
            return direct;
        }
        if (!normalized.contains("/")) {
            direct = byDisplay.get(visibleClassLeaf(normalized));
            if (direct != null && !direct.isEmpty()) {
                return direct;
            }
        }
        return List.of();
    }

    /** 将显示名 → 原始名候选列表映射压缩为每个显示名取第一个候选的不可变 Map */
    static Map<String, String> firstOriginalNamesByDisplay(Map<String, List<String>> candidates) {
        if (candidates.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        candidates.forEach((display, originals) -> {
            if (originals != null && !originals.isEmpty()) {
                result.put(display, originals.getFirst());
            }
        });
        return Collections.unmodifiableMap(new LinkedHashMap<>(result));
    }

    /** 根据旧名称查找重命名 */
    static String findNewName(String className, String oldName, List<RenameEntry> entries) {
        String normalizedClass = normalizeInternalName(className);
        for (RenameEntry e : entries) {
            if (sameInternalClassName(e.className(), normalizedClass) && e.oldName().equals(oldName)) {
                return e.newName();
            }
        }
        return null;
    }
}
