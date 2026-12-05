package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Test

class ResultCountClampTest {
    @Test
    fun `tavily asks for at most 20 results`() {
        assertEquals(20, TavilySearchService.maxResults(50))
        assertEquals(20, TavilySearchService.maxResults(21))
        assertEquals(20, TavilySearchService.maxResults(20))
        assertEquals(10, TavilySearchService.maxResults(10))
    }

    @Test
    fun `perplexity asks for at most 20 results`() {
        assertEquals(20, PerplexitySearchService.maxResults(50))
        assertEquals(20, PerplexitySearchService.maxResults(21))
        assertEquals(20, PerplexitySearchService.maxResults(20))
        assertEquals(1, PerplexitySearchService.maxResults(1))
    }
}
