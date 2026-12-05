package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Scenario S5 (R3.6), the ChatService half: a message sent while another turn runs (an app round
 * in a room Telegram is bound to) gets a ticket for ITS turn. Telegram used to wait for "any
 * job" and count rows, so it relayed the running turn's reply as the answer to its message.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatTurnTicketScenarioTest {

    private lateinit var rig: ChatEngineRig

    @Before
    fun setUp() {
        rig = ChatEngineRig()
    }

    @After
    fun tearDown() = rig.close()

    @Test
    fun `a ticket follows its own turn, not the one already running`() {
        rig.provider.script(MODEL_ID, reply("from the app", pauseAfterChunk = 1), reply("from tg"))
        val id = rig.newChat()
        rig.send(id, "app question")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))

        val ticket = rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("tg question")))
        assertFalse("queued behind the running turn", ticket.started.isCompleted)

        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitIdle(id)
        rig.awaitState(id) { ticket.finished.isCompleted }

        val messages = rig.service.getConversationFlow(id).value.currentMessages
        val start = messages.indexOfFirst { it.id == ticket.userMessageId }
        assertTrue(start >= 0)
        assertEquals("tg question", messages[start].toText())
        val answer = messages.drop(start).filter { it.role == MessageRole.ASSISTANT }.joinToString { it.toText() }
        assertEquals("from tg", answer)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a ticket for a message that never runs still ends`() {
        val id = rig.newChat()
        val ticket = rig.service.sendMessageForTurn(id, emptyList())
        assertTrue(ticket.started.isCompleted && ticket.finished.isCompleted)
    }
}
