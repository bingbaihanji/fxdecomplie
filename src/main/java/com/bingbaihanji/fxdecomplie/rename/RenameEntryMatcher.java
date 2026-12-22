package com.bingbaihanji.fxdecomplie.rename;

import com.bingbaihanji.fxdecomplie.constants.RenameTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 重命名条目匹配:类型/作用域/别名匹配与构造器名识别
 *
 * @author bingbaihanji
 * @date 2026-07-03
 */
final class RenameEntryMatcher {

    private RenameEntryMatcher() {
        throw new AssertionError("utility class");
    }

    static boolean appliesToClass(RenameEntry entry, String currentClass) {
        return entry.className().isBlank() || currentClass == null || currentClass.isBlank()
                || RenameNameResolver.sameInternalClassName(entry.className(), currentClass);
    }

    static boolean scopeMatches(RenameEntry entry, JavaSourceScanner.MethodScope scope,
                                List<RenameEntry> entries, String currentClass) {
        if (entry.desc().isBlank()) {
            return true;
        }
        String descName = RenameMappingCodec.methodNameFromDesc(entry.desc());
        if (!descName.isBlank() && !descName.equals(scope.name())
                && !methodAliasMatches(entries, currentClass, descName, scope.name())) {
            return false;
        }
        int count = RenameMappingCodec.descriptorParamCount(entry.desc());
        return count < 0 || count == scope.paramCount();
    }

    static boolean methodAliasMatches(List<RenameEntry> entries, String currentClass,
                                      String oldMethodName, String visibleMethodName) {
        for (RenameEntry entry : entries) {
            if (RenameTypes.METHOD.equals(entry.type())
                    && entry.oldName().equals(oldMethodName)
                    && entry.newName().equals(visibleMethodName)
                    && appliesToClass(entry, currentClass)) {
                return true;
            }
        }
        return false;
    }

    static Optional<RenameEntry> findAliasEntry(List<RenameEntry> entries, String visibleName,
                                                String type, String currentClass,
                                                JavaSourceScanner.MethodScope scope) {
        if (visibleName == null || visibleName.isBlank()) {
            return Optional.empty();
        }
        List<RenameEntry> matches = new ArrayList<>();
        for (RenameEntry entry : entries) {
            if (!entry.type().equals(type) || !entry.newName().equals(visibleName)) {
                continue;
            }
            if ((RenameTypes.FIELD.equals(type) || RenameTypes.METHOD.equals(type)
                    || RenameTypes.IDENTIFIER.equals(type))
                    && !appliesToClass(entry, currentClass)) {
                continue;
            }
            if (RenameTypes.PARAM.equals(type)
                    && (!appliesToClass(entry, currentClass)
                    || scope == null || !scopeMatches(entry, scope, entries, currentClass))) {
                continue;
            }
            matches.add(entry);
        }
        if (matches.size() == 1) {
            return Optional.of(matches.get(0));
        }
        for (RenameEntry entry : matches) {
            if (RenameNameResolver.sameInternalClassName(entry.className(), currentClass)) {
                return Optional.of(entry);
            }
        }
        return Optional.empty();
    }

    static JavaSourceScanner.MethodScope scopeFor(List<JavaSourceScanner.MethodScope> scopes, int offset) {
        for (JavaSourceScanner.MethodScope scope : scopes) {
            if (scope.contains(offset)) {
                return scope;
            }
        }
        return null;
    }

    static boolean classEntryMatchesToken(RenameEntry entry, String token) {
        if (entry.oldName().equals(token)) {
            return true;
        }
        int oldDollar = entry.oldName().lastIndexOf('$');
        if (oldDollar >= 0 && entry.oldName().substring(oldDollar + 1).equals(token)) {
            return true;
        }
        String ownerSimple = RenameNameResolver.simpleClassName(entry.className());
        if (ownerSimple.equals(token)) {
            return true;
        }
        int dollar = ownerSimple.lastIndexOf('$');
        return dollar >= 0 && ownerSimple.substring(dollar + 1).equals(token);
    }

    static boolean classAliasMatches(List<RenameEntry> entries, String currentClass,
                                     String oldClassName, String visibleName) {
        for (RenameEntry entry : entries) {
            if (RenameTypes.CLASS.equals(entry.type())
                    && entry.newName().equals(visibleName)
                    && (entry.oldName().equals(oldClassName)
                    || RenameNameResolver.classEntryTargetsInternalName(entry, currentClass))) {
                return true;
            }
        }
        return false;
    }

    static boolean isConstructorName(String source, JavaSourceScanner.Token token, String currentClass,
                                     List<RenameEntry> entries) {
        if (source == null || token == null) {
            return false;
        }
        String simple = RenameNameResolver.simpleClassName(currentClass);
        if (!token.name().equals(simple) && !classAliasMatches(entries, currentClass, simple, token.name())) {
            return false;
        }
        int next = JavaSourceScanner.nextNonWhitespace(source, token.end());
        if (next < 0 || next >= source.length() || source.charAt(next) != '(') {
            return false;
        }
        int prevLineStart = source.lastIndexOf('\n', token.start());
        prevLineStart = prevLineStart < 0 ? 0 : prevLineStart + 1;
        String prefix = source.substring(prevLineStart, token.start()).strip();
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

    static RenameEntry findMethodAliasForVisible(List<RenameEntry> entries,
                                                 String currentClass,
                                                 String visibleMethodName) {
        if (entries == null || visibleMethodName == null || visibleMethodName.isBlank()) {
            return null;
        }
        for (RenameEntry entry : entries) {
            if (RenameTypes.METHOD.equals(entry.type())
                    && entry.newName().equals(visibleMethodName)
                    && appliesToClass(entry, currentClass)) {
                return entry;
            }
        }
        return null;
    }

    static boolean fieldBlockedByMethodLocal(JavaSourceScanner.MethodScope scope,
                                             boolean qualified, String name) {
        return scope != null && !qualified
                && (scope.params().contains(name) || scope.locals().contains(name));
    }
}
