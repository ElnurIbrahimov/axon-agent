package me.rerere.rikkahub.ui.activity

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.MessageQueueState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * The floating assistant reads its answer card from the chat through assistTurnOf: which reply it
 * shows, which waiting call it offers, which error, and whether the card opens at all.
 */
class AssistTurnTest {

    private val chatId = Uuid.random()

    private fun chat(vararg nodes: MessageNode) = Conversation.ofId(chatId, messages = nodes.toList())

    private fun reply(vararg parts: UIMessagePart, finished: Boolean = false) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = parts.toList(),
        finishedAt = if (finished) LocalDateTime(2026, 12, 7, 9, 30) else null,
    )

    private fun call(
        id: String,
        name: String = "send_sms",
        pending: Boolean = true,
        output: List<UIMessagePart> = emptyList(),
    ) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = name,
        input = "{}",
        output = output,
        approvalState = if (pending) ToolApprovalState.Pending else ToolApprovalState.Auto,
    )

    private fun turnOf(
        conversation: Conversation? = null,
        processingStatus: String? = null,
        queueState: MessageQueueState? = null,
        generating: Boolean = false,
        errors: List<ChatError> = emptyList(),
        conversationUuid: Uuid? = chatId,
    ) = assistTurnOf(
        conversation = conversation,
        processingStatus = processingStatus,
        queueState = queueState,
        generating = generating,
        errors = errors,
        conversationUuid = conversationUuid,
    )

    @Test
    fun `a panel with no conversation yet shows nothing`() {
        val turn = turnOf(conversation = null, conversationUuid = null)
        assertNull(turn.conversationUuid)
        assertEquals("", turn.answerText)
        assertFalse(turn.answerFinished)
        assertNull(turn.pendingTool)
        assertNull(turn.visibleError)
        assertFalse(turn.queuePaused)
        assertFalse(turn.hasContent)
    }

    @Test
    fun `the answer is the chosen version of the newest reply, trimmed`() {
        val older = MessageNode.of(UIMessage.assistant("Old answer for Sam"))
        val question = MessageNode.of(UIMessage.user("Dana asks about the weather"))
        val newest = MessageNode(
            messages = listOf(UIMessage.assistant("first try"), UIMessage.assistant("  Sunny all day, Dana.\n")),
            selectIndex = 1,
        )
        assertEquals("Sunny all day, Dana.", turnOf(chat(older, question, newest)).answerText)
        // A question sent after the last reply leaves that reply showing until the next one starts.
        assertEquals("Old answer for Sam", turnOf(chat(older, question)).answerText)
        assertEquals("", turnOf(chat(question)).answerText)
    }

    @Test
    fun `a reply counts as finished only once it has its finish time`() {
        assertFalse(turnOf(chat(MessageNode.of(reply(UIMessagePart.Text("Still writing"))))).answerFinished)
        assertTrue(turnOf(chat(MessageNode.of(reply(UIMessagePart.Text("Done, Leonie."), finished = true)))).answerFinished)
    }

    @Test
    fun `the waiting call is the first one still pending in the newest reply`() {
        val ran = call("call-1", output = listOf(UIMessagePart.Text("sent")))
        val automatic = call("call-2", pending = false)
        val waiting = call("call-3", name = "read_contacts")
        val later = call("call-4", name = "ask_user")
        assertSame(waiting, turnOf(chat(MessageNode.of(reply(ran, automatic, waiting, later)))).pendingTool)

        // A call still waiting in an older reply is not offered once a newer reply exists.
        val oldWaiting = MessageNode.of(reply(call("call-5")))
        val newer = MessageNode.of(reply(UIMessagePart.Text("Here is the list, Sam.")))
        assertNull(turnOf(chat(oldWaiting, newer)).pendingTool)
        assertNull(turnOf(chat(MessageNode.of(reply(ran, automatic)))).pendingTool)
    }

    @Test
    fun `the error shown is the newest of this chat's and the app's, never another chat's`() {
        val appWide = ChatError(title = "No network", error = RuntimeException("offline"))
        val mine = ChatError(title = "Key rejected", error = RuntimeException("401"), conversationId = chatId)
        val theirs = ChatError(title = "Leonie's chat failed", error = RuntimeException("500"), conversationId = Uuid.random())

        assertSame(mine, turnOf(errors = listOf(appWide, mine, theirs)).visibleError)
        assertSame(appWide, turnOf(errors = listOf(mine, appWide)).visibleError)
        assertNull(turnOf(errors = listOf(theirs)).visibleError)
        // Without a usable conversation id the panel shows no error at all.
        assertNull(turnOf(errors = listOf(appWide, mine), conversationUuid = null).visibleError)
    }

    @Test
    fun `only a paused queue counts as paused`() {
        assertTrue(turnOf(queueState = MessageQueueState(paused = true)).queuePaused)
        assertFalse(turnOf(queueState = MessageQueueState(paused = false)).queuePaused)
        assertFalse(turnOf(queueState = null).queuePaused)
    }

    @Test
    fun `the working line and the writing flag pass through`() {
        val turn = turnOf(processingStatus = "Reading the page", generating = true)
        assertEquals("Reading the page", turn.processingStatus)
        assertTrue(turn.generating)
        assertEquals(chatId, turn.conversationUuid)
    }

    @Test
    fun `the answer card opens for any one sign of a turn and stays shut without one`() {
        assertFalse(turnOf().hasContent)
        assertTrue(turnOf(processingStatus = "Reading the page").hasContent)
        assertTrue(turnOf(generating = true).hasContent)
        assertTrue(turnOf(queueState = MessageQueueState(paused = true)).hasContent)
        assertTrue(turnOf(errors = listOf(ChatError(error = RuntimeException("timeout"), conversationId = chatId))).hasContent)
        assertTrue(turnOf(chat(MessageNode.of(UIMessage.assistant("Hello Sam")))).hasContent)
        assertTrue(turnOf(chat(MessageNode.of(reply(call("call-6"))))).hasContent)
        // A reply that is only blank so far opens nothing.
        assertFalse(turnOf(chat(MessageNode.of(UIMessage.assistant("  \n")))).hasContent)
    }
}
