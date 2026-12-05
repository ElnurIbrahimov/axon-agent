package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.Supersession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Memory SOTA program - the recall prompt's "previous" transition lines: only superseded
 * entries carry them, newest first, capped at [MEMORY_MAX_PREVIOUS_ENTRIES] and truncated
 * to 120 chars so history can never balloon the section.
 */
class MemoryPromptPreviousTest {

    private fun memory(id: Int, content: String, pinned: Boolean = false) = AssistantMemory(
        id = id,
        content = content,
        pinned = pinned,
    )

    @Test
    fun `previous rides an entry with a recent supersession`() {
        val prompt = buildMemoryPrompt(
            memories = listOf(memory(1, "User lives in Berlin")),
            previous = mapOf(1 to Supersession("User lives in Baku", 5L, "conflict")),
        )
        // dig 03 F28 - the line now carries the reason so the model can tell a correction
        // (conflict) from a revert (restore).
        assertTrue(prompt.contains("\"previous\": \"User lives in Baku (conflict)\""))

        val reverted = buildMemoryPrompt(
            memories = listOf(memory(1, "User lives in Berlin")),
            previous = mapOf(1 to Supersession("User lives in Baku", 5L, "restore")),
        )
        assertTrue(reverted.contains("(restore)"))
    }

    @Test
    fun `entries without a supersession carry no previous key`() {
        val prompt = buildMemoryPrompt(
            memories = listOf(memory(1, "User prefers Vim")),
        )
        assertFalse(prompt.contains("\"previous\""))
    }

    @Test
    fun `previous lines cap at ten entries newest first`() {
        val memories = (1..12).map { memory(it, "fact $it") }
        val previous = (1..12).associateWith { Supersession("old $it", it.toLong(), "update") }

        val prompt = buildMemoryPrompt(memories = memories, previous = previous)

        assertEquals(MEMORY_MAX_PREVIOUS_ENTRIES, "\"previous\"".toRegex().findAll(prompt).count())
        assertTrue(prompt.contains("\"old 12 (update)\""))
        assertFalse(prompt.contains("\"old 1\""))
        assertFalse(prompt.contains("\"old 2\""))
    }

    @Test
    fun `previous text trims on a word boundary within the char budget`() {
        // dig 03 F28 - the old render cut mid-word at exactly 120 chars.
        val words = "alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu " +
            "nu xi omicron pi rho sigma tau upsilon phi chi psi omega ONE_WORD_TAIL"
        val prompt = buildMemoryPrompt(
            memories = listOf(memory(1, "current")),
            previous = mapOf(1 to Supersession(words, 9L, "update")),
        )
        assertTrue(prompt.contains("alpha beta gamma"))
        assertFalse("no mid-word tail", prompt.contains("ONE_WORD_TAIL"))
        assertFalse(prompt.contains("omeg"))
        assertTrue("reason survives the trim", prompt.contains("(update)"))
    }
}
