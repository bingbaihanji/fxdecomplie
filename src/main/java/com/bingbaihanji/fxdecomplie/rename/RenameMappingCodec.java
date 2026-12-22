package com.bingbaihanji.fxdecomplie.rename;

import com.bingbaihanji.fxdecomplie.constants.RenameTypes;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 重命名映射编解码:Simple/ProGuard 映射导入导出与 JVM 描述符解析
 *
 * @author bingbaihanji
 * @date 2026-07-03
 */
final class RenameMappingCodec {

    private RenameMappingCodec() {
        throw new AssertionError("utility class");
    }

    /** 导出为 Simple 格式 */
    static String exportSimple(List<RenameEntry> entries) {
        StringBuilder sb = new StringBuilder();
        for (RenameEntry e : entries) {
            sb.append(e.className()).append(".").append(e.oldName())
                    .append(" → ").append(e.newName()).append("\n");
        }
        return sb.toString();
    }

    /** 解析 ProGuard/R8 mapping.txt,方向转换为当前工具使用的 混淆名 -> 新名 */
    static List<RenameEntry> parseProGuardMapping(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<RenameEntry> entries = new ArrayList<>();
        String currentObfuscatedClass = "";
        for (String rawLine : text.replace("\r\n", "\n").split("\n")) {
            String line = rawLine.strip();
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            if (line.endsWith(":") && line.contains(" -> ")) {
                String header = line.substring(0, line.length() - 1);
                String[] parts = header.split("\\s+->\\s+", 2);
                if (parts.length != 2) {
                    currentObfuscatedClass = "";
                    continue;
                }
                String originalClass = parts[0].strip();
                currentObfuscatedClass = RenameNameResolver.normalizeInternalName(parts[1].strip());
                String oldName = RenameNameResolver.visibleClassLeaf(currentObfuscatedClass);
                String newName = RenameNameResolver.visibleClassLeaf(
                        RenameNameResolver.normalizeInternalName(originalClass));
                if (!oldName.isBlank() && RenameNameResolver.isValidName(newName)) {
                    entries.add(new RenameEntry(RenameTypes.CLASS, currentObfuscatedClass,
                            oldName, newName, ""));
                }
                continue;
            }
            if (currentObfuscatedClass.isBlank() || !line.contains(" -> ")) {
                continue;
            }
            RenameEntry member = parseProGuardMemberLine(line, currentObfuscatedClass);
            if (member != null) {
                entries.add(member);
            }
        }
        return entries;
    }

    /** 导出为 ProGuard/R8 mapping.txt 方向:新名 -> 混淆名 */
    static String exportProGuard(List<RenameEntry> entries) {
        if (entries.isEmpty()) {
            return "";
        }
        Map<String, List<RenameEntry>> byClass = new LinkedHashMap<>();
        for (RenameEntry entry : entries) {
            RenameEntry normalized = RenameRepository.normalize(entry);
            if (normalized.className().isBlank()) {
                continue;
            }
            byClass.computeIfAbsent(normalized.className(), key -> new ArrayList<>())
                    .add(normalized);
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, List<RenameEntry>> classGroup : byClass.entrySet()) {
            String obfuscatedClass = classGroup.getKey();
            Optional<RenameEntry> classRename = classGroup.getValue().stream()
                    .filter(entry -> RenameTypes.CLASS.equals(entry.type()))
                    .findFirst();
            String originalClass = classRename
                    .map(entry -> dotted(RenameNameResolver.renamedClassInternalName(obfuscatedClass,
                            entry.oldName(), entry.newName())))
                    .orElseGet(() -> dotted(obfuscatedClass));
            sb.append(originalClass).append(" -> ").append(dotted(obfuscatedClass)).append(":\n");
            for (RenameEntry entry : classGroup.getValue()) {
                if (RenameTypes.FIELD.equals(entry.type())) {
                    sb.append("    ")
                            .append(fieldDescriptorToType(entry.desc()))
                            .append(' ')
                            .append(entry.newName())
                            .append(" -> ")
                            .append(entry.oldName())
                            .append('\n');
                } else if (RenameTypes.METHOD.equals(entry.type())) {
                    MethodSignature signature = methodDescriptorToSignature(entry.desc(), entry.newName());
                    sb.append("    ")
                            .append(signature.returnType())
                            .append(' ')
                            .append(entry.newName())
                            .append('(')
                            .append(String.join(",", signature.params()))
                            .append(") -> ")
                            .append(entry.oldName())
                            .append('\n');
                }
            }
        }
        return sb.toString();
    }

    /**
     * 解析 ProGuard mapping 文件中的成员行
     *
     * <p>格式示例:
     * <pre>  原始类型 原始名(int) -> 混淆名</pre>(方法)
     * <pre>  原始类型 原始名 -> 混淆名</pre>(字段)
     * 行首的数字前缀(行号)会被自动剥离</p>
     */
    private static RenameEntry parseProGuardMemberLine(String line, String className) {
        String[] parts = line.split("\\s+->\\s+", 2);
        if (parts.length != 2) {
            return null;
        }
        String left = stripProGuardLineNumbers(parts[0].strip());
        String obfuscatedName = parts[1].strip();
        if (left.isBlank() || obfuscatedName.isBlank()) {
            return null;
        }
        // 包含括号 → 方法声明
        if (left.contains("(")) {
            int paren = left.indexOf('(');
            String beforeParen = left.substring(0, paren).strip();
            String originalName = lastMemberName(beforeParen);
            if (!RenameNameResolver.isValidName(originalName)) {
                return null;
            }
            return new RenameEntry(RenameTypes.METHOD, className, obfuscatedName, originalName, "");
        }
        // 否则为字段声明
        String originalName = lastMemberName(left);
        if (!RenameNameResolver.isValidName(originalName)) {
            return null;
        }
        return new RenameEntry(RenameTypes.FIELD, className, obfuscatedName, originalName, "");
    }

