package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.async
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.FakeTelegramTurnOutput
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * Scenario S5 (R3.6), the Telegram half: a Telegram message that arrives while another turn
 * runs in the same chat (an app round in a room the bot is bound to) is answered with ITS
 * reply. The bot used to wait for "any job" and count rows, and posted the running turn's
 * reply as its answer. Drives TelegramTurnBridge over the real engine with a fake chat.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramTurnBridgeScenarioTest {

    private lateinit var rig: ChatEngineRig

    @Before
    fun setUp() {
        rig = ChatEngineRig()
    }

    @After
    fun tearDown() = rig.close()

    /** The service's own rule: the turn starts at its user message once that is in the chat. */
    private fun baselineFor(id: Uuid, ticket: TurnTicket, before: Int): () -> Int = {
        val at = ticket.userMessageId?.let { userId ->
            rig.service.getConversationFlow(id).value.currentMessages.indexOfFirst { it.id == userId }
        } ?: -1
        if (at >= 0) at else before
    }

    @Test
    fun `a Telegram turn posts its own reply, not the turn running before it`() {
        rig.provider.script(MODEL_ID, reply("from the app", pauseAfterChunk = 1), reply("from tg"))
        val id = rig.newChat()
        rig.send(id, "app question")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))

        val out = FakeTelegramTurnOutput()
        val bridge = TelegramTurnBridge(rig.service, rig.settings, rig.scope, out)
        val before = rig.persisted(id)?.currentMessages?.size ?: 0
        val ticket = rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("tg question")))
        val baseline = baselineFor(id, ticket, before)
        val turn = rig.scope.async {
            bridge.awaitTurn(id, ticket, PLACEHOLDER, baseline)
            bridge.finish(id, PLACEHOLDER, baseline, generationError = null)
        }

        rig.provider.gate(MODEL_ID, 1).release()
        rig.drive { turn.await() }

        assertEquals(listOf("edit-html $PLACEHOLDER: from tg"), out.finals())
        assertTrue(out.events.toString(), out.events.none { "from the app" in it })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a message sent in the app while the bot answers is not posted as the bot's answer`() {
        rig.provider.script(MODEL_ID, reply("from tg", pauseAfterChunk = 1), reply("from the app", pauseAfterChunk = 1))
        val id = rig.newChat()

        val out = FakeTelegramTurnOutput()
        val bridge = TelegramTurnBridge(rig.service, rig.settings, rig.scope, out)
        val ticket = rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("tg question")))
        val baseline = baselineFor(id, ticket, 0)
        val turn = rig.scope.async { bridge.awaitTurn(id, ticket, PLACEHOLDER, baseline) }
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.send(id, "app question")

        rig.provider.gate(MODEL_ID, 1).release()
        rig.drive { turn.await() }
        // The app's message runs next and is mid-reply when the bot posts its answer.
        rig.awaitGate(rig.provider.gate(MODEL_ID, 2))
        rig.drive { bridge.finish(id, PLACEHOLDER, baseline, generationError = null) }

        assertEquals(listOf("edit-html $PLACEHOLDER: from tg"), out.finals())
        rig.provider.gate(MODEL_ID, 2).release()
        rig.awaitIdle(id)
    }

    @Test
    fun `a turn with no reply says so instead of posting nothing`() {
        rig.provider.script(MODEL_ID, reply(""))
        val id = rig.newChat()

        val out = FakeTelegramTurnOutput()
        val bridge = TelegramTurnBridge(rig.service, rig.settings, rig.scope, out)
        val ticket = rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("hi")))
        val baseline = baselineFor(id, ticket, 0)
        rig.drive {
            bridge.awaitTurn(id, ticket, PLACEHOLDER, baseline)
            bridge.finish(id, PLACEHOLDER, baseline, generationError = null)
        }

        val last = out.events.last()
        assertTrue(last, last.startsWith("edit $PLACEHOLDER: (model called tools but didn't reply"))
    }

    private companion object {
        const val PLACEHOLDER = 7L
    }
}
