package com.bingbaihanji.fxdecomplie.rename;

import com.bingbaihanji.fxdecomplie.bytecode.ClassFileMetadata;
import com.bingbaihanji.fxdecomplie.bytecode.ClassFileParser;
import com.bingbaihanji.fxdecomplie.constants.RenameTypes;
import com.bingbaihanji.fxdecomplie.model.workspace.ClassIndexEntry;
import com.bingbaihanji.fxdecomplie.model.workspace.MemberIndexEntry;
import com.bingbaihanji.fxdecomplie.model.workspace.WorkspaceIndex;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 重命名目标解析:根据源码光标上下文与字节码/索引信息确定被重命名的符号
 *
 * @author bingbaihanji
 * @date 2026-07-03
 */
final class RenameTargetResolver {

    private RenameTargetResolver() {
        throw new AssertionError("utility class");
    }

    /** 解析光标处符号对应的重命名目标,识别已保存别名 */
    static Optional<RenameService.RenameTarget> resolveTarget(String sourceCode, int offset,
                                                              String classInternalName, byte[] classBytes,
                                                              WorkspaceIndex index, String workspaceHash) {
        if (sourceCode == null || sourceCode.isEmpty()) {
            return Optional.empty();
        }
        JavaSourceScanner.Token token = JavaSourceScanner.tokenAt(sourceCode, offset);
        if (token == null || token.name().isBlank()) {
            return Optional.empty();
        }
        String currentClass = RenameNameResolver.normalizeInternalName(classInternalName);
        List<JavaSourceScanner.MethodScope> scopes = JavaSourceScanner.findMethodScopes(
                sourceCode, RenameNameResolver.simpleClassName(currentClass));
        boolean methodContext = JavaSourceScanner.isMethodContext(sourceCode, token.start(), token.end());
        boolean classContext = JavaSourceScanner.isClassContext(sourceCode, token.start(), token.end());
        boolean qualified = JavaSourceScanner.isQualifiedIdentifier(sourceCode, token.start());
        List<RenameEntry> savedEntries = RenameRepository.loadAll(workspaceHash);

        Optional<RenameEntry> classAlias = RenameEntryMatcher.findAliasEntry(savedEntries,
                token.name(), RenameTypes.CLASS, currentClass, null);
        boolean constructorName = RenameEntryMatcher.isConstructorName(sourceCode, token, currentClass, savedEntries);
        if (classAlias.isPresent()) {
            return Optional.of(new RenameService.RenameTarget(classAlias.get(), "class", token.name()));
        }
        if (classContext || constructorName
                || (!methodContext && findClassOwner(token.name(), currentClass, index).isPresent())) {
            Optional<String> classOwner = findClassOwner(token.name(), currentClass, index);
            return Optional.of(new RenameService.RenameTarget(new RenameEntry(
                    RenameTypes.CLASS, classOwner.orElse(currentClass), token.name(), token.name(), ""),
                    "class", token.name()));
        }

        Optional<JavaSourceScanner.MethodScope> scopeAtToken = scopes.stream()
                .filter(scope -> scope.contains(token.start()))
                .findFirst();
        if (scopeAtToken.isPresent() && scopeAtToken.get().params().contains(token.name())
                && !qualified && !methodContext) {
            JavaSourceScanner.MethodScope scope = scopeAtToken.get();
            Optional<RenameEntry> alias = RenameEntryMatcher.findAliasEntry(savedEntries,
                    token.name(), RenameTypes.PARAM, currentClass, scope);
            if (alias.isPresent()) {
                return Optional.of(new RenameService.RenameTarget(alias.get(), "parameter", token.name()));
            }
            String desc = methodDesc(currentClass, token.name(), classBytes, index, scope,
                    savedEntries);
            return Optional.of(new RenameService.RenameTarget(new RenameEntry(
                    RenameTypes.PARAM, currentClass, token.name(), token.name(), desc),
                    "parameter"));
        }

        if (methodContext || JavaSourceScanner.isMethodDeclarationName(
                sourceCode, token.start(), token.end())) {
            Optional<RenameEntry> alias = RenameEntryMatcher.findAliasEntry(savedEntries,
                    token.name(), RenameTypes.METHOD, currentClass, null);
            if (alias.isPresent()) {
                return Optional.of(new RenameService.RenameTarget(alias.get(), "method", token.name()));
            }
            MemberRef method = findMethodOwnerAndDesc(token.name(), currentClass, classBytes, index,
                    scopeAtToken.map(JavaSourceScanner.MethodScope::paramCount).orElse(-1));
            return Optional.of(new RenameService.RenameTarget(new RenameEntry(
                    RenameTypes.METHOD, method.owner(), token.name(), token.name(), method.desc()),
                    "method", token.name()));
        }

        Optional<RenameEntry> paramAlias = scopeAtToken.flatMap(scope ->
                RenameEntryMatcher.findAliasEntry(savedEntries, token.name(),
                        RenameTypes.PARAM, currentClass, scope));
        if (paramAlias.isPresent()) {
            return Optional.of(new RenameService.RenameTarget(paramAlias.get(), "parameter", token.name()));
        }

        Optional<RenameEntry> fieldAlias = RenameEntryMatcher.findAliasEntry(savedEntries,
                token.name(), RenameTypes.FIELD, currentClass, null);
        if (fieldAlias.isPresent()) {
            return Optional.of(new RenameService.RenameTarget(fieldAlias.get(), "field", token.name()));
        }

        MemberRef field = findFieldOwnerAndDesc(token.name(), currentClass, classBytes, index);
        if (field != null) {
            return Optional.of(new RenameService.RenameTarget(new RenameEntry(
                    RenameTypes.FIELD, field.owner(), token.name(), token.name(), field.desc()),
                    "field", token.name()));
        }

        if (findClassOwner(token.name(), currentClass, index).isPresent()) {
            String owner = findClassOwner(token.name(), currentClass, index).orElse(currentClass);
            return Optional.of(new RenameService.RenameTarget(new RenameEntry(
                    RenameTypes.CLASS, owner, token.name(), token.name(), ""),
                    "class", token.name()));
        }

        return Optional.of(new RenameService.RenameTarget(new RenameEntry(
                RenameTypes.IDENTIFIER, currentClass, token.name(), token.name(), ""),
                "identifier", token.name()));
    }

