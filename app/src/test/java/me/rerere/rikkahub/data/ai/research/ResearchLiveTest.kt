package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Test

class ResearchLiveTest {

    @Test
    fun `a page that could not be opened is not counted as read, even with its search snippet`() {
        val next = ResearchProgress(runId = "r", startedAtMs = 0).apply(
            ResearchProgressUpdate(
                sources = listOf(
                    ResearchSource("a", "A", "https://a.example/", "a.example", text = "the full page"),
                    ResearchSource("b", "B", "https://b.example/", "b.example", text = "search snippet", readError = "http_403"),
                ),
            ),
        )

        assertEquals(1, next.read)
        assertEquals(1, next.unreadable)
        assertEquals(listOf(true, false), next.recent.map { it.read })
    }
}
