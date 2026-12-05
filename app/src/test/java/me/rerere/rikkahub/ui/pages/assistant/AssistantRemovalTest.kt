package me.rerere.rikkahub.ui.pages.assistant

import me.rerere.rikkahub.data.datastore.DEFAULT_ASSISTANT_ID
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.seedAssistants
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** No assistant is built in for good: the shipped ones can be deleted and stay deleted. */
class AssistantRemovalTest {

    private val mine = Assistant(id = Uuid.random(), name = "Marianne")
    private val shipped = Assistant(id = DEFAULT_ASSISTANT_ID, name = "Shirogane")

    @Test
    fun `a fresh install starts with the shipped assistants`() {
        assertTrue(seedAssistants(emptyList()).any { it.id == DEFAULT_ASSISTANT_ID })
    }

    @Test
    fun `a deleted shipped assistant is not brought back on the next start`() {
        assertEquals(listOf(mine.id), seedAssistants(listOf(mine)).map { it.id })
    }

    @Test
    fun `any assistant can be deleted while another one is left`() {
        assertTrue(canDeleteAssistant(count = 2))
        assertFalse("the last assistant stays", canDeleteAssistant(count = 1))
    }

    @Test
    fun `deleting the selected assistant selects one that is left`() {
        val settings = Settings(assistants = listOf(shipped, mine), assistantId = shipped.id)
        val after = settings.removingAssistant(shipped.id)
        assertEquals(listOf(mine.id), after.assistants.map { it.id })
        assertEquals(mine.id, after.assistantId)
    }

    @Test
    fun `the last assistant is never removed`() {
        val settings = Settings(assistants = listOf(mine), assistantId = mine.id)
        assertEquals(listOf(mine.id), settings.removingAssistant(mine.id).assistants.map { it.id })
    }
}
