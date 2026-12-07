package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.WakeReason
import me.rerere.rikkahub.room.wire
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Scenario S4 (R3.4): regenerating one member's answer in a room where everyone answers at once.
 * The new answer used to become a branch of that member's node, which put every LATER member's
 * answer of the same round away as the old version's continuation: the round shrank to one reply.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomRegenerateScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `regenerating one member's answer keeps the other members' answers`() {
        val rex = Assistant(name = "Rex")
        val juno = Assistant(name = "Juno")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex + juno) }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            reply("a2", usage = me.rerere.ai.core.TokenUsage(promptTokens = 1_000, completionTokens = 200, totalTokens = 1_200)),
        )

        val host = rig.settings.settingsFlow.value.assistants.first().id
        fun said(who: kotlin.uuid.Uuid, text: String) =
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), speakerId = who)
        val question = UIMessage.user("plan a trip")
        val a1 = said(host, "a1")
        val id = rig.newChat(listOf(question, a1, said(rex.id, "b1"), said(juno.id, "c1")))
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = listOf(rex.id, juno.id))
            }
            rig.service.persistLiveState(id)
        }

        rig.service.regenerateAtMessage(id, a1)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "a2" } }
        val live = rig.awaitIdle(id)

        assertEquals(listOf("plan a trip", "a2", "b1", "c1"), live.currentMessages.map { it.toText() })
        val node = live.messageNodes[1]
        assertEquals(listOf("a1", "a2"), node.messages.map { it.toText() })
        // R3.8: the regenerate's tokens reach today's room spend (it used to add nothing).
        assertEquals(1_200L, live.roomConfig.spentToday(java.time.LocalDate.now().toString()).tokens)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `regenerating a member he named keeps it named, so it answers in full`() {
        // B1: the wake used to be derived again, and in a host-invites room a named member came back
        // as a hand-off (capped at 400 tokens, folded, under the "1-3 sentences" hand-off cue).
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("b2"))

        val host = rig.settings.settingsFlow.value.assistants.first().id
        val question = UIMessage.user("@Rex how do I fix the build?")
        val a1 = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("a1")), speakerId = host)
        val b1 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("b1")),
            speakerId = rex.id,
            annotations = listOf(UIMessageAnnotation.RoomTurn(reason = WakeReason.MENTIONED.wire)),
        )
        val id = rig.newChat(listOf(question, a1, b1))
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomMode = RoomMode.HOST_INVITES, roomHostId = c.assistantId, participants = listOf(rex.id))
            }
            rig.service.persistLiveState(id)
        }

        rig.service.regenerateAtMessage(id, b1)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "b2" } }
        val live = rig.awaitIdle(id)

        val fresh = live.currentMessages.first { it.toText() == "b2" }
        assertEquals(rex.id, fresh.speakerId)
        assertEquals(
            listOf(WakeReason.MENTIONED.wire),
            fresh.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().map { it.reason },
        )
        val sent = rig.provider.requests.last().messages.joinToString("\n") { it.toText() }
        assertTrue(sent, sent.contains("is talking to you. Reply the way you would if it were just the two of you."))
        assertFalse(sent, sent.contains("in their last message"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a regenerated member that stays quiet shows as passing, its emoji on his message, never as a tool card`() {
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.toolCall(
                "p1",
                me.rerere.rikkahub.room.ROOM_PASS_TOOL,
                """{"react":"👍"}""",
                usage = me.rerere.ai.core.TokenUsage(promptTokens = 400, completionTokens = 10, totalTokens = 410),
            ),
        )

        val host = rig.settings.settingsFlow.value.assistants.first().id
        val question = UIMessage.user("@Rex is the Memmo good?")
        val a1 = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("a1")), speakerId = host)
        val b1 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("Yes, quiet rooms.")),
            speakerId = rex.id,
            annotations = listOf(UIMessageAnnotation.RoomTurn(reason = WakeReason.MENTIONED.wire)),
        )
        val id = rig.newChat(listOf(question, a1, b1))
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = listOf(rex.id))
            }
            rig.service.persistLiveState(id)
        }

        rig.service.regenerateAtMessage(id, b1)
        val live = rig.awaitState(id, timeoutMs = 10_000) { c ->
            c.messageNodes.getOrNull(2)?.messages?.size == 2 && me.rerere.rikkahub.room.RoomPass.isMarker(c.messageNodes[2].currentMessage)
        }
        rig.awaitIdle(id)

        val fresh = live.messageNodes[2].currentMessage
        assertEquals(rex.id, fresh.speakerId)
        assertTrue("no card for the call", fresh.parts.isEmpty())
        assertEquals("its cost is kept", 410, fresh.usage?.totalTokens)
        val asked = live.currentMessages.first()
        val reactions = asked.annotations.filterIsInstance<UIMessageAnnotation.Reactions>().flatMap { it.items }
        assertEquals(listOf("👍"), reactions.filter { it.from == rex.id.toString() }.map { it.emoji })
        assertEquals("one request: the call ended its turn", 1, rig.provider.requests.count { it.streamed })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `regenerating at the owner's message re-answers with every member`() {
        // R3.4: it re-answered with the first member who had spoken, so the round shrank to one.
        val rex = Assistant(name = "Rex")
        val juno = Assistant(name = "Juno")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex + juno) }.also { rig = it }
        // The host answers again, then (a chat room, N4: no read call) both others take their own turns.
        rig.provider.script(
            MODEL_ID,
            reply("again 1"),
            reply("again 2"),
            reply("again 3"),
        )

        val host = rig.settings.settingsFlow.value.assistants.first().id
        fun said(who: kotlin.uuid.Uuid, text: String) =
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), speakerId = who)
        val question = UIMessage.user("plan a trip")
        val id = rig.newChat(listOf(question, said(host, "a1"), said(rex.id, "b1"), said(juno.id, "c1")))
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = listOf(rex.id, juno.id))
            }
            rig.service.persistLiveState(id)
        }

        rig.service.regenerateAtMessage(id, question)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.count { it.toText().startsWith("again") } == 3 }
        val live = rig.awaitIdle(id)

        val shown = live.currentMessages.map { "${it.role}/${it.speakerId}/${it.toText().take(40)}" }.toString()
        assertEquals(shown, 4, live.currentMessages.size)
        assertEquals(shown, "plan a trip", live.currentMessages.first().toText())
        val answers = live.currentMessages.drop(1)
        assertEquals(shown, setOf(host, rex.id, juno.id), answers.mapNotNull { it.speakerId }.toSet())
        assertTrue(shown, answers.all { it.toText().startsWith("again") })
        // The earlier round stays with the first version of the owner's message.
        val asked = live.messageNodes.first()
        assertEquals(2, asked.messages.size)
        val earlier = asked.branches[asked.messages.first().id].orEmpty().map { it.currentMessage.toText() }
        assertEquals(listOf("a1", "b1", "c1"), earlier)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
