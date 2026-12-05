package me.rerere.rikkahub.subagent

import kotlin.uuid.Uuid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A sub-agent dispatched from an incognito chat worked in an ordinary chat, which was saved and
 * listed like any other: the delegated work outlived the incognito chat it came from.
 */
class SubAgentRunConversationTest {

    private val assistant = Uuid.random()
    private val request = SubAgentRequest(task = "summarise the thread", label = "summary")

    @Test
    fun `a sub-agent of an incognito chat is incognito too`() {
        assertTrue(subAgentRunConversation(assistant, request, chatModelId = null, parentEphemeral = true).isEphemeral)
        assertFalse(subAgentRunConversation(assistant, request, chatModelId = null, parentEphemeral = false).isEphemeral)
    }

    @Test
    fun `the run chat keeps its assistant, title and model`() {
        val model = Uuid.random()
        val conv = subAgentRunConversation(assistant, request, chatModelId = model, parentEphemeral = false)
        assertEquals(assistant, conv.assistantId)
        assertEquals("[Sub-agent] summary", conv.title)
        assertEquals(model, conv.chatModelId)
    }
}
