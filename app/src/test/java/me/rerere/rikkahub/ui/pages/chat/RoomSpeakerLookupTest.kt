package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.components.room.RoomRoster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * In the chat list, each message shows the member that wrote it, and a swipe on a member's answer
 * replies to that member. Outside a room nothing changes: a message with no speaker belongs to the
 * chat's own assistant and nothing can be swiped.
 */
class RoomSpeakerLookupTest {

    private val sam = Assistant(name = "Sam")
    private val dana = Assistant(name = "Dana")
    private val byId = listOf(sam, dana).associateBy { it.id }
    private val roster = RoomRoster.of(sam.id, listOf(sam.id, dana.id), listOf(sam, dana), dark = false, defaultName = "Default assistant")

    private fun answer(speaker: Uuid?) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Friday works.")), speakerId = speaker)

    private fun owner() = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Which day?")))

    // ---- whose face and name ----

    @Test
    fun `a member's message shows that member, not the chat's own assistant`() {
        assertEquals(dana, speakerAssistantOf(answer(dana.id), byId, chatAssistantId = sam.id))
    }

    @Test
    fun `a message with no speaker belongs to the chat's own assistant`() {
        assertEquals("a 1:1 chat, or a message from before rooms", sam, speakerAssistantOf(answer(null), byId, chatAssistantId = sam.id))
        assertEquals(dana, speakerAssistantOf(answer(null), byId, chatAssistantId = dana.id))
    }

    @Test
    fun `a member that was deleted shows nobody rather than someone else`() {
        assertNull(speakerAssistantOf(answer(Uuid.random()), byId, chatAssistantId = sam.id))
    }

    // ---- who a swipe replies to ----

    @Test
    fun `a swipe on a member's finished answer replies to that member`() {
        assertEquals(dana.id, swipeReplyPeer(answer(dana.id), roster, streaming = emptySet())?.id)
        assertEquals("an answer with no speaker is the host's", sam.id, swipeReplyPeer(answer(null), roster, streaming = emptySet())?.id)
    }

    @Test
    fun `nothing to swipe while the answer is still being written, on his own message, or outside a room`() {
        val writing = answer(dana.id)
        assertNull(swipeReplyPeer(writing, roster, streaming = setOf(writing.id)))
        assertNull(swipeReplyPeer(owner(), roster, streaming = emptySet()))
        assertNull(swipeReplyPeer(answer(dana.id), roster = null, streaming = emptySet()))
    }
}
