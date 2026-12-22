package com.bingbaihanji.fxdecomplie.service.search;

import com.bingbaihanji.fxdecomplie.model.search.SearchOptions;
import com.bingbaihanji.fxdecomplie.model.search.SearchResult;
import com.bingbaihanji.fxdecomplie.model.search.SearchScope;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 搜索策略接口每种实现对应一种搜索维度
 *
 * @author bingbaihanji
 * @date 2026-06-17
 */
public interface SearchProvider {

    /** 在给定的源码缓存中搜索匹配 {@code query} 的结果 */
    List<SearchResult> search(String query, Map<String, String> sourceCache);

    /** @return 当前 provider 是否支持指定搜索范围(默认支持 ALL 和 null) */
    default boolean supports(SearchScope scope) {
        return scope == null || scope == SearchScope.ALL;
    }

    /** 带搜索选项的搜索(默认忽略选项,向后兼容) */
    default List<SearchResult> search(String query, Map<String, String> sourceCache,
                                      SearchOptions options) {
        return search(query, sourceCache);
    }

    /**
     * 预编译搜索模式,避免在循环中重复编译 Pattern
     *
     * <p>正则模式返回编译后的正则 Pattern;非正则整词模式返回整词 Pattern;
     * 非正则普通模式返回字面量 Pattern(等价于 contains).</p>
     *
     * @param options 搜索选项
     * @param query   搜索查询字符串
     * @return 预编译的 Pattern;选项或查询为空时返回 null
     */
    default Pattern compileSearchPattern(SearchOptions options, String query) {
        if (options == null || query == null) {
            return null;
        }
        try {
            if (options.regex()) {
                int flags = options.caseSensitive() ? 0 : Pattern.CASE_INSENSITIVE;
                return Pattern.compile(query, flags);
            }
            String needle = options.caseSensitive()
                    ? query : query.toLowerCase(java.util.Locale.ROOT);
            if (options.wholeWord()) {
                String pattern = "(?<![\\p{javaJavaIdentifierPart}])"
                        + Pattern.quote(needle)
                        + "(?![\\p{javaJavaIdentifierPart}])";
                return Pattern.compile(pattern);
            }
            return Pattern.compile(Pattern.quote(needle));
        } catch (PatternSyntaxException e) {
            return null;
        }
    }

    /**
     * 检查某一行是否匹配查询,考虑所有搜索选项
     *
     * <p>正则模式下忽略整词匹配选项(用户自行在正则中包含 {@code \b}),
     * 避免 {@code \b^foo\b} 等语义矛盾的组合</p>
     *
     * @param line    待匹配的行文本
     * @param query   搜索字符串或正则
     * @param options 搜索选项(正则 大小写 整词匹配)
     * @return 匹配成功返回 true
     */
    default boolean lineMatches(String line, String query, SearchOptions options) {
        return lineMatches(line, query, options, null);
    }

    /**
     * 检查某一行是否匹配查询,使用预编译的 Pattern 避免重复编译
     *
     * <p>正则模式下忽略整词匹配选项(用户自行在正则中包含 {@code \b}),
     * 避免 {@code \b^foo\b} 等语义矛盾的组合</p>
     *
     * @param line         待匹配的行文本
     * @param query        搜索字符串或正则
     * @param options      搜索选项(正则 大小写 整词匹配)
     * @param precompiled  预编译的 Pattern(由 {@link #compileSearchPattern} 生成),
     *                     可为 null,此时在方法内按需构建
     * @return 匹配成功返回 true
     */
    default boolean lineMatches(String line, String query, SearchOptions options,
                                Pattern precompiled) {
        if (line == null || query == null || options == null) {
            return false;
        }

        if (options.regex()) {
            if (precompiled != null) {
                return precompiled.matcher(line).find();
            }
            try {
                int flags = options.caseSensitive() ? 0 : Pattern.CASE_INSENSITIVE;
                return Pattern.compile(query, flags).matcher(line).find();
            } catch (PatternSyntaxException e) {
                return false;
            }
        }

        String content = options.caseSensitive() ? line : line.toLowerCase(java.util.Locale.ROOT);

        if (options.wholeWord()) {
            Pattern pattern = precompiled;
            if (pattern == null) {
                String q = options.caseSensitive() ? query : query.toLowerCase(java.util.Locale.ROOT);
                // 使用 Unicode 感知的 Java 标识符边界替代 \w
                pattern = Pattern.compile("(?<![\\p{javaJavaIdentifierPart}])"
                        + Pattern.quote(q)
                        + "(?![\\p{javaJavaIdentifierPart}])");
            }
            return pattern.matcher(content).find();
        }

        if (precompiled != null) {
            return precompiled.matcher(content).find();
        }
        String q = options.caseSensitive() ? query : query.toLowerCase(java.util.Locale.ROOT);
        return content.contains(q);
    }
}
