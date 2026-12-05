package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.async
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.FakeTelegramTurnOutput
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B6 in the real engine: a room answering the owner's Telegram message reaches Telegram as a
 * group. The host's answer goes out under its name the moment it is done (while a colleague is
 * still writing), each colleague's reply follows as its own message, and the members' emoji on the
 * host's answer become a Telegram reaction on it, or one short line when Telegram can't take it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramRoomScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
    private val juno = Assistant(name = "Juno", roomRole = "budget")

    private fun rig(vararg members: Assistant) = ChatEngineRig { s ->
        s.copy(
            assistants = listOf(s.assistants.first().copy(name = "Axon")) + s.assistants.drop(1) + members,
            fastModelId = s.chatModelId,
        )
    }.also { rig = it }

    private fun room(rig: ChatEngineRig, vararg members: Assistant): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                // A work room: the read after the host decides the reactions (a chat room has none, N4).
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = members.map { it.id },
                    roomConfig = c.roomConfig.copy(kind = me.rerere.rikkahub.room.RoomKind.WORK),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    /** What the service does for one Telegram message: the turn, then its final posts. */
    private fun telegramTurn(rig: ChatEngineRig, id: Uuid, out: FakeTelegramTurnOutput, text: String) = rig.scope.async {
        val bridge = TelegramTurnBridge(rig.service, rig.settings, rig.scope, out)
        val ticket = rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text(text)))
        val baseline = {
            ticket.userMessageId?.let { userId -> rig.service.getConversationFlow(id).value.currentMessages.indexOfFirst { it.id == userId } }
                ?.takeIf { it >= 0 } ?: 0
        }
        bridge.awaitTurn(id, ticket, PLACEHOLDER, baseline)
        bridge.finish(id, PLACEHOLDER, baseline, generationError = null)
    }

    @Test
    fun `each agent's reply is its own message, the host's as soon as it is done, and Rex's thumbs-up is a reaction on it`() {
        val rig = rig(rex, juno)
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            // The one call after the host: Rex reacts, Juno has a line.
            reply("""[{"member": "Rex", "react": "👍"}, {"member": "Juno", "add": "It books out by May"}]"""),
            reply("It books out by May, so book this week.", pauseAfterChunk = 1),
            reply("{}"),
            reply("{}"),
            reply("{}"),
            reply("{}"),
        )
        val id = room(rig, rex, juno)
        val out = FakeTelegramTurnOutput()

        val turn = telegramTurn(rig, id, out, "Where should we stay in Lisbon?")
        // Juno is still writing: the host's answer is already in Telegram, under its name.
        rig.awaitGate(rig.provider.gate(MODEL_ID, 3), timeoutMs = 10_000)
        rig.awaitState(id, timeoutMs = 5_000) { out.finals().isNotEmpty() }
        assertEquals(listOf("edit-html $PLACEHOLDER: **Axon**\nTry the Memmo Alfama."), out.finals())

        rig.provider.gate(MODEL_ID, 3).release()
        rig.drive(timeoutMs = 15_000) { turn.await() }

        assertEquals(
            listOf(
                "edit-html $PLACEHOLDER: **Axon**\nTry the Memmo Alfama.",
                "post: **Juno**\nIt books out by May, so book this week.",
                "react $PLACEHOLDER 👍",
            ),
            out.finals(),
        )
        assertTrue("Rex only reacted: no message of its own", out.events.none { "**Rex**" in it })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `an emoji Telegram does not offer as a reaction arrives as one short line after the round`() {
        val rig = rig(rex)
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            reply("""[{"member": "Rex", "react": "😂"}]"""),
            reply("{}"),
            reply("{}"),
            reply("{}"),
        )
        val id = room(rig, rex)
        val out = FakeTelegramTurnOutput()

        val turn = telegramTurn(rig, id, out, "Where should we stay in Lisbon?")
        rig.drive(timeoutMs = 15_000) { turn.await() }

        assertEquals(listOf("edit-html $PLACEHOLDER: **Axon**\nTry the Memmo Alfama.", "send: Rex 😂"), out.finals())
    }

    @Test
    fun `a reaction Telegram refuses falls back to the short line`() {
        val rig = rig(rex)
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            reply("""[{"member": "Rex", "react": "👍"}]"""),
            reply("{}"),
            reply("{}"),
            reply("{}"),
        )
        val id = room(rig, rex)
        val out = FakeTelegramTurnOutput(reactionsWork = false)

        val turn = telegramTurn(rig, id, out, "Where should we stay in Lisbon?")
        rig.drive(timeoutMs = 15_000) { turn.await() }

        assertEquals(
            listOf("edit-html $PLACEHOLDER: **Axon**\nTry the Memmo Alfama.", "react $PLACEHOLDER 👍", "send: Rex 👍"),
            out.finals(),
        )
    }

    private companion object {
        const val PLACEHOLDER = 7L
    }
}
