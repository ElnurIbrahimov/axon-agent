package me.rerere.rikkahub.service.bubble

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** When the floating reply bubble shows, and what a quick reply from it sends. */
class ReplyBubblePolicyTest {

    private val a = Uuid.random()
    private val b = Uuid.random()

    private fun view(
        enabled: Boolean = true,
        permitted: Boolean = true,
        foreground: Boolean = false,
        running: List<Uuid> = listOf(a),
        done: Map<Uuid, Long> = emptyMap(),
        now: Long = 10_000L,
        dismissed: Set<Uuid> = emptySet(),
    ) = bubbleView(enabled, permitted, foreground, running, done, now, dismissed)

    @Test
    fun `a reply writing while the app is away shows the bubble for the newest chat`() {
        assertEquals(BubbleView.Shown(b, running = true, more = 1), view(running = listOf(a, b)))
    }

    @Test
    fun `no bubble when switched off, without the permission, in the app, or with nothing running`() {
        assertEquals(BubbleView.Hidden, view(enabled = false))
        assertEquals(BubbleView.Hidden, view(permitted = false))
        assertEquals(BubbleView.Hidden, view(foreground = true))
        assertEquals(BubbleView.Hidden, view(running = emptyList()))
    }

    @Test
    fun `a finished reply shows done for a few seconds, then the bubble goes`() {
        val done = mapOf(a to 9_000L)
        assertEquals(BubbleView.Shown(a, running = false, more = 0), view(running = emptyList(), done = done, now = 9_000L + 1_000L))
        assertEquals(BubbleView.Hidden, view(running = emptyList(), done = done, now = 9_000L + BUBBLE_DONE_SHOW_MS))
    }

    @Test
    fun `a bubble dragged away stays away for that reply`() {
        assertEquals(BubbleView.Hidden, view(dismissed = setOf(a)))
        assertEquals(BubbleView.Shown(a, running = true, more = 0), view(running = listOf(a, b), dismissed = setOf(b)))
    }

    @Test
    fun `scheduled jobs, sub-agents and hidden check chats never get a bubble`() {
        val chat = me.rerere.rikkahub.data.model.Conversation.ofId(a)
        assertTrue(isBubbleChat(headless = false, conversation = chat.copy(title = "Trip plan")))
        assertFalse(isBubbleChat(headless = true, conversation = chat.copy(title = "Trip plan")))
        val scratch = me.rerere.rikkahub.service.AppOrigin.SCRATCH_TITLE_PREFIXES.first() + " check"
        assertFalse(isBubbleChat(headless = false, conversation = chat.copy(title = scratch)))
    }

    @Test
    fun `the chat offers the permission only when a bubble would have shown`() {
        assertTrue(bubbleWantsPermission(enabled = true, permitted = false, appInForeground = false, running = listOf(a)))
        assertFalse(bubbleWantsPermission(enabled = true, permitted = true, appInForeground = false, running = listOf(a)))
        assertFalse(bubbleWantsPermission(enabled = false, permitted = false, appInForeground = false, running = listOf(a)))
        assertFalse(bubbleWantsPermission(enabled = true, permitted = false, appInForeground = true, running = listOf(a)))
    }

    @Test
    fun `a quick reply sends the typed text to that chat, a blank one sends nothing`() {
        val sent = mutableListOf<Pair<Uuid, List<UIMessagePart>>>()
        assertTrue(sendQuickReply(a, "  thanks, go on  ") { id, parts -> sent += id to parts })
        assertFalse(sendQuickReply(a, "   ") { id, parts -> sent += id to parts })
        assertEquals(1, sent.size)
        assertEquals(a, sent.single().first)
        assertEquals("thanks, go on", (sent.single().second.single() as UIMessagePart.Text).text)
    }

    @Test
    fun `a reply waiting for the owner keeps its bubble, amber, until it runs again`() {
        val shown = bubbleView(
            enabled = true, permitted = true, appInForeground = false, running = emptyList(),
            done = emptyMap(), nowMs = 999_999L, needsYou = setOf(a),
        )
        assertEquals(BubbleView.Shown(a, running = false, more = 0, state = BubbleState.NEEDS_YOU), shown)
        // Writing wins over waiting.
        val writing = bubbleView(
            enabled = true, permitted = true, appInForeground = false, running = listOf(b),
            done = emptyMap(), nowMs = 0L, needsYou = setOf(a),
        )
        assertEquals(BubbleState.WRITING, (writing as BubbleView.Shown).state)
    }

    @Test
    fun `a failed reply shows red for longer than a done one`() {
        val failedAt = mapOf(a to 1_000L)
        val inWindow = bubbleView(true, true, false, emptyList(), emptyMap(), 1_000L + BUBBLE_DONE_SHOW_MS + 1, failed = failedAt)
        assertEquals(BubbleState.FAILED, (inWindow as BubbleView.Shown).state)
        val gone = bubbleView(true, true, false, emptyList(), emptyMap(), 1_000L + BUBBLE_FAILED_SHOW_MS + 1, failed = failedAt)
        assertEquals(BubbleView.Hidden, gone)
    }

    @Test
    fun `an ended reply is waiting, failed or done`() {
        fun reply(vararg parts: UIMessagePart, stop: String? = null) = me.rerere.ai.ui.UIMessage(
            role = me.rerere.ai.core.MessageRole.ASSISTANT,
            parts = parts.toList(),
        ).let { if (stop != null) it.copy(stopReason = stop) else it }
        val pending = UIMessagePart.Tool(
            toolCallId = "t", toolName = "send_sms", input = "{}",
            approvalState = me.rerere.ai.ui.ToolApprovalState.Pending,
        )
        assertEquals(BubbleState.NEEDS_YOU, endedState(reply(pending)))
        assertEquals(BubbleState.FAILED, endedState(reply(UIMessagePart.Text("half"), stop = "failed")))
        assertEquals(BubbleState.DONE, endedState(reply(UIMessagePart.Text("all done"))))
        assertEquals(BubbleState.DONE, endedState(null))
        // The turn failed before writing: the owner's message is still last.
        assertEquals(BubbleState.FAILED, endedState(me.rerere.ai.ui.UIMessage(role = me.rerere.ai.core.MessageRole.USER, parts = listOf(UIMessagePart.Text("hi")))))
        // A room round that ended on a member's failed call.
        assertEquals(BubbleState.FAILED, endedState(me.rerere.rikkahub.room.RoomPass.failureMarker(kotlin.uuid.Uuid.random())))
    }
}