    private static Optional<String> findClassOwner(String token, String currentClass,
                                                   WorkspaceIndex index) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        if (matchesClassToken(currentClass, token)) {
            return Optional.of(currentClass);
        }
        if (index == null || index == WorkspaceIndex.EMPTY) {
            return Optional.empty();
        }
        List<String> matches = new ArrayList<>();
        for (ClassIndexEntry cls : index.classes()) {
            if (matchesClassToken(cls.internalName(), token)) {
                matches.add(cls.internalName());
            }
        }
        if (matches.size() == 1) {
            return Optional.of(matches.get(0));
        }
        return Optional.empty();
    }

    private static boolean matchesClassToken(String internalName, String token) {
        if (internalName == null || internalName.isBlank()) {
            return false;
        }
        String simple = RenameNameResolver.simpleClassName(internalName);
        if (simple.equals(token)) {
            return true;
        }
        int dollar = simple.lastIndexOf('$');
        return dollar >= 0 && simple.substring(dollar + 1).equals(token);
    }

    private static MemberRef findMethodOwnerAndDesc(String name, String currentClass,
                                                    byte[] classBytes, WorkspaceIndex index,
                                                    int paramCount) {
        String currentDesc = findMethodDescInBytes(name, classBytes, paramCount);
        if (currentDesc != null) {
            return new MemberRef(currentClass, currentDesc);
        }
        if (index != null && index != WorkspaceIndex.EMPTY) {
            List<MemberRef> matches = new ArrayList<>();
            for (ClassIndexEntry cls : index.classes()) {
                for (MemberIndexEntry method : cls.methods()) {
                    if (method.name().equals(name)
                            && (paramCount < 0
                            || RenameMappingCodec.descriptorParamCount(method.descriptor()) == paramCount)) {
                        matches.add(new MemberRef(cls.internalName(), method.descriptor()));
                    }
                }
            }
            if (matches.size() == 1) {
                return matches.get(0);
            }
            for (MemberRef match : matches) {
                if (RenameNameResolver.sameInternalClassName(match.owner(), currentClass)) {
                    return match;
                }
            }
        }
        return new MemberRef(currentClass, "");
    }

    private static MemberRef findFieldOwnerAndDesc(String name, String currentClass,
                                                   byte[] classBytes, WorkspaceIndex index) {
        String currentDesc = findFieldDescInBytes(name, classBytes);
        if (currentDesc != null) {
            return new MemberRef(currentClass, currentDesc);
        }
        if (index != null && index != WorkspaceIndex.EMPTY) {
            List<MemberRef> matches = new ArrayList<>();
            for (ClassIndexEntry cls : index.classes()) {
                for (MemberIndexEntry field : cls.fields()) {
                    if (field.name().equals(name)) {
                        matches.add(new MemberRef(cls.internalName(), field.descriptor()));
                    }
                }
            }
            if (matches.size() == 1) {
                return matches.get(0);
            }
            for (MemberRef match : matches) {
                if (RenameNameResolver.sameInternalClassName(match.owner(), currentClass)) {
                    return match;
                }
            }
        }
        return null;
    }

    private static String methodDesc(String currentClass, String paramName, byte[] classBytes,
                                     WorkspaceIndex index, JavaSourceScanner.MethodScope scope,
                                     List<RenameEntry> entries) {
        RenameEntry methodAlias = RenameEntryMatcher.findMethodAliasForVisible(
                entries, currentClass, scope.name());
        String rawMethodName = methodAlias == null ? scope.name() : methodAlias.oldName();
        if (methodAlias != null && !methodAlias.desc().isBlank()) {
            return rawMethodName + methodAlias.desc();
        }
        String desc = findMethodDescInBytes(rawMethodName, classBytes, scope.paramCount());
        if (desc != null) {
            return rawMethodName + desc;
        }
        MemberRef method = findMethodOwnerAndDesc(rawMethodName, currentClass,
                classBytes, index, scope.paramCount());
        if (method != null && !method.desc().isBlank()) {
            return rawMethodName + method.desc();
        }
        return rawMethodName;
    }

    private static String findMethodDescInBytes(String name, byte[] classBytes, int paramCount) {
        if (classBytes == null || classBytes.length == 0) {
            return null;
        }
        Optional<ClassFileMetadata> metadata = ClassFileParser.tryParse(classBytes);
        if (metadata.isEmpty()) {
            return null;
        }
        List<ClassFileMetadata.MemberInfo> matches = new ArrayList<>();
        for (ClassFileMetadata.MemberInfo method : metadata.get().methods()) {
            if (method.name().equals(name)
                    && (paramCount < 0
                    || RenameMappingCodec.descriptorParamCount(method.descriptor()) == paramCount)) {
                matches.add(method);
            }
        }
        return matches.size() == 1 ? matches.get(0).descriptor() : null;
    }

    private static String findFieldDescInBytes(String name, byte[] classBytes) {
        if (classBytes == null || classBytes.length == 0) {
            return null;
        }
        Optional<ClassFileMetadata> metadata = ClassFileParser.tryParse(classBytes);
        if (metadata.isEmpty()) {
            return null;
        }
        for (ClassFileMetadata.MemberInfo field : metadata.get().fields()) {
            if (field.name().equals(name)) {
                return field.descriptor();
            }
        }
        return null;
    }

    /** 成员引用:所属类内部名 + 描述符 */
    private record MemberRef(String owner, String desc) {

        private MemberRef {
            owner = RenameNameResolver.normalizeInternalName(owner);
            desc = desc == null ? "" : desc;
        }
    }
}
