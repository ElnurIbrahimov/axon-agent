package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/** Share starts with the tapped message; "Select all" then takes every message, not none. */
class ShareSelectAllTest {

    private val all = List(4) { Uuid.random() }

    @Test
    fun `select all after share selects every message`() {
        assertEquals(all, selectAllResult(shareSelection(all[2]), all))
    }

    @Test
    fun `select all from nothing selects every message`() {
        assertEquals(all, selectAllResult(emptyList(), all))
    }

    @Test
    fun `select all when everything is selected clears`() {
        assertEquals(emptyList<Uuid>(), selectAllResult(all.reversed(), all))
    }

    @Test
    fun `an empty chat stays empty`() {
        assertEquals(emptyList<Uuid>(), selectAllResult(emptyList(), emptyList()))
    }

    @Test
    fun `select all picks only what the chat shows, not the app's own hidden turns`() {
        // A scheduled job's task (appOrigin) is hidden in the chat; it went into the export too.
        fun node(role: MessageRole, appOrigin: String? = null) = MessageNode(
            messages = listOf(UIMessage(role = role, parts = listOf(UIMessagePart.Text("t")), appOrigin = appOrigin)),
        )
        val asked = node(MessageRole.USER)
        val hiddenTask = node(MessageRole.USER, appOrigin = "cron")
        val reply = node(MessageRole.ASSISTANT)
        assertEquals(listOf(asked.id, reply.id), shareSelectableIds(listOf(asked, hiddenTask, reply)))
    }
}
