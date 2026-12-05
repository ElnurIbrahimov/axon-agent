package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rooms (C1): an unaddressed message in a room of three wakes only the members the quick pick
 * names; the others sit this one out and the owner can let them in. Every voiced member used to
 * answer, each a full model call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomPickScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `an unaddressed message wakes only the members the pick names`() {
        val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
        val juno = Assistant(name = "Juno", roomRole = "budget")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex + juno, fastModelId = s.chatModelId) }
            .also { rig = it }
        // The pick (a background call on the fast model) comes first, then Rex's answer.
        rig.provider.script(MODEL_ID, reply("""{"answer": ["Rex"]}"""), reply("Try the Memmo Alfama."))
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                // Everyone at once (lead first off): the pick alone decides who answers. A work
                // room: a chat room this small has no pick (N4).
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(rex.id, juno.id),
                    roomConfig = c.roomConfig.copy(leadFirst = false, kind = me.rerere.rikkahub.room.RoomKind.WORK),
                )
            }
            rig.service.persistLiveState(id)
        }

        rig.send(id, "Which hotel near the old town?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Try the Memmo Alfama." } }
        val live = rig.awaitIdle(id)

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT }
        assertEquals(answers.map { "${it.speakerId}: ${it.toText()}" }.toString(), listOf(rex.id), answers.map { it.speakerId })
        assertEquals(setOf(host, juno.id), rig.service.roomPresenceFlow(id).value.skippedMembers.toSet())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `lead first with a host who speaks only when named - the first member who speaks unasked leads at once`() {
        val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
        val juno = Assistant(name = "Juno", roomRole = "budget")
        val ana = Assistant(name = "Ana", roomRole = "food")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex + juno + ana, fastModelId = s.chatModelId) }
            .also { rig = it }
        // No pick before anyone: Rex leads at once, then the one fast call reads his answer
        // (Juno has a line, Ana nothing), then Juno says it. The spare replies absorb the
        // round's after-work (where the room stands).
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            reply("""[{"member": "Juno", "add": "It books out by May"}]"""),
            reply("It books out by May, so book this week."),
            reply("{}"),
            reply("{}"),
            reply("{}"),
        )
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(rex.id, juno.id, ana.id),
                    // A work room: the read after the lead is its machinery (a chat room has none, N4).
                    roomConfig = c.roomConfig.copy(
                        voices = mapOf(c.assistantId.toString() to me.rerere.rikkahub.room.RoomVoice.NAMED_ONLY),
                        kind = me.rerere.rikkahub.room.RoomKind.WORK,
                    ),
                )
            }
            rig.service.persistLiveState(id)
        }

        rig.send(id, "Where should we stay in Lisbon?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "It books out by May, so book this week." } }
        val live = rig.awaitIdle(id)

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT }
        assertEquals(answers.map { "${it.speakerId}: ${it.toText()}" }.toString(), listOf(rex.id, juno.id), answers.map { it.speakerId })
        assertTrue("Rex led without waiting for a pick", rig.provider.requests[0].streamed)
        assertTrue(
            "Juno read Rex's answer before writing hers",
            rig.provider.requests[2].messages.any { it.toText().contains("Try the Memmo Alfama.") },
        )
        assertEquals(setOf(ana.id), rig.service.roomPresenceFlow(id).value.skippedMembers.toSet())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
