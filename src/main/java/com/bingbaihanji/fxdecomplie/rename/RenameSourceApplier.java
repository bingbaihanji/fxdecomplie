package com.bingbaihanji.fxdecomplie.rename;

import com.bingbaihanji.fxdecomplie.constants.RenameTypes;
import com.bingbaihanji.fxdecomplie.model.workspace.CodeMetadata;
import com.bingbaihanji.fxdecomplie.util.collection.ArrayMap;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 重命名应用器:将重命名条目应用到源码文本与代码元数据
 *
 * @author bingbaihanji
 * @date 2026-07-03
 */
final class RenameSourceApplier {

    /** 匹配 import 语句行 */
    private static final Pattern IMPORT_LINE_PATTERN = Pattern.compile(
            "(?m)^\\s*import\\s+(?:static\\s+)?([\\w.$]+(?:\\.\\*)?)\\s*;\\s*$");

    /** 匹配 package 声明行 */
    private static final Pattern PACKAGE_LINE_PATTERN = Pattern.compile(
            "(?m)^\\s*package\\s+([\\w.]+)\\s*;");

    private RenameSourceApplier() {
        throw new AssertionError("utility class");
    }

    /** 依次应用类重命名与普通条目重命名 */
    static String applyRenames(String sourceCode, List<RenameEntry> entries, String currentClass) {
        String source = applyClassRenames(sourceCode, entries, currentClass);
        return applyEntries(source, entries, currentClass);
    }

    /**
     * 将重命名条目应用到源码文本中
     *
     * <p>遍历源码,跳过注释和字符串字面量,对每个 Java 标识符查找匹配的重命名条目并替换
     * 替换时根据上下文(方法内/类上下文/限定名)和方法作用域选择合适的条目</p>
     */
    private static String applyEntries(String sourceCode, List<RenameEntry> entries,
                                       String currentClass) {
        if (entries.isEmpty()) {
            return sourceCode;
        }
        // 先解析源码中所有方法作用域,用于方法级别的精确替换
        List<JavaSourceScanner.MethodScope> scopes = JavaSourceScanner.findMethodScopes(
                sourceCode, RenameNameResolver.simpleClassName(currentClass));
        StringBuilder out = new StringBuilder(sourceCode.length());
        int i = 0;
        while (i < sourceCode.length()) {
            char ch = sourceCode.charAt(i);
            if (JavaSourceScanner.startsWith(sourceCode, i, "//")) {
                int end = sourceCode.indexOf('\n', i + 2);
                if (end < 0) {
                    out.append(sourceCode, i, sourceCode.length());
                    break;
                }
                out.append(sourceCode, i, end + 1);
                i = end + 1;
                continue;
            }
            if (JavaSourceScanner.startsWith(sourceCode, i, "/*")) {
                int end = sourceCode.indexOf("*/", i + 2);
                int next = end < 0 ? sourceCode.length() : end + 2;
                out.append(sourceCode, i, next);
                i = next;
                continue;
            }
            if (JavaSourceScanner.startsWith(sourceCode, i, "\"\"\"")) {
                int end = sourceCode.indexOf("\"\"\"", i + 3);
                int next = end < 0 ? sourceCode.length() : end + 3;
                out.append(sourceCode, i, next);
                i = next;
                continue;
            }
            if (ch == '"' || ch == '\'') {
                int next = JavaSourceScanner.skipQuoted(sourceCode, i, ch);
                out.append(sourceCode, i, next);
                i = next;
                continue;
            }
            if (Character.isJavaIdentifierStart(ch)) {
                int start = i;
                i++;
                while (i < sourceCode.length()
                        && Character.isJavaIdentifierPart(sourceCode.charAt(i))) {
                    i++;
                }
                String oldName = sourceCode.substring(start, i);
                String newName = chooseReplacement(sourceCode, start, i, oldName,
                        entries, currentClass, scopes);
                out.append(newName == null ? oldName : newName);
                continue;
            }
            out.append(ch);
            i++;
        }
        return out.toString();
    }

