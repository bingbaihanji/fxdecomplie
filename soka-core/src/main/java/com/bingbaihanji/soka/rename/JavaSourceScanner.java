package com.bingbaihanji.soka.rename;

import com.bingbaihanji.soka.util.collection.ArraySet;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Java 源码扫描器:词法与上下文识别、方法作用域与局部变量解析
 *
 * @author bingbaihanji
 * @date 2026-07-03
 */
public final class JavaSourceScanner {

    // ---- 正则与关键词集合:用于源码解析 ----

    /** 匹配合法 Java 标识符的正则 */
    private static final Pattern JAVA_ID = Pattern.compile("[a-zA-Z_$][a-zA-Z0-9_$]*");

    /** 可能出现在方法声明前的控制流关键字,用于区分方法调用和声明 */
    private static final Set<String> METHOD_HEADER_KEYWORDS = Set.of(
            "if", "for", "while", "switch", "catch", "try", "return", "throw", "new",
            "synchronized", "do", "else", "assert");

    /** 构造方法声明前允许的修饰符 */
    static final Set<String> CONSTRUCTOR_PREFIX_WORDS = Set.of(
            "public", "protected", "private", "strictfp");

    /** 局部变量声明解析时需要跳过的关键字 */
    private static final Set<String> LOCAL_DECL_SKIP_WORDS = Set.of(
            "assert", "break", "case", "continue", "default", "do", "else", "for",
            "if", "return", "switch", "throw", "try", "while", "yield");

    // ---- 正则模式:用于识别源码中的各类声明和构造 ----

    /** 匹配局部变量声明:类型 变量名 = ... */
    private static final Pattern LOCAL_DECL_PATTERN = Pattern.compile(
            "(?m)(^|[;{}]\\s*)(?:final\\s+)?(?:@[\\w.$]+(?:\\([^)]*\\))?\\s*)*"
                    + "((?:[a-zA-Z_$][a-zA-Z0-9_$]*(?:\\s*\\.\\s*[a-zA-Z_$][a-zA-Z0-9_$]*)*"
                    + "(?:\\s*<[^;{}()]*>)?(?:\\s*\\[\\s*\\])?\\s+)+)"
                    + "([a-zA-Z_$][a-zA-Z0-9_$]*)\\s*(?=[=;,:])");

    /** 匹配逗号分隔的后续局部变量声明 */
    private static final Pattern COMMA_LOCAL_PATTERN = Pattern.compile(
            ",\\s*([a-zA-Z_$][a-zA-Z0-9_$]*)\\s*(?=[=,;])");

    /** 匹配 catch 子句中的参数名 */
    private static final Pattern CATCH_PARAM_PATTERN = Pattern.compile(
            "\\bcatch\\s*\\((?:final\\s+)?[^()]*?\\s+([a-zA-Z_$][a-zA-Z0-9_$]*)\\s*\\)");

    /** 匹配增强 for 循环中的变量名 */
    private static final Pattern FOR_PARAM_PATTERN = Pattern.compile(
            "\\bfor\\s*\\(\\s*(?:final\\s+)?[a-zA-Z_$][a-zA-Z0-9_$.]*(?:\\s*<[^;:()]*>)?"
                    + "(?:\\s*\\[\\s*\\])?\\s+([a-zA-Z_$][a-zA-Z0-9_$]*)\\s*[:=;]");

    /** 匹配 Lambda 表达式带括号参数组 */
    private static final Pattern LAMBDA_GROUP_PATTERN = Pattern.compile("\\(([^()\\n]*)\\)\\s*->");

    /** 匹配 Lambda 表达式单参数(无括号) */
    private static final Pattern LAMBDA_SINGLE_PATTERN = Pattern.compile(
            "(?<![\\w$])([a-zA-Z_$][a-zA-Z0-9_$]*)\\s*->");

    private JavaSourceScanner() {
        throw new AssertionError("utility class");
    }

    /** 源码中的标识符 Token,记录名称和位置范围 */
    record Token(String name, int start, int end) {
    }

