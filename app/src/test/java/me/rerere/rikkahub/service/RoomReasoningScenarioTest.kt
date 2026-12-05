package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.think
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The "+" sheet's Thinking in a room: a level set for the room reaches each member's turn. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomReasoningScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `a member thinks at its own level until the room sets one`() {
        val rex = Assistant(name = "Rex", reasoningLevel = ReasoningLevel.LOW)
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("b2"), reply("b3"))

        val host = rig.settings.settingsFlow.value.assistants.first().id
        fun said(who: kotlin.uuid.Uuid, text: String) =
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), speakerId = who)
        val b1 = said(rex.id, "b1")
        val id = rig.newChat(listOf(UIMessage.user("plan a trip"), said(host, "a1"), b1))
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = listOf(rex.id))
            }
            rig.service.persistLiveState(id)
        }

        // Each agent's own: Rex's.
        rig.service.regenerateAtMessage(id, b1)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "b2" } }
        val first = rig.awaitIdle(id)
        assertEquals(ReasoningLevel.LOW, rig.provider.requests.last { it.streamed }.reasoningLevel)

        // The room picks High for everyone.
        rig.drive {
            rig.service.updateConversationState(id) { c -> c.copy(roomConfig = c.roomConfig.copy(reasoning = ReasoningLevel.HIGH.name)) }
            rig.service.persistLiveState(id)
        }
        rig.service.regenerateAtMessage(id, first.currentMessages.first { it.toText() == "b2" })
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "b3" } }
        rig.awaitIdle(id)

        assertEquals(ReasoningLevel.HIGH, rig.provider.requests.last { it.streamed }.reasoningLevel)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `his follow-up while the host only thinks leaves no thinking-only bubble`() {
        val leonie = Assistant(name = "Leonie")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        val next = "Ah, Norwegian Wood? I loved that one."
        // The host thinks (on screen, live) and has written no word when he writes again.
        rig.provider.script(MODEL_ID, think("Which book was it again", "Which one did you go with?", pauseAfterChunk = 2), *Array(14) { reply(next) })
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(leonie.id),
                    roomConfig = c.roomConfig.copy(purpose = "Late chat"),
                )
            }
            rig.service.persistLiveState(id)
        }
        fun thinkingOnly(m: UIMessage) =
            m.role == MessageRole.ASSISTANT && m.parts.any { it is UIMessagePart.Reasoning } && m.toText().isBlank()

        rig.send(id, "I finally finished the book.")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        rig.awaitState(id, timeoutMs = 5_000) { c -> c.currentMessages.any { it.speakerId == host && thinkingOnly(it) } }
        rig.send(id, "The Murakami one")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == next } }
        val live = rig.awaitIdle(id, timeoutMs = 15_000)

        assertTrue("the host was dropped", rig.provider.cancelled.contains("$MODEL_ID#1"))
        assertTrue(live.currentMessages.map { it.speakerId to it.parts }.toString(), live.currentMessages.none(::thinkingOnly))
        rig.awaitState(id, timeoutMs = 5_000) { rig.persisted(id)?.currentMessages?.none(::thinkingOnly) == true }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