    /**
     * 将类重命名应用到源码中
     *
     * <p>分两步:先替换类声明中的类名,再替换源码中对该类的引用(类型使用 import 限定名等)
     * 跳过注释和字符串字面量,根据上下文(声明/构造器/类型使用/静态限定符)判断是否需要替换</p>
     */
    private static String applyClassRenames(String sourceCode, List<RenameEntry> entries,
                                            String currentClass) {
        if (sourceCode == null || sourceCode.isEmpty() || entries == null || entries.isEmpty()) {
            return sourceCode;
        }
        List<RenameEntry> classEntries = entries.stream()
                .map(RenameRepository::normalize)
                .filter(entry -> RenameTypes.CLASS.equals(entry.type()))
                .toList();
        if (classEntries.isEmpty()) {
            return sourceCode;
        }
        sourceCode = replaceDeclaredClassNames(sourceCode, classEntries, currentClass);
        StringBuilder out = new StringBuilder(sourceCode.length());
        int i = 0;
        while (i < sourceCode.length()) {
            char ch = sourceCode.charAt(i);
            if (JavaSourceScanner.startsWith(sourceCode, i, "//")) {
                int end = sourceCode.indexOf('\n', i + 2);
                if (end < 0) {
                    out.append(sourceCode, i, sourceCode.length());
                    break;
                }
                out.append(sourceCode, i, end + 1);
                i = end + 1;
                continue;
            }
            if (JavaSourceScanner.startsWith(sourceCode, i, "/*")) {
                int end = sourceCode.indexOf("*/", i + 2);
                int next = end < 0 ? sourceCode.length() : end + 2;
                out.append(sourceCode, i, next);
                i = next;
                continue;
            }
            if (JavaSourceScanner.startsWith(sourceCode, i, "\"\"\"")) {
                int end = sourceCode.indexOf("\"\"\"", i + 3);
                int next = end < 0 ? sourceCode.length() : end + 3;
                out.append(sourceCode, i, next);
                i = next;
                continue;
            }
            if (ch == '"' || ch == '\'') {
                int next = JavaSourceScanner.skipQuoted(sourceCode, i, ch);
                out.append(sourceCode, i, next);
                i = next;
                continue;
            }
            if (Character.isJavaIdentifierStart(ch)) {
                int start = i;
                i++;
                while (i < sourceCode.length()
                        && Character.isJavaIdentifierPart(sourceCode.charAt(i))) {
                    i++;
                }
                String token = sourceCode.substring(start, i);
                String replacement = classReplacementForToken(sourceCode, start, i,
                        token, classEntries, currentClass);
                out.append(replacement == null ? token : replacement);
                continue;
            }
            out.append(ch);
            i++;
        }
        return out.toString();
    }

    private static String replaceDeclaredClassNames(String sourceCode, List<RenameEntry> classEntries,
                                                    String currentClass) {
        String result = sourceCode;
        for (RenameEntry entry : classEntries) {
            if (!classEntryBelongsToCurrentSource(entry, currentClass)) {
                continue;
            }
            result = replaceDeclaredClassName(result, entry.oldName(), entry.newName());
            String ownerSimple = RenameNameResolver.simpleClassName(entry.className());
            if (!ownerSimple.equals(entry.oldName())) {
                result = replaceDeclaredClassName(result, ownerSimple, entry.newName());
            }
            int dollar = ownerSimple.lastIndexOf('$');
            if (dollar >= 0) {
                result = replaceDeclaredClassName(result, ownerSimple.substring(dollar + 1), entry.newName());
            }
            int oldDollar = entry.oldName().lastIndexOf('$');
            if (oldDollar >= 0) {
                result = replaceDeclaredClassName(result, entry.oldName().substring(oldDollar + 1), entry.newName());
            }
        }
        return result;
    }

    private static boolean classEntryBelongsToCurrentSource(RenameEntry entry, String currentClass) {
        String target = RenameNameResolver.normalizeInternalName(entry.className());
        String current = RenameNameResolver.normalizeInternalName(currentClass);
        String strippedTarget = RenameNameResolver.stripContainerClassPrefix(target);
        String strippedCurrent = RenameNameResolver.stripContainerClassPrefix(current);
        return !target.isBlank() && !current.isBlank()
                && (strippedTarget.equals(strippedCurrent)
                || strippedTarget.startsWith(strippedCurrent + "$")
                || strippedCurrent.startsWith(strippedTarget + "$"));
    }