    /** 剥离 ProGuard mapping 行开头的数字行号前缀(格式如 "123:456:") */
    private static String stripProGuardLineNumbers(String text) {
        String result = text;
        while (true) {
            int colon = result.indexOf(':');
            if (colon <= 0) {
                return result.strip();
            }
            String prefix = result.substring(0, colon);
            if (!prefix.chars().allMatch(Character::isDigit)) {
                return result.strip();
            }
            result = result.substring(colon + 1).strip();
        }
    }

    private static String lastMemberName(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String normalized = text.replace('.', ' ').strip();
        int space = normalized.lastIndexOf(' ');
        return space < 0 ? normalized : normalized.substring(space + 1);
    }

    private static String dotted(String internalName) {
        return RenameNameResolver.normalizeInternalName(internalName).replace('/', '.');
    }

    private static String fieldDescriptorToType(String desc) {
        if (desc == null || desc.isBlank()) {
            return "***";
        }
        TypeParse parsed = parseJvmType(desc, 0);
        return parsed == null ? "***" : parsed.name();
    }

    private static MethodSignature methodDescriptorToSignature(String desc, String methodName) {
        if (desc == null || desc.isBlank() || !desc.startsWith("(")) {
            return new MethodSignature("***", List.of("***"));
        }
        List<String> params = new ArrayList<>();
        int offset = 1;
        while (offset < desc.length() && desc.charAt(offset) != ')') {
            TypeParse param = parseJvmType(desc, offset);
            if (param == null || param.nextOffset() <= offset) {
                return new MethodSignature("***", List.of("***"));
            }
            params.add(param.name());
            offset = param.nextOffset();
        }
        if (offset >= desc.length() || desc.charAt(offset) != ')') {
            return new MethodSignature("***", List.of("***"));
        }
        TypeParse returnType = parseJvmType(desc, offset + 1);
        return new MethodSignature(returnType == null ? "***" : returnType.name(), params);
    }

    private static TypeParse parseJvmType(String desc, int offset) {
        if (desc == null || offset < 0 || offset >= desc.length()) {
            return null;
        }
        int arrayDepth = 0;
        int i = offset;
        while (i < desc.length() && desc.charAt(i) == '[') {
            arrayDepth++;
            i++;
        }
        if (i >= desc.length()) {
            return null;
        }
        String typeName;
        char ch = desc.charAt(i);
        switch (ch) {
            case 'B' -> typeName = "byte";
            case 'C' -> typeName = "char";
            case 'D' -> typeName = "double";
            case 'F' -> typeName = "float";
            case 'I' -> typeName = "int";
            case 'J' -> typeName = "long";
            case 'S' -> typeName = "short";
            case 'Z' -> typeName = "boolean";
            case 'V' -> typeName = "void";
            case 'L' -> {
                int end = desc.indexOf(';', i);
                if (end < 0) {
                    return null;
                }
                typeName = desc.substring(i + 1, end).replace('/', '.').replace('$', '.');
                i = end;
            }
            default -> {
                return null;
            }
        }
        StringBuilder result = new StringBuilder(typeName);
        for (int depth = 0; depth < arrayDepth; depth++) {
            result.append("[]");
        }
        return new TypeParse(result.toString(), i + 1);
    }

    static int descriptorParamCount(String descriptor) {
        if (descriptor == null || descriptor.isBlank()) {
            return -1;
        }
        int start = descriptor.indexOf('(');
        int end = descriptor.indexOf(')', start + 1);
        if (start < 0 || end < 0) {
            return -1;
        }
        int count = 0;
        for (int i = start + 1; i < end; i++) {
            char ch = descriptor.charAt(i);
            while (ch == '[' && i + 1 < end) {
                i++;
                ch = descriptor.charAt(i);
            }
            if (ch == 'L') {
                int semi = descriptor.indexOf(';', i);
                if (semi < 0 || semi > end) {
                    return -1;
                }
                i = semi;
            }
            count++;
        }
        return count;
    }

    static String methodNameFromDesc(String desc) {
        if (desc == null || desc.isBlank() || desc.charAt(0) == '(') {
            return "";
        }
        int paren = desc.indexOf('(');
        if (paren >= 0) {
            return desc.substring(0, paren);
        }
        int hash = desc.indexOf('#');
        if (hash >= 0) {
            return desc.substring(0, hash);
        }
        return desc;
    }

    /** JVM 类型解析结果:类型名称 + 下一字节偏移 */
    private record TypeParse(String name, int nextOffset) {
    }

    /** ProGuard 导出使用的方法签名:返回类型 + 参数类型列表 */
    private record MethodSignature(String returnType, List<String> params) {
    }
}
