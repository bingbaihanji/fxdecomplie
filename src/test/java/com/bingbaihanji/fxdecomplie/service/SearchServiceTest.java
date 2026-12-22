package com.bingbaihanji.fxdecomplie.service;

import com.bingbaihanji.fxdecomplie.model.search.SearchOptions;
import com.bingbaihanji.fxdecomplie.model.search.SearchResult;
import com.bingbaihanji.fxdecomplie.model.search.SearchScope;
import com.bingbaihanji.fxdecomplie.service.search.SearchProvider;
import com.bingbaihanji.fxdecomplie.service.search.SearchService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SearchServiceTest {

    @Test
    void honorsConfiguredResultLimit() {
        SearchService service = new SearchService();
        service.addProvider((query, sourceCache) -> java.util.stream.IntStream.range(0, 20)
                .mapToObj(i -> new SearchResult("C" + i + ".class", "match " + i,
                        i + 1, SearchResult.MatchType.CODE_TEXT))
                .toList());

        List<SearchResult> results = service.searchAll("match", Map.of(), 7);

        assertEquals(7, results.size());
    }

    @Test
    void excludePatternsUseGlobWildcards() {
        SearchService service = new SearchService();
        service.setExcludePatterns(List.of("*/internal/*", "*Generated.class"));
        service.addProvider((query, sourceCache) -> List.of(
                new SearchResult("com/example/App.class", "match", 1, SearchResult.MatchType.CLASS_NAME),
                new SearchResult("com/example/internal/Hidden.class", "match", 1, SearchResult.MatchType.CLASS_NAME),
                new SearchResult("com/example/FooGenerated.class", "match", 1, SearchResult.MatchType.CLASS_NAME)));

        List<SearchResult> results = service.searchAll("match", Map.of(), 10);

        assertEquals(1, results.size());
        assertEquals("com/example/App.class", results.getFirst().fullPath());
    }

    @Test
    void scopedSearchOnlyRunsMatchingProviders() {
        SearchService service = new SearchService();
        AtomicInteger classRuns = new AtomicInteger();
        AtomicInteger bytecodeRuns = new AtomicInteger();
        service.addProvider(new SearchProvider() {

            @Override
            public List<SearchResult> search(String query, Map<String, String> sourceCache) {
                classRuns.incrementAndGet();
                return List.of(new SearchResult("A.class", "A", 1,
                        SearchResult.MatchType.CLASS_NAME));
            }

            @Override
            public boolean supports(SearchScope scope) {
                return scope == SearchScope.ALL || scope == SearchScope.CLASS;
            }
        });
        service.addProvider(new SearchProvider() {

            @Override
            public List<SearchResult> search(String query, Map<String, String> sourceCache) {
                bytecodeRuns.incrementAndGet();
                return List.of(new SearchResult("A.class", "bytecode", 1,
                        SearchResult.MatchType.BYTECODE_TEXT));
            }

            @Override
            public boolean supports(SearchScope scope) {
                return scope == SearchScope.ALL || scope == SearchScope.BYTECODE;
            }
        });

        List<SearchResult> results = service.searchAll("A", Map.of(),
                SearchOptions.DEFAULT, 10, SearchScope.CLASS);

        assertEquals(1, results.size());
        assertEquals(1, classRuns.get());
        assertEquals(0, bytecodeRuns.get());
    }
}