    /** 只替换源码中的 class/interface/enum/record 声明名,跳过注释和字符串 */
    static String replaceDeclaredClassName(String sourceCode, String oldName, String newName) {
        if (oldName == null || oldName.isBlank() || newName == null || newName.isBlank()
                || oldName.equals(newName)) {
            return sourceCode;
        }
        StringBuilder out = new StringBuilder(sourceCode.length());
        int i = 0;
        while (i < sourceCode.length()) {
            char ch = sourceCode.charAt(i);
            if (JavaSourceScanner.startsWith(sourceCode, i, "//")) {
                int end = sourceCode.indexOf('\n', i + 2);
                if (end < 0) {
                    out.append(sourceCode, i, sourceCode.length());
                    break;
                }
                out.append(sourceCode, i, end + 1);
                i = end + 1;
                continue;
            }
            if (JavaSourceScanner.startsWith(sourceCode, i, "/*")) {
                int end = sourceCode.indexOf("*/", i + 2);
                int next = end < 0 ? sourceCode.length() : end + 2;
                out.append(sourceCode, i, next);
                i = next;
                continue;
            }
            if (JavaSourceScanner.startsWith(sourceCode, i, "\"\"\"")) {
                int end = sourceCode.indexOf("\"\"\"", i + 3);
                int next = end < 0 ? sourceCode.length() : end + 3;
                out.append(sourceCode, i, next);
                i = next;
                continue;
            }
            if (ch == '"' || ch == '\'') {
                int next = JavaSourceScanner.skipQuoted(sourceCode, i, ch);
                out.append(sourceCode, i, next);
                i = next;
                continue;
            }
            if (Character.isJavaIdentifierStart(ch)) {
                int start = i;
                i++;
                while (i < sourceCode.length()
                        && Character.isJavaIdentifierPart(sourceCode.charAt(i))) {
                    i++;
                }
                String token = sourceCode.substring(start, i);
                out.append(oldName.equals(token) && JavaSourceScanner.isClassDeclarationName(sourceCode, start, i)
                        ? newName : token);
                continue;
            }
            out.append(ch);
            i++;
        }
        return out.toString();
    }

    private static String classReplacementForToken(String source, int start, int end,
                                                   String token, List<RenameEntry> classEntries,
                                                   String currentClass) {
        if (JavaSourceScanner.isPackageDeclarationToken(source, start)) {
            return null;
        }
        String qualifiedReplacement = qualifiedClassReplacementForToken(source, start, end,
                token, classEntries);
        if (qualifiedReplacement != null) {
            return qualifiedReplacement;
        }
        RenameEntry currentClassEntry = classEntries.stream()
                .filter(entry -> RenameNameResolver.classEntryTargetsInternalName(entry, currentClass))
                .findFirst()
                .orElse(null);
        if (JavaSourceScanner.isClassDeclarationName(source, start, end)) {
            for (RenameEntry entry : classEntries) {
                if (RenameNameResolver.classEntryTargetsInternalName(entry, currentClass)
                        && (entry.oldName().equals(token)
                        || RenameEntryMatcher.classEntryMatchesToken(entry, token))) {
                    return entry.newName();
                }
            }
        }
        if (isConstructorDeclarationToken(source, start, end)) {
            RenameEntry declarationEntry = classEntryForDeclaredName(classEntries, source, currentClass);
            if (declarationEntry != null && RenameEntryMatcher.classEntryMatchesToken(declarationEntry, token)) {
                return declarationEntry.newName();
            }
        }
        if (currentClassEntry != null && RenameEntryMatcher.classEntryMatchesToken(currentClassEntry, token)) {
            if (isConstructorToken(source, start, end, currentClassEntry)
                    || JavaSourceScanner.isClassContext(source, start, end)
                    || JavaSourceScanner.isLikelyTypeUsage(source, start, end)
                    || JavaSourceScanner.isStaticClassQualifier(source, start, end)) {
                return currentClassEntry.newName();
            }
        }
        if (!JavaSourceScanner.isClassContext(source, start, end)
                && !JavaSourceScanner.isLikelyTypeUsage(source, start, end)
                && !JavaSourceScanner.isStaticClassQualifier(source, start, end)
                && !JavaSourceScanner.isAnnotationUsage(source, start)) {
            return null;
        }
        RenameEntry resolved = classEntryForTokenInSource(source, token, classEntries, currentClass);
        return resolved == null ? null : resolved.newName();
    }

