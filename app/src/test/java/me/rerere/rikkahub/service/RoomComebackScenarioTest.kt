package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.ui.components.room.RoomThread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * B3 in the real engine: a chime-in that pushes back on the host gets the host's one comeback, by
 * name; a second push back gets none; and his cutting in drops a comeback not yet started. Rex and
 * Juno each think on their own model, so the test decides who finishes first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomComebackScenarioTest {

    private var rig: ChatEngineRig? = null

    /** How a comeback is recorded on its message (`WakeReason.COMEBACK.wire`). */
    private val comebackWire = "comeback"

    @After
    fun tearDown() {
        rig?.close()
    }

    private val rexModel = Model(modelId = "rig-rex", displayName = "Rex model")
    private val junoModel = Model(modelId = "rig-juno", displayName = "Juno model")
    private val rex = Assistant(name = "Rex", roomRole = "travel and bookings", chatModelId = rexModel.id)
    private val juno = Assistant(name = "Juno", roomRole = "budget", chatModelId = junoModel.id)

    private fun newRig(): ChatEngineRig = ChatEngineRig { s ->
        s.copy(
            providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + rexModel + junoModel) },
            assistants = s.assistants + rex + juno,
            fastModelId = s.chatModelId,
        )
    }.also { rig = it }

    private fun room(rig: ChatEngineRig): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                // A work room: the lead-first read, its lines and the comeback are its machinery.
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = listOf(rex.id, juno.id),
                    roomConfig = c.roomConfig.copy(kind = me.rerere.rikkahub.room.RoomKind.WORK),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun asked(rig: ChatEngineRig, name: String) =
        rig.provider.requests.count { request -> request.messages.any { it.toText().contains("Answer as $name,") } }

    private fun comebacks(rig: ChatEngineRig, to: String) =
        rig.provider.requests.count { request -> request.messages.any { it.toText().contains("$to pushed back on your answer") } }

    private val pushBacks = """[{"member": "Rex", "push_back": "The Alfama is loud at night"}, {"member": "Juno", "push_back": "It doubles its prices in June"}]"""
    private val rexSays = "The Alfama is loud at night, so I'd stay in Chiado."
    private val junoSays = "The Memmo doubles its prices in June; Baixa is cheaper then."

    @Test
    fun `a push back gets the host's one comeback by name, and a second push back gets none`() {
        val rig = newRig()
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            reply(pushBacks),
            reply("Fair point, Rex — but the Memmo has double glazing."),
            *Array(6) { reply("{}") },
        )
        rig.provider.script(rexModel.modelId, reply(rexSays), *Array(3) { reply("{}") })
        // Juno waits until Rex is on screen, so Rex's push back is the first one shown.
        rig.provider.script(junoModel.modelId, reply(junoSays, pauseAfterChunk = 0), *Array(3) { reply("{}") })
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig)

        rig.send(id, "Where should we stay in Lisbon?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == rexSays } }
        rig.awaitGate(rig.provider.gate(junoModel.modelId, 1), timeoutMs = 10_000)
        rig.provider.gate(junoModel.modelId, 1).release()
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText().startsWith("Fair point, Rex") } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals(answers.map { "${it.speakerId}: ${it.toText()}" }.toString(), listOf(host, rex.id, juno.id, host), answers.map { it.speakerId })
        val comeback = answers.last()
        val turn = comeback.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single()
        assertEquals(comebackWire, turn.reason)
        assertEquals("addressed to Rex", rex.id.toString(), turn.addressedBy)
        assertEquals("shown as answering Rex", rex.id, RoomThread.asker(comeback))

        // Both push backs got their real call; the host answered one of them, once, on its own model.
        assertEquals(1, asked(rig, "Rex"))
        assertEquals(1, asked(rig, "Juno"))
        assertTrue(rig.provider.requests.any { r -> r.modelId == rexModel.modelId && r.messages.any { it.toText().contains("You have one thing to add: \"The Alfama is loud at night\"") } })
        assertEquals("one comeback, to Rex", 1, comebacks(rig, "Rex"))
        assertEquals("the second push back gets none", 0, comebacks(rig, "Juno"))
        val request = rig.provider.requests.single { r -> r.messages.any { it.toText().contains("Rex pushed back on your answer") } }
        assertEquals(MODEL_ID, request.modelId)
        assertTrue("the host read Rex's push back", request.messages.any { it.toText().contains(rexSays) })
        assertTrue(request.messages.any { it.toText().contains("\"Fair point, Rex — but…\"") })
        assertEquals("no reply to the comeback", 1, answers.count { it.speakerId == rex.id })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `cutting in drops a comeback that has not started`() {
        val rig = newRig()
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            reply(pushBacks),
            // The correction's round: the host, then its read (nobody adds), then the after-work.
            *Array(8) { reply("Porto, then: the Infante Sagres.") },
        )
        rig.provider.script(rexModel.modelId, reply(rexSays), *Array(3) { reply("{}") })
        // Juno is still writing (held, nothing on screen) when he cuts in: the comeback waits on her.
        rig.provider.script(junoModel.modelId, reply(junoSays, pauseAfterChunk = 0), *Array(3) { reply("{}") })
        val id = room(rig)

        rig.send(id, "Where should we stay in Lisbon?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == rexSays } }
        rig.awaitGate(rig.provider.gate(junoModel.modelId, 1), timeoutMs = 10_000)
        rig.send(id, "Actually, Porto.")
        // N2 (B14): her held reply is not killed by his message; she finishes it.
        rig.drive { kotlinx.coroutines.delay(300) }
        rig.provider.gate(junoModel.modelId, 1).release()
        rig.awaitState(id, timeoutMs = 10_000) {
            rig.provider.requests.any { request -> request.streamed && request.modelId == MODEL_ID && request.messages.any { it.toText().contains("Actually, Porto.") } }
        }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertFalse("Juno, held and writing, was not cut off", rig.provider.cancelled.contains("${junoModel.modelId}#1"))
        assertTrue("Juno's held reply shows", live.currentMessages.any { it.toText() == junoSays })
        assertEquals("no comeback after the cut-in", 0, comebacks(rig, "Rex") + comebacks(rig, "Juno"))
        assertFalse(
            live.currentMessages.any { m -> m.annotations.any { it is UIMessageAnnotation.RoomTurn && it.reason == comebackWire } },
        )
        assertTrue("Rex's push back stays", live.currentMessages.any { it.toText() == rexSays })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
