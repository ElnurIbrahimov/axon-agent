package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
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
import kotlin.uuid.Uuid

/**
 * The room's router in the real engine: one quick call reads whom an unaddressed message is for,
 * on the room's quick model and booked to the room's spend; an @name needs no call; and when the
 * call decides nothing, everyone may answer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomRouterScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val leonie = Assistant(name = "Leonie")
    private val vera = Assistant(name = "Vera")

    private fun room(rig: ChatEngineRig): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = listOf(leonie.id, vera.id))
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun spares(n: Int = 12) = Array(n) { reply("[]") }

    private fun turnsOf(rig: ChatEngineRig, name: String) =
        rig.provider.requests.filter { r -> r.streamed && r.messages.any { it.toText().contains("Stay in character as $name.") } }

    @Test
    fun `the member the router reads answers first, the others may stay quiet, and the call counts in the room's spend`() {
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie + vera) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Loud. I lost my voice."), reply("PASS"), reply("PASS"), *spares())
        rig.provider.route("""{"to": ["Leonie"], "everyone": false, "greeting": false}""")
        rig.provider.routeUsage = TokenUsage(promptTokens = 300, completionTokens = 20)
        val id = room(rig)

        rig.send(id, "how was the concert?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Loud. I lost my voice." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals(answers.map { "${it.speakerId}: ${it.toText()}" }.toString(), listOf(leonie.id), answers.map { it.speakerId })
        val streamed = rig.provider.requests.filter { it.streamed }
        assertTrue("Leonie was asked first", streamed.first().messages.any { it.toText().contains("Stay in character as Leonie.") })
        assertEquals("Vera had her own turn, after Leonie's answer", 1, turnsOf(rig, "Vera").size)
        assertTrue("she read it", turnsOf(rig, "Vera").single().messages.any { it.toText().contains("Loud. I lost my voice.") })
        assertEquals("one router call", 1, rig.provider.routerPrompts.size)
        assertTrue(rig.provider.routerPrompts.single().contains("how was the concert?"))
        // Its 320 tokens are the room's (the scripted replies report none).
        rig.awaitState(id, timeoutMs = 5_000) { c -> c.roomConfig.spend.tokens == 320L }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `an @name needs no router, and only that member answers`() {
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie + vera) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("The blue one."), *spares())
        val id = room(rig)

        rig.send(id, "@Vera which one?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "The blue one." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertTrue("no router call", rig.provider.routerPrompts.isEmpty())
        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals(listOf(vera.id), answers.map { it.speakerId })
        assertTrue("the others stayed out", turnsOf(rig, "Leonie").isEmpty())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a router answer it cannot read lets everyone answer, and each may stay quiet`() {
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie + vera) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Hey! Long time."), reply("PASS"), reply("PASS"), *spares())
        rig.provider.route("Not sure, maybe Leonie?")
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig)

        rig.send(id, "anyone around tonight?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Hey! Long time." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(1, rig.provider.routerPrompts.size)
        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals("the host answered, the others chose to stay quiet", listOf(host), answers.map { it.speakerId })
        assertEquals("Leonie had her own turn", 1, turnsOf(rig, "Leonie").size)
        assertEquals("Vera had her own turn", 1, turnsOf(rig, "Vera").size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
