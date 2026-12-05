package me.rerere.rikkahub.ui.pages.assistant.detail

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Test

class SystemPromptEditsTest {

    @Test
    fun `typing the system prompt keeps a change made meanwhile to another setting`() = runBlocking {
        val edits = systemPromptEdits(flowOf("Be brief.", "Be brief and kind.")).toList()
        // The temperature was changed after the page opened; the typed prompt must not undo it.
        val stored = Assistant(name = "A", systemPrompt = "Be brief.", temperature = 0.2f)

        assertEquals(1, edits.size)
        val saved = edits.single()(stored)
        assertEquals("Be brief and kind.", saved.systemPrompt)
        assertEquals(0.2f, saved.temperature)
    }
}
