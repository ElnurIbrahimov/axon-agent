package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.ROOM_PASS_TOOL
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * Staying quiet in the real engine: a member that calls room_pass leaves no bubble and makes no
 * second request, and is on record as passing; its emoji lands as a reaction on the answer it read;
 * and a reply that only starts like the old PASS word is a message.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomPassScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val leonie = Assistant(name = "Leonie")

    /** A chat room of two: the host leads, Leonie takes her own turn after it. */
    private fun room(rig: ChatEngineRig): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = listOf(leonie.id))
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun spares(n: Int = 12) = Array(n) { reply("[]") }

    private fun turnsOf(rig: ChatEngineRig, name: String) =
        rig.provider.requests.filter { r -> r.streamed && r.messages.any { it.toText().contains("Stay in character as $name.") } }

    private fun UIMessage.reactions() = annotations.filterIsInstance<UIMessageAnnotation.Reactions>().flatMap { it.items }

    private fun UIMessage.callsPass() = parts.any { it is UIMessagePart.Tool && it.toolName == ROOM_PASS_TOOL }

    private fun round(rig: ChatEngineRig, id: Uuid, text: String, hostAnswer: String) {
        rig.send(id, text)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == hostAnswer } }
        rig.awaitIdle(id, timeoutMs = 10_000)
    }

    @Test
    fun `a member that calls room_pass leaves no bubble, makes one request and is on record as passing`() {
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Hey! Long time."), toolCall("p1", ROOM_PASS_TOOL, "{}"), *spares())
        val id = room(rig)

        round(rig, id, "anyone around tonight?", "Hey! Long time.")

        val hers = turnsOf(rig, "Leonie")
        assertEquals("her turn ended at the call: no second request", 1, hers.size)
        assertTrue(hers.single().toolNames.toString(), ROOM_PASS_TOOL in hers.single().toolNames)
        val live = rig.awaitState(id, timeoutMs = 5_000) { c ->
            c.currentMessages.any { message ->
                message.role == MessageRole.USER &&
                    message.reactions().any { it.from == leonie.id.toString() && it.kind == RoomPass.REACTION_KIND }
            }
        }
        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals(listOf("Hey! Long time."), answers.map { it.toText() })
        assertTrue("no bubble of hers, none carrying the call", live.currentMessages.none { it.speakerId == leonie.id || it.callsPass() })
        assertTrue("nor saved", rig.persisted(id)!!.currentMessages.none { it.speakerId == leonie.id || it.callsPass() })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `room_pass with an emoji is her reaction on the answer she read, not a message`() {
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Try the Memmo Alfama."), toolCall("p1", ROOM_PASS_TOOL, """{"react":"👍"}"""), *spares())
        val id = room(rig)

        round(rig, id, "where should we stay in Lisbon?", "Try the Memmo Alfama.")

        val live = rig.awaitState(id, timeoutMs = 5_000) { c ->
            c.currentMessages.any { m -> m.toText() == "Try the Memmo Alfama." && m.reactions().any { it.from == leonie.id.toString() } }
        }
        val answer = live.currentMessages.single { it.toText() == "Try the Memmo Alfama." }
        assertEquals(listOf("👍" to "react"), answer.reactions().filter { it.from == leonie.id.toString() }.map { it.emoji to it.kind })
        assertTrue(live.currentMessages.none { it.speakerId == leonie.id || it.callsPass() })
        assertEquals("one request: the call ended her turn", 1, turnsOf(rig, "Leonie").size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a reply that only starts like the old word is her message`() {
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        val hers = "Pass - I'd rather not say where I was last night."
        rig.provider.script(MODEL_ID, reply("Hey! Long time."), reply(hers), *spares())
        val id = room(rig)

        rig.send(id, "anyone around tonight?")
        val live = rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == hers } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(leonie.id, live.currentMessages.single { it.toText() == hers }.speakerId)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
