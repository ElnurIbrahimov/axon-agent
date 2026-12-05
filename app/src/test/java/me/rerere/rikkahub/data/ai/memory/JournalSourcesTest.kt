package me.rerere.rikkahub.data.ai.memory

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The nightly journal page read every chat of the day as the owner's own: scheduled-job runs,
 * Telegram chats, sub-agents, skill tests, external automations and chats with an assistant
 * whose memory is off or kept apart. Their content became "what you worked on", and their open
 * loops became the owner's commitments. Only the owner's own chats with a global-memory
 * assistant count now.
 */
class JournalSourcesTest {

    private val global = Assistant(name = "global", enableMemory = true, useGlobalMemory = true)
    private val apart = Assistant(name = "apart", enableMemory = true, useGlobalMemory = false)
    private val off = Assistant(name = "off", enableMemory = false, useGlobalMemory = true)
    private val settings = Settings(assistants = listOf(global, apart, off))

    private fun chat(title: String, assistant: Assistant = global, id: Uuid = Uuid.random()) = Conversation.ofId(
        id,
        assistantId = assistant.id,
        messages = listOf(
            MessageNode(messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("planning the $title trip"))))),
        ),
    ).copy(title = title)

    @Test
    fun `only the owner's own chats with a global-memory assistant feed the journal`() {
        val cronChat = Uuid.random()
        val telegramChat = Uuid.random()
        val excluded = setOf(cronChat.toString(), telegramChat.toString())
        fun included(c: Conversation) = journalIncludes(c, settings, excluded)

        assertEquals(true, included(chat("Lisbon")))
        assertEquals("a scheduled job's chat", false, included(chat("Morning brief", id = cronChat)))
        assertEquals("a Telegram chat", false, included(chat("[Telegram 42]", id = telegramChat)))
        assertEquals(false, included(chat("[Sub-agent] summarise")))
        assertEquals(false, included(chat("[External] Tasker")))
        assertEquals(false, included(chat("[Skill test] weather")))
        assertEquals(false, included(chat("[Forge draft] a skill")))
        assertEquals("memory off", false, included(chat("Porto", assistant = off)))
        assertEquals("memory kept apart", false, included(chat("Faro", assistant = apart)))
    }

    @Test
    fun `the day's transcript leaves out what the journal must not read`() {
        val mine = chat("Lisbon")
        val subAgent = chat("[Sub-agent] research")
        val date = mine.currentMessages.first().createdAt.date.toString()

        val transcript = dayTranscript(listOf(mine, subAgent), date) { journalIncludes(it, settings, emptySet()) }

        assertEquals(listOf(mine.id.toString()), transcript.conversationIds)
    }
}