    private static RenameEntry classEntryForTokenInSource(String source, String token,
                                                          List<RenameEntry> classEntries,
                                                          String currentClass) {
        RenameEntry imported = importedClassEntryForToken(source, token, classEntries);
        if (imported != null) {
            return imported;
        }
        RenameEntry samePackage = samePackageClassEntryForToken(source, token, classEntries);
        if (samePackage != null) {
            return samePackage;
        }
        RenameEntry current = classEntries.stream()
                .filter(entry -> RenameNameResolver.classEntryTargetsInternalName(entry, currentClass))
                .filter(entry -> RenameEntryMatcher.classEntryMatchesToken(entry, token))
                .findFirst()
                .orElse(null);
        if (current != null) {
            return current;
        }
        // 不再按简单名称全局回退匹配
        // 混淆代码中大量类共享相同简单名(如 a b),全局匹配会导致跨包误重命名
        // 仅当 import 或同包能精确解析到目标类时才应用重命名
        return null;
    }

    private static RenameEntry importedClassEntryForToken(String source, String token,
                                                          List<RenameEntry> classEntries) {
        Matcher matcher = IMPORT_LINE_PATTERN.matcher(source);
        while (matcher.find()) {
            String imported = matcher.group(1);
            if (imported == null) {
                continue;
            }
            if (imported.endsWith(".*")) {
                // 通配符 import:import com.pig4cloud.domain.*;
                // 检查通配符包下的类是否匹配 token
                String wildcardPkg = imported.substring(0, imported.length() - 2);
                String candidate = wildcardPkg + "." + token;
                for (RenameEntry entry : classEntries) {
                    if (qualifiedPrefixTargetsClass(candidate, entry)) {
                        return entry;
                    }
                }
                continue;
            }
            String importedSimple = RenameNameResolver.visibleClassLeaf(
                    RenameNameResolver.normalizeInternalName(imported));
            if (!importedSimple.equals(token)) {
                continue;
            }
            for (RenameEntry entry : classEntries) {
                if (qualifiedPrefixTargetsClass(imported, entry)) {
                    return entry;
                }
            }
        }
        return null;
    }

    private static RenameEntry samePackageClassEntryForToken(String source, String token,
                                                             List<RenameEntry> classEntries) {
        String pkg = sourcePackageInternal(source);
        if (pkg.isBlank()) {
            return null;
        }
        String candidate = pkg + "/" + token;
        for (RenameEntry entry : classEntries) {
            if (RenameNameResolver.sameInternalClassName(entry.className(), candidate)) {
                return entry;
            }
        }
        return null;
    }

    private static String sourcePackageInternal(String source) {
        Matcher matcher = PACKAGE_LINE_PATTERN.matcher(source);
        return matcher.find() ? matcher.group(1).replace('.', '/') : "";
    }

    private static String qualifiedClassReplacementForToken(String source, int start, int end,
                                                            String token,
                                                            List<RenameEntry> classEntries) {
        String qualifiedPrefix = JavaSourceScanner.qualifiedNamePrefixAt(source, start, end);
        if (qualifiedPrefix.isBlank()) {
            return null;
        }
        for (RenameEntry entry : classEntries) {
            if ((entry.oldName().equals(token) || RenameEntryMatcher.classEntryMatchesToken(entry, token))
                    && qualifiedPrefixTargetsClass(qualifiedPrefix, entry)) {
                return entry.newName();
            }
        }
        // 全限定名匹配:prefix.token(如 com.pig4cloud.domain.token)精确匹配类名
        // 处理 Vineflower 等反编译器在泛型中直接输出全限定名的情况
        String fullQualified = qualifiedPrefix + "." + token;
        for (RenameEntry entry : classEntries) {
            if ((entry.oldName().equals(token) || RenameEntryMatcher.classEntryMatchesToken(entry, token))
                    && qualifiedPrefixTargetsClass(fullQualified, entry)) {
                return entry.newName();
            }
        }
        return null;
    }

    private static boolean qualifiedPrefixTargetsClass(String qualifiedPrefix, RenameEntry entry) {
        if (qualifiedPrefix == null || qualifiedPrefix.isBlank()
                || entry == null || entry.className().isBlank()) {
            return false;
        }
        String normalizedPrefix = RenameNameResolver.normalizeInternalName(qualifiedPrefix);
        String target = RenameNameResolver.normalizeInternalName(entry.className());
        if (RenameNameResolver.sameInternalClassName(normalizedPrefix, target)) {
            return true;
        }
        return target.indexOf('$') >= 0
                && normalizedPrefix.equals(target.replace('$', '/'));
    }

