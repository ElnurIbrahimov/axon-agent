package me.rerere.rikkahub.data.ai.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryRelevanceTest {

    private val offered = setOf(3, 7, 12, 20)

    @Test
    fun `reads the kept ids and drops ids that were never offered`() {
        assertEquals(setOf(3, 12), MemoryRelevance.parse("""{"keep": [3, 12, 99]}""", offered))
    }

    @Test
    fun `reads an answer wrapped in prose or a code fence, and ids written as strings`() {
        val raw = "Here you go:\n```json\n{\"keep\": [\"7\", \"[20]\"]}\n```"
        assertEquals(setOf(7, 20), MemoryRelevance.parse(raw, offered))
    }

    @Test
    fun `an empty list keeps nothing, an unreadable answer keeps everything`() {
        assertEquals(emptySet<Int>(), MemoryRelevance.parse("""{"keep": []}""", offered))
        assertNull(MemoryRelevance.parse("all of them look useful", offered))
        assertNull(MemoryRelevance.parse("""{"keep": "3"}""", offered))
        assertNull(MemoryRelevance.parse("""{"keep": [3""", offered))
    }

    @Test
    fun `the prompt lists every memory by id on one line`() {
        val prompt = MemoryRelevance.prompt(
            "What tea should I drink?",
            listOf(3 to "Likes green tea", 7 to "Has a sister\nin Baku"),
        )
        assertTrue(prompt, prompt.contains("- [3] Likes green tea\n"))
        assertTrue(prompt, prompt.contains("- [7] Has a sister in Baku\n"))
        assertTrue(prompt, prompt.contains("What tea should I drink?"))
    }
}
