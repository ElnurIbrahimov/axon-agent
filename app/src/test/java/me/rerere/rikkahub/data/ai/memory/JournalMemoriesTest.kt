package me.rerere.rikkahub.data.ai.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The nightly page leaves its decisions and its ongoing themes in memory. */
class JournalMemoriesTest {

    private fun day(date: String, decisions: List<String> = emptyList(), recurring: List<String> = emptyList()) =
        DayEpisode(date = date, summary = "s", decisions = decisions, recurring = recurring)

    @Test
    fun `decisions become decision memories with their date`() {
        val items = journalMemories(day("2026-11-14", decisions = listOf("Use DeepSeek for agents", " ", "Use DeepSeek for agents")), emptyList())
        assertEquals(listOf(JournalMemory("Decided on 2026-11-14: Use DeepSeek for agents", "decision")), items)
    }

    @Test
    fun `only themes seen on an earlier recent day become projects`() {
        val before = listOf(day("2026-11-12", recurring = listOf("Axon redesign")), day("2026-11-01", recurring = listOf("Old thing")))
        val items = journalMemories(day("2026-11-14", recurring = listOf("axon redesign", "One-off")), before)
        assertEquals(listOf(JournalMemory("Ongoing: axon redesign", "project")), items)
    }

    @Test
    fun `a busy day is capped`() {
        val items = journalMemories(day("2026-11-14", decisions = (1..9).map { "d$it" }), emptyList())
        assertTrue(items.size <= 3)
    }
}