    /**
     * 方法作用域:记录方法名 源码范围 参数名和局部变量名集合
     * 用于方法级别替换时的作用域匹配
     */
    record MethodScope(String name, int start, int end,
                       Set<String> params, Set<String> locals) {

        MethodScope {
            params = Collections.unmodifiableSet(new ArraySet<>(params == null ? Set.of() : params));
            locals = Collections.unmodifiableSet(new ArraySet<>(locals == null ? Set.of() : locals));
        }

        /** 判断给定偏移是否在该方法作用域内 */
        boolean contains(int offset) {
            return offset >= start && offset < end;
        }

        /** 返回该方法的形参数量 */
        int paramCount() {
            return params.size();
        }
    }

    /**
     * 解析源码中所有方法的作用域
     *
     * <p>逐行扫描源码,识别方法签名行(包含方法名和括号,后跟大括号),
     * 提取方法名 参数名 以及方法体内的局部变量名用于后续按作用域精确替换符号</p>
     */
    static List<MethodScope> findMethodScopes(String source, String classSimpleName) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyList();
        }
        List<MethodScope> scopes = new ArrayList<>();
        int[] lineStarts = lineStarts(source);
        for (int lineStart : lineStarts) {
            int lineEnd = lineEnd(source, lineStart);
            String firstLine = source.substring(lineStart, lineEnd).strip();
            if (firstLine.isBlank() || firstLine.startsWith("//")
                    || firstLine.startsWith("*") || firstLine.startsWith("@")) {
                continue;
            }
            int openParen = source.indexOf('(', lineStart);
            if (openParen < 0 || openParen > Math.min(source.length(), lineStart + 600)) {
                continue;
            }
            int closeParen = findMatchingParen(source, openParen);
            if (closeParen < 0) {
                continue;
            }
            int brace = nextNonWhitespace(source, closeParen + 1);
            while (brace >= 0 && source.charAt(brace) != '{' && source.charAt(brace) != ';') {
                if (source.charAt(brace) == '\n' && brace - closeParen > 500) {
                    break;
                }
                brace++;
                if (brace >= source.length()) {
                    brace = -1;
                    break;
                }
            }
            if (brace < 0 || brace >= source.length() || source.charAt(brace) != '{') {
                continue;
            }
            Token nameToken = previousIdentifier(source, openParen);
            if (nameToken == null || METHOD_HEADER_KEYWORDS.contains(nameToken.name())) {
                continue;
            }
            if (!looksLikeMethodHeader(source.substring(lineStart, openParen),
                    nameToken.name(), classSimpleName)) {
                continue;
            }
            int bodyEnd = findMatchingBrace(source, brace);
            if (bodyEnd < 0) {
                bodyEnd = source.length() - 1;
            }
            Set<String> params = parseParameterNames(source.substring(openParen + 1, closeParen));
            Set<String> locals = parseLocalVariableNames(source, brace + 1, bodyEnd);
            scopes.add(new MethodScope(nameToken.name(), lineStart, bodyEnd + 1, params, locals));
        }
        return scopes;
    }

    private static boolean looksLikeMethodHeader(String beforeParen, String methodName,
                                                 String classSimpleName) {
        String beforeName = beforeParen.substring(0,
                Math.max(0, beforeParen.lastIndexOf(methodName))).strip();
        if (beforeName.isBlank()) {
            return methodName.equals(classSimpleName);
        }
        String normalized = beforeName.replace('\n', ' ').replace('\r', ' ').strip();
        if (normalized.endsWith("=") || normalized.endsWith(".") || normalized.endsWith("->")) {
            return false;
        }
        String lastWord = lastWord(normalized);
        return !METHOD_HEADER_KEYWORDS.contains(lastWord);
    }

    private static Set<String> parseParameterNames(String paramsText) {
        if (paramsText == null || paramsText.isBlank()) {
            return Set.of();
        }
        Set<String> names = new LinkedHashSet<>();
        for (String rawParam : splitParams(paramsText)) {
            String param = rawParam
                    .replaceAll("@[\\w.$]+(?:\\([^)]*\\))?", " ")
                    .replace("final ", " ")
                    .replace("...", " ")
                    .strip();
            Matcher matcher = Pattern
                    .compile("([a-zA-Z_$][a-zA-Z0-9_$]*)\\s*(?:\\[\\s*\\])?\\s*$")
                    .matcher(param);
            if (matcher.find()) {
                String name = matcher.group(1);
                if (!RenameNameResolver.RESERVED_NAMES.contains(name)) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    /**
     * 解析方法体内的局部变量名
     *
     * <p>先将注释和字符串字面量替换为空白(避免误匹配),
     * 然后分别解析:普通局部变量声明 catch/for 变量 Lambda 参数</p>
     */
    private static Set<String> parseLocalVariableNames(String source, int bodyStart, int bodyEnd) {
        if (source == null || source.isEmpty() || bodyStart < 0 || bodyEnd <= bodyStart) {
            return Set.of();
        }
        String body = source.substring(bodyStart, Math.min(bodyEnd, source.length()));
        // 屏蔽注释和字符串,避免其内容干扰变量名解析
        String masked = maskCommentsAndStrings(body);
        Set<String> names = new LinkedHashSet<>();
        collectLocalDeclarations(masked, names);
        collectCatchAndForVariables(masked, names);
        collectLambdaParameters(masked, names);
        return names;
    }

    private static void collectLocalDeclarations(String body, Set<String> names) {
        Matcher matcher = LOCAL_DECL_PATTERN.matcher(body);
        while (matcher.find()) {
            String firstTypeWord = firstWord(matcher.group(2));
            if (LOCAL_DECL_SKIP_WORDS.contains(firstTypeWord)) {
                continue;
            }
            addLocalName(names, matcher.group(3));
            int statementEnd = findStatementEnd(body, matcher.end(3));
            Matcher commaMatcher = COMMA_LOCAL_PATTERN.matcher(
                    body.substring(matcher.end(3), statementEnd));
            while (commaMatcher.find()) {
                addLocalName(names, commaMatcher.group(1));
            }
        }
    }

    private static void collectCatchAndForVariables(String body, Set<String> names) {
        Matcher catchMatcher = CATCH_PARAM_PATTERN.matcher(body);
        while (catchMatcher.find()) {
            addLocalName(names, catchMatcher.group(1));
        }
        Matcher forMatcher = FOR_PARAM_PATTERN.matcher(body);
        while (forMatcher.find()) {
            addLocalName(names, forMatcher.group(1));
        }
    }

    private static void collectLambdaParameters(String body, Set<String> names) {
        Matcher groupMatcher = LAMBDA_GROUP_PATTERN.matcher(body);
        while (groupMatcher.find()) {
            for (String raw : splitParams(groupMatcher.group(1))) {
                String param = raw.strip();
                if (param.isBlank()) {
                    continue;
                }
                Matcher typed = Pattern
                        .compile("([a-zA-Z_$][a-zA-Z0-9_$]*)\\s*$")
                        .matcher(param);
                if (typed.find()) {
                    addLocalName(names, typed.group(1));
                }
            }
        }
        Matcher singleMatcher = LAMBDA_SINGLE_PATTERN.matcher(body);
        while (singleMatcher.find()) {
            addLocalName(names, singleMatcher.group(1));
        }
    }

    /**
     * 将源码中的注释和字符串字面量替换为空白字符
     *
     * <p>保留换行符位置不变,确保后续的行号/偏移计算不受影响
     * 支持:// 单行注释 /* 多行注释 双引号字符串 单引号字符字面量</p>
     */
    public static String maskCommentsAndStrings(String source) {
        char[] chars = source.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            if (i + 1 < chars.length && chars[i] == '/' && chars[i + 1] == '/') {
                int end = source.indexOf('\n', i + 2);
                int limit = end < 0 ? chars.length : end;
                for (int j = i; j < limit; j++) {
                    chars[j] = ' ';
                }
                i = limit;
                continue;
            }
            if (i + 1 < chars.length && chars[i] == '/' && chars[i + 1] == '*') {
                int end = source.indexOf("*/", i + 2);
                int limit = end < 0 ? chars.length : Math.min(chars.length, end + 2);
                for (int j = i; j < limit; j++) {
                    if (chars[j] != '\n' && chars[j] != '\r') {
                        chars[j] = ' ';
                    }
                }
                i = limit - 1;
                continue;
            }
            if (chars[i] == '"' || chars[i] == '\'') {
                char quote = chars[i];
                int end = skipQuoted(source, i, quote);
                for (int j = i; j < end; j++) {
                    if (chars[j] != '\n' && chars[j] != '\r') {
                        chars[j] = ' ';
                    }
                }
                i = end - 1;
            }
        }
        return new String(chars);
    }

    private static void addLocalName(Set<String> names, String name) {
        if (name != null && JAVA_ID.matcher(name).matches()
                && !RenameNameResolver.RESERVED_NAMES.contains(name)) {
            names.add(name);
        }
    }

    private static int findStatementEnd(String text, int start) {
        int depthParen = 0;
        int depthAngle = 0;
        for (int i = Math.max(0, start); i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '(') {
                depthParen++;
            } else if (ch == ')' && depthParen > 0) {
                depthParen--;
            } else if (ch == '<') {
                depthAngle++;
            } else if (ch == '>' && depthAngle > 0) {
                depthAngle--;
            } else if ((ch == ';' || ch == '\n') && depthParen == 0 && depthAngle == 0) {
                return i;
            }
        }
        return text.length();
    }

    private static String firstWord(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        Matcher matcher = Pattern
                .compile("([a-zA-Z_$][a-zA-Z0-9_$]*)")
                .matcher(text);
        return matcher.find() ? matcher.group(1) : "";
    }

    private static List<String> splitParams(String paramsText) {
        List<String> result = new ArrayList<>();
        int depthAngle = 0;
        int depthParen = 0;
        int start = 0;
        for (int i = 0; i < paramsText.length(); i++) {
            char ch = paramsText.charAt(i);
            if (ch == '<') {
                depthAngle++;
            } else if (ch == '>' && depthAngle > 0) {
                depthAngle--;
            } else if (ch == '(') {
                depthParen++;
            } else if (ch == ')' && depthParen > 0) {
                depthParen--;
            } else if (ch == ',' && depthAngle == 0 && depthParen == 0) {
                result.add(paramsText.substring(start, i));
                start = i + 1;
            }
        }
        result.add(paramsText.substring(start));
        return result;
    }

    static boolean isMethodContext(String source, int start, int end) {
        int next = nextNonWhitespace(source, end);
        if (next >= 0 && next < source.length() && source.charAt(next) == '(') {
            return !isPreviousKeyword(source, start, "new");
        }
        int prev = previousNonWhitespace(source, start - 1);
        return prev >= 1 && source.charAt(prev) == ':' && source.charAt(prev - 1) == ':';
    }

    static boolean isClassContext(String source, int start, int end) {
        if (isPreviousKeyword(source, start, "new")
                || isPreviousKeyword(source, start, "class")
                || isPreviousKeyword(source, start, "interface")
                || isPreviousKeyword(source, start, "enum")
                || isPreviousKeyword(source, start, "record")
                || isPreviousKeyword(source, start, "extends")
                || isPreviousKeyword(source, start, "implements")
                || isPreviousKeyword(source, start, "throws")
                || isPreviousKeyword(source, start, "import")) {
            return true;
        }
        int next = nextNonWhitespace(source, end);
        return next >= 0 && next < source.length() && source.charAt(next) == '.'
                && isPreviousKeyword(source, start, "import");
    }

    static boolean isMethodDeclarationName(String source, int start, int end) {
        int next = nextNonWhitespace(source, end);
        if (next < 0 || next >= source.length() || source.charAt(next) != '(') {
            return false;
        }
        int lineStart = source.lastIndexOf('\n', start);
        lineStart = lineStart < 0 ? 0 : lineStart + 1;
        String prefix = source.substring(lineStart, start).strip();
        return !prefix.isBlank() && !prefix.endsWith(".") && !prefix.endsWith("new");
    }

    static boolean isQualifiedIdentifier(String source, int start) {
        int prev = previousNonWhitespace(source, start - 1);
        return prev >= 0 && source.charAt(prev) == '.';
    }

    static boolean isPreviousKeyword(String source, int start, String keyword) {
        Token token = previousIdentifier(source, start);
        return token != null && token.name().equals(keyword);
    }

    static Token previousIdentifier(String source, int beforeOffset) {
        int i = Math.min(beforeOffset - 1, source.length() - 1);
        while (i >= 0 && Character.isWhitespace(source.charAt(i))) {
            i--;
        }
        if (i < 0 || !Character.isJavaIdentifierPart(source.charAt(i))) {
            return null;
        }
        int end = i + 1;
        while (i >= 0 && Character.isJavaIdentifierPart(source.charAt(i))) {
            i--;
        }
        int start = i + 1;
        if (start >= end || !Character.isJavaIdentifierStart(source.charAt(start))) {
            return null;
        }
        return new Token(source.substring(start, end), start, end);
    }

    static Token tokenAt(String source, int offset) {
        if (source == null || source.isEmpty()) {
            return null;
        }
        int pos = Math.clamp(offset, 0, source.length() - 1);
        if (!Character.isJavaIdentifierPart(source.charAt(pos))
                && pos > 0 && Character.isJavaIdentifierPart(source.charAt(pos - 1))) {
            pos--;
        }
        if (!Character.isJavaIdentifierPart(source.charAt(pos))) {
            return null;
        }
        int start = pos;
        while (start > 0 && Character.isJavaIdentifierPart(source.charAt(start - 1))) {
            start--;
        }
        int end = pos + 1;
        while (end < source.length() && Character.isJavaIdentifierPart(source.charAt(end))) {
            end++;
        }
        if (start >= end || !Character.isJavaIdentifierStart(source.charAt(start))) {
            return null;
        }
        return new Token(source.substring(start, end), start, end);
    }

    /** 返回源码 offset 处的 Java 标识符 offset 位于标识符末尾后一位时也能识别 */
    static String identifierAt(String sourceCode, int offset) {
        Token token = tokenAt(sourceCode, offset);
        return token == null ? "" : token.name();
    }

    static Token declaredClassToken(String source) {
        if (source == null || source.isBlank()) {
            return null;
        }
        String[] keywords = {"class", "interface", "enum", "record"};
        for (String keyword : keywords) {
            Matcher matcher = Pattern
                    .compile("\\b" + keyword + "\\s+([\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*)")
                    .matcher(source);
            if (matcher.find()) {
                return new Token(matcher.group(1), matcher.start(1), matcher.end(1));
            }
        }
        Matcher annotation = Pattern
                .compile("@\\s*interface\\s+([\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*)")
                .matcher(source);
        return annotation.find() ? new Token(annotation.group(1), annotation.start(1), annotation.end(1)) : null;
    }

    static boolean isLikelyTypeUsage(String source, int start, int end) {
        if (isQualifiedIdentifier(source, start)) {
            return false;
        }
        int next = nextNonWhitespace(source, end);
        while (next >= 0 && next + 1 < source.length() && source.charAt(next) == '[') {
            int close = nextNonWhitespace(source, next + 1);
            if (close < 0 || close >= source.length() || source.charAt(close) != ']') {
                break;
            }
            next = nextNonWhitespace(source, close + 1);
        }
        if (next >= 0 && next < source.length() && Character.isJavaIdentifierStart(source.charAt(next))) {
            Token nextToken = tokenAt(source, next);
            if (nextToken == null) {
                return false;
            }
            int afterNext = nextNonWhitespace(source, nextToken.end());
            if (afterNext >= 0 && afterNext < source.length()
                    && (source.charAt(afterNext) == '(' || source.charAt(afterNext) == '='
                    || source.charAt(afterNext) == ';' || source.charAt(afterNext) == ','
                    || source.charAt(afterNext) == ')' || source.charAt(afterNext) == '[')) {
                return true;
            }
        }
        int prev = previousNonWhitespace(source, start - 1);
        next = nextNonWhitespace(source, end);
        return prev >= 0 && next >= 0 && source.charAt(prev) == '(' && source.charAt(next) == ')';
    }

    static boolean isStaticClassQualifier(String source, int start, int end) {
        if (isQualifiedIdentifier(source, start)) {
            return false;
        }
        int next = nextNonWhitespace(source, end);
        if (next < 0 || next >= source.length() || source.charAt(next) != '.') {
            return false;
        }
        int afterDot = nextNonWhitespace(source, next + 1);
        return afterDot >= 0 && afterDot < source.length()
                && Character.isJavaIdentifierStart(source.charAt(afterDot));
    }

    static boolean isAnnotationUsage(String source, int start) {
        int prev = previousNonWhitespace(source, start - 1);
        return prev >= 0 && source.charAt(prev) == '@';
    }

    static boolean isPackageDeclarationToken(String source, int start) {
        int lineStart = source.lastIndexOf('\n', start);
        lineStart = lineStart < 0 ? 0 : lineStart + 1;
        String prefix = source.substring(lineStart, start).stripLeading();
        return prefix.startsWith("package ") && prefix.indexOf(';') < 0;
    }

    static boolean isClassDeclarationName(String source, int start, int end) {
        if (isPreviousKeyword(source, start, "interface")) {
            int prev = previousNonWhitespace(source, start - 1);
            int at = previousNonWhitespace(source, prev - 1);
            return at < 0 || source.charAt(at) != '@';
        }
        int prev = previousIdentifierStart(source, start);
        if (prev >= 0 && source.startsWith("interface", prev)) {
            int at = previousNonWhitespace(source, prev - 1);
            if (at >= 0 && source.charAt(at) == '@') {
                return true;
            }
        }
        return isPreviousKeyword(source, start, "class")
                || isPreviousKeyword(source, start, "interface")
                || isPreviousKeyword(source, start, "enum")
                || isPreviousKeyword(source, start, "record");
    }

    private static int previousIdentifierStart(String source, int beforeOffset) {
        Token token = previousIdentifier(source, beforeOffset);
        return token == null ? -1 : token.start();
    }

    static String qualifiedNamePrefixAt(String source, int start, int end) {
        int first = start;
        while (first >= 2 && source.charAt(first - 1) == '.') {
            int segmentEnd = first - 1;
            int segmentStart = segmentEnd - 1;
            while (segmentStart >= 0
                    && Character.isJavaIdentifierPart(source.charAt(segmentStart))) {
                segmentStart--;
            }
            segmentStart++;
            if (segmentStart >= segmentEnd
                    || !Character.isJavaIdentifierStart(source.charAt(segmentStart))) {
                break;
            }
            first = segmentStart;
        }
        if (first == start) {
            return "";
        }
        return source.substring(first, end);
    }

    static int[] lineStarts(String source) {
        List<Integer> starts = new ArrayList<>();
        starts.add(0);
        for (int i = 0; i < source.length(); i++) {
            if (source.charAt(i) == '\n' && i + 1 < source.length()) {
                starts.add(i + 1);
            }
        }
        int[] result = new int[starts.size()];
        for (int i = 0; i < starts.size(); i++) {
            result[i] = starts.get(i);
        }
        return result;
    }

    static int lineEnd(String source, int lineStart) {
        int end = source.indexOf('\n', lineStart);
        return end < 0 ? source.length() : end;
    }

    static int findMatchingParen(String source, int open) {
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char ch = source.charAt(i);
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            } else if (ch == '"' || ch == '\'') {
                i = skipQuoted(source, i, ch) - 1;
            }
        }
        return -1;
    }

    static int findMatchingBrace(String source, int open) {
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            if (startsWith(source, i, "//")) {
                int end = source.indexOf('\n', i + 2);
                i = end < 0 ? source.length() - 1 : end;
                continue;
            }
            if (startsWith(source, i, "/*")) {
                int end = source.indexOf("*/", i + 2);
                i = end < 0 ? source.length() - 1 : end + 1;
                continue;
            }
            char ch = source.charAt(i);
            if (ch == '"' || ch == '\'') {
                i = skipQuoted(source, i, ch) - 1;
                continue;
            }
            if (ch == '{') {
                depth++;
            } else if (ch == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    static int skipQuoted(String source, int start, char quote) {
        boolean block = quote == '"' && source.startsWith("\"\"\"", start);
        int i = start + (block ? 3 : 1);
        while (i < source.length()) {
            char ch = source.charAt(i);
            if (ch == '\\') {
                i += 2;
                continue;
            }
            i++;
            if (ch == quote && (!block || source.startsWith("\"\"", i))) {
                if (block) {
                    i += 2;
                }
                break;
            }
        }
        return Math.min(i, source.length());
    }

    static int nextNonWhitespace(String source, int start) {
        for (int i = Math.max(0, start); i < source.length(); i++) {
            if (!Character.isWhitespace(source.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    static int previousNonWhitespace(String source, int start) {
        for (int i = Math.min(start, source.length() - 1); i >= 0; i--) {
            if (!Character.isWhitespace(source.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    private static String lastWord(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        Matcher matcher = Pattern
                .compile("([a-zA-Z_$][a-zA-Z0-9_$]*)\\s*$")
                .matcher(text);
        return matcher.find() ? matcher.group(1) : "";
    }

    static boolean startsWith(String text, int offset, String prefix) {
        return offset >= 0 && offset + prefix.length() <= text.length()
                && text.startsWith(prefix, offset);
    }
}