    private static RenameEntry classEntryForDeclaredName(List<RenameEntry> classEntries,
                                                         String source, String currentClass) {
        JavaSourceScanner.Token declared = JavaSourceScanner.declaredClassToken(source);
        if (declared == null) {
            return null;
        }
        for (RenameEntry entry : classEntries) {
            if (RenameNameResolver.classEntryTargetsInternalName(entry, currentClass)
                    && (entry.oldName().equals(declared.name())
                    || RenameEntryMatcher.classEntryMatchesToken(entry, declared.name()))) {
                return entry;
            }
        }
        return null;
    }

    private static boolean isConstructorToken(String source, int start, int end,
                                              RenameEntry currentClassEntry) {
        int next = JavaSourceScanner.nextNonWhitespace(source, end);
        if (next < 0 || next >= source.length() || source.charAt(next) != '(') {
            return false;
        }
        if (!RenameEntryMatcher.classEntryMatchesToken(currentClassEntry, source.substring(start, end))) {
            return false;
        }
        int lineStart = source.lastIndexOf('\n', start);
        lineStart = lineStart < 0 ? 0 : lineStart + 1;
        String prefix = source.substring(lineStart, start).strip();
        if (prefix.isBlank()) {
            return true;
        }
        String[] words = prefix.split("\\s+");
        for (String word : words) {
            if (!JavaSourceScanner.CONSTRUCTOR_PREFIX_WORDS.contains(word)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isConstructorDeclarationToken(String source, int start, int end) {
        int next = JavaSourceScanner.nextNonWhitespace(source, end);
        if (next < 0 || next >= source.length() || source.charAt(next) != '(') {
            return false;
        }
        int lineStart = source.lastIndexOf('\n', start);
        lineStart = lineStart < 0 ? 0 : lineStart + 1;
        String prefix = source.substring(lineStart, start).strip();
        if (prefix.isBlank()) {
            return true;
        }
        String[] words = prefix.split("\\s+");
        for (String word : words) {
            if (!JavaSourceScanner.CONSTRUCTOR_PREFIX_WORDS.contains(word)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 根据源码上下文选择合适的替换名
     *
     * <p>优先级顺序:
     * <ol>
     *   <li>类上下文 → 使用类重命名</li>
     *   <li>方法作用域内的非限定名 → 使用参数重命名(需作用域匹配)</li>
     *   <li>方法调用上下文 → 使用方法重命名</li>
     *   <li>字段访问上下文 → 使用字段重命名(排除被局部变量遮蔽的情况)</li>
     *   <li>通用标识符重命名</li>
     *   <li>兜底:匹配任何非类类型的重命名条目</li>
     * </ol></p>
     */
    private static String chooseReplacement(String source, int start, int end, String oldName,
                                            List<RenameEntry> entries, String currentClass,
                                            List<JavaSourceScanner.MethodScope> scopes) {
        boolean methodContext = JavaSourceScanner.isMethodContext(source, start, end);
        boolean classContext = JavaSourceScanner.isClassContext(source, start, end);
        boolean qualified = JavaSourceScanner.isQualifiedIdentifier(source, start);

        // 1. 类上下文:优先使用类重命名(需通过 import/同包/当前类上下文验证)
        // 限定名中的标识符(如 com.pig4cloud.domain.a 中的 a)不在此处处理,
        // 由 applyClassRenames 的 qualifiedClassReplacementForToken 精确匹配全限定路径
        if (classContext && !qualified) {
            String classReplacement = firstClassReplacement(source, entries, oldName, currentClass);
            if (classReplacement != null) {
                return classReplacement;
            }
            // 类上下文但无法解析到目标类时,不应回退到成员匹配
            // 避免将类引用误替换为字段/方法名
            return null;
        }

        // 2. 方法作用域内的非限定名 → 参数重命名
        JavaSourceScanner.MethodScope scope = RenameEntryMatcher.scopeFor(scopes, start);
        if (scope != null && !qualified && !methodContext) {
            for (RenameEntry entry : entries) {
                if (RenameTypes.PARAM.equals(entry.type()) && entry.oldName().equals(oldName)
                        && RenameEntryMatcher.appliesToClass(entry, currentClass)
                        && RenameEntryMatcher.scopeMatches(entry, scope, entries, currentClass)) {
                    return entry.newName();
                }
            }
        }

        // 3. 方法调用上下文 → 方法重命名
        if (methodContext) {
            for (RenameEntry entry : entries) {
                if (RenameTypes.METHOD.equals(entry.type()) && entry.oldName().equals(oldName)
                        && RenameEntryMatcher.appliesToClass(entry, currentClass)) {
                    return entry.newName();
                }
            }
        } else {
            // 4. 非方法上下文 → 字段重命名(排除被局部变量遮蔽的字段)
            for (RenameEntry entry : entries) {
                if (RenameTypes.FIELD.equals(entry.type()) && entry.oldName().equals(oldName)
                        && RenameEntryMatcher.appliesToClass(entry, currentClass)
                        && !RenameEntryMatcher.fieldBlockedByMethodLocal(scope, qualified, oldName)) {
                    return entry.newName();
                }
            }
        }

        // 5. 通用标识符重命名
        for (RenameEntry entry : entries) {
            if (RenameTypes.IDENTIFIER.equals(entry.type()) && entry.oldName().equals(oldName)
                    && RenameEntryMatcher.appliesToClass(entry, currentClass)) {
                return entry.newName();
            }
        }
        // 6. 兜底:匹配任何非类类型的重命名(放宽 className 限制)
        for (RenameEntry entry : entries) {
            if (entry.oldName().equals(oldName)
                    && (RenameTypes.METHOD.equals(entry.type()) || RenameTypes.FIELD.equals(entry.type())
                    || RenameTypes.IDENTIFIER.equals(entry.type()))
                    && RenameEntryMatcher.appliesToClass(entry, currentClass)
                    && !(RenameTypes.FIELD.equals(entry.type())
                    && RenameEntryMatcher.fieldBlockedByMethodLocal(scope, qualified, oldName))) {
                return entry.newName();
            }
        }
        return null;
    }

    /** 按 Java 标识符边界强制替换源码中的可见名称,跳过注释和字符串 */
    static String replaceVisibleIdentifiers(String sourceCode, List<RenameEntry> entries) {
        if (sourceCode == null || sourceCode.isEmpty() || entries == null || entries.isEmpty()) {
            return sourceCode;
        }
        StringBuilder out = new StringBuilder(sourceCode.length());
        int i = 0;
        while (i < sourceCode.length()) {
            char ch = sourceCode.charAt(i);
            if (JavaSourceScanner.startsWith(sourceCode, i, "//")) {
                int end = sourceCode.indexOf('\n', i + 2);
                if (end < 0) {
                    out.append(sourceCode, i, sourceCode.length());
                    break;
                }
                out.append(sourceCode, i, end + 1);
                i = end + 1;
                continue;
            }
            if (JavaSourceScanner.startsWith(sourceCode, i, "/*")) {
                int end = sourceCode.indexOf("*/", i + 2);
                int next = end < 0 ? sourceCode.length() : end + 2;
                out.append(sourceCode, i, next);
                i = next;
                continue;
            }
            if (JavaSourceScanner.startsWith(sourceCode, i, "\"\"\"")) {
                int end = sourceCode.indexOf("\"\"\"", i + 3);
                int next = end < 0 ? sourceCode.length() : end + 3;
                out.append(sourceCode, i, next);
                i = next;
                continue;
            }
            if (ch == '"' || ch == '\'') {
                int next = JavaSourceScanner.skipQuoted(sourceCode, i, ch);
                out.append(sourceCode, i, next);
                i = next;
                continue;
            }
            if (Character.isJavaIdentifierStart(ch)) {
                int start = i;
                i++;
                while (i < sourceCode.length()
                        && Character.isJavaIdentifierPart(sourceCode.charAt(i))) {
                    i++;
                }
                String token = sourceCode.substring(start, i);
                String replacement = null;
                for (RenameEntry entry : entries) {
                    if (entry.oldName().equals(token)) {
                        replacement = entry.newName();
                        break;
                    }
                }
                out.append(replacement == null ? token : replacement);
                continue;
            }
            out.append(ch);
            i++;
        }
        return out.toString();
    }

    /**
     * 在类上下文中查找匹配的类重命名条目
     * 必须通过 import 同包或当前类上下文验证,避免跨包误匹配
     */
    private static String firstClassReplacement(String source, List<RenameEntry> entries,
                                                String oldName, String currentClass) {
        List<RenameEntry> classEntries = entries.stream()
                .filter(e -> RenameTypes.CLASS.equals(e.type())
                        && RenameEntryMatcher.classEntryMatchesToken(e, oldName))
                .toList();
        if (classEntries.isEmpty()) {
            return null;
        }
        // 1. 检查 import 语句
        RenameEntry imported = importedClassEntryForToken(source, oldName, classEntries);
        if (imported != null) {
            return imported.newName();
        }
        // 2. 检查同包
        RenameEntry samePkg = samePackageClassEntryForToken(source, oldName, classEntries);
        if (samePkg != null) {
            return samePkg.newName();
        }
        // 3. 检查当前类自身
        for (RenameEntry entry : classEntries) {
            if (RenameNameResolver.classEntryTargetsInternalName(entry, currentClass)) {
                return entry.newName();
            }
        }
        // 无明确上下文匹配时不应用重命名
        return null;
    }

    /**
     * 将重命名映射应用到代码元数据的引用目标类名
     *
     * <p>保留引用的行号和列位置不变,仅将 targetClass 中的旧类名替换为新类名
     * 用于在修改源码后,同步更新 Ctrl+Click 导航的引用目标 </p>
     */
    static CodeMetadata applyRenamesToMetadata(List<RenameEntry> entries, CodeMetadata metadata) {
        // 构建类重命名映射:旧内部名 -> 新内部名
        // 对于类重命名, className 是全限定内部名, oldName 是旧简单名, newName 是新简单名
        Map<String, String> classRenames = new ArrayMap<>();
        for (RenameEntry entry : entries) {
            if (RenameTypes.CLASS.equals(entry.type()) && !entry.className().isBlank()
                    && !entry.newName().isBlank()) {
                String oldInternal = RenameNameResolver.normalizeInternalName(entry.className());
                // 旧的全限定名 = 包路径 + 旧简单名
                int lastSlash = oldInternal.lastIndexOf('/');
                String newInternal = lastSlash >= 0
                        ? oldInternal.substring(0, lastSlash + 1) + entry.newName()
                        : entry.newName();
                classRenames.put(oldInternal,
                        RenameNameResolver.normalizeInternalName(newInternal));
            }
        }
        if (classRenames.isEmpty()) {
            return metadata;
        }

        Map<Integer, List<CodeMetadata.Reference>> newRefsByLine = new HashMap<>();
        // 遍历所有有引用的行,而不是逐行扫描(行号可能不连续)
        for (var entry : metadata.getAllRefsByLine().entrySet()) {
            int line = entry.getKey();
            List<CodeMetadata.Reference> refs = entry.getValue();
            if (refs.isEmpty()) {
                continue;
            }
            List<CodeMetadata.Reference> newRefs = new ArrayList<>();
            for (CodeMetadata.Reference ref : refs) {
                boolean replaced = false;
                if (ref.targetClass() != null) {
                    String normalized = ref.targetClass().replace('.', '/');
                    String renamed = classRenames.get(normalized);
                    if (renamed != null) {
                        // 精确匹配:直接替换
                        newRefs.add(new CodeMetadata.Reference(
                                ref.type(), renamed.replace('/', '.'), ref.targetMember(),
                                ref.lineNumber(), ref.columnStart()));
                        replaced = true;
                    } else {
                        // 内部类回退:若引用为 Outer.Inner 且 Outer 被重命名
                        for (var renameEntry : classRenames.entrySet()) {
                            String oldPrefix = renameEntry.getKey();
                            String newPrefix = renameEntry.getValue();
                            if (normalized.startsWith(oldPrefix + "$")) {
                                String suffix = normalized.substring(oldPrefix.length());
                                newRefs.add(new CodeMetadata.Reference(
                                        ref.type(), (newPrefix + suffix).replace('/', '.'),
                                        ref.targetMember(), ref.lineNumber(), ref.columnStart()));
                                replaced = true;
                                break;
                            }
                        }
                    }
                }
                if (!replaced) {
                    newRefs.add(ref);
                }
            }
            newRefsByLine.put(line, newRefs);
        }
        return new CodeMetadata(newRefsByLine);
    }
}
