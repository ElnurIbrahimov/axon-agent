package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.delay
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomMode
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
import kotlin.uuid.Uuid

/** N2 in the real engine: the rules that left a message unanswered or a reply lost. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomSilencersScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun room(
        rig: ChatEngineRig,
        vararg members: Assistant,
        history: List<UIMessage> = emptyList(),
        kind: me.rerere.rikkahub.room.RoomKind? = null,
    ): Uuid {
        val id = rig.newChat(history)
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = members.map { it.id },
                    roomConfig = c.roomConfig.copy(kind = kind),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun spares(n: Int = 10) = Array(n) { reply("[]") }

    @Test
    fun `over the daily cap a host that answers PASS answers again, and he gets a reply`() {
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("PASS"), reply("Hey! Still up, yes."), *spares())
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, rex)
        val today = java.time.LocalDate.now().toString()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomConfig = c.roomConfig.copy(spend = me.rerere.rikkahub.room.RoomSpend(day = today, usd = 5.0)))
            }
        }

        rig.send(id, "hey, you still up?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Hey! Still up, yes." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals(answers.map { it.toText() }.toString(), listOf(host), answers.map { it.speakerId })
        assertFalse(answers.any { it.toText() == "PASS" })
        val turns = rig.provider.requests.filter { it.streamed }
        assertFalse("the lone host is never offered PASS", turns[0].messages.any { it.toText().contains("leave it to them") })
        assertTrue(turns[0].messages.any { it.toText().contains("Nobody else is answering this message, so reply yourself; don't call room_pass.") })
        assertTrue("its second try is told nobody else will answer", turns[1].messages.any { it.toText().contains("nobody else will answer") })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a wave back to his greeting lands on his message, not on the host's answer`() {
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            reply("Hey you!"),
            me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.toolCall("p1", me.rerere.rikkahub.room.ROOM_PASS_TOOL, """{"react":"👋"}"""),
            *spares(),
        )
        val id = room(rig, rex)
        // The room's router reads a hello to the group: Rex's own turn answers his message.
        rig.provider.route("""{"to": [], "everyone": false, "greeting": true}""")

        rig.send(id, "hey")
        rig.awaitState(id, timeoutMs = 10_000) { c ->
            c.currentMessages.any { m -> m.role == MessageRole.USER && m.annotations.filterIsInstance<UIMessageAnnotation.Reactions>().isNotEmpty() }
        }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        fun reactionsOn(message: UIMessage) = message.annotations.filterIsInstance<UIMessageAnnotation.Reactions>().flatMap { it.items }
        val mine = live.currentMessages.first { it.role == MessageRole.USER }
        assertTrue(reactionsOn(mine).toString(), reactionsOn(mine).any { it.emoji == "👋" && it.from == rex.id.toString() })
        assertTrue(reactionsOn(live.currentMessages.first { it.toText() == "Hey you!" }).isEmpty())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `his follow-up while a member's reply is on screen does not kill it`() {
        val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex, fastModelId = s.chatModelId) }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            // Rex takes his turn after the host, writes half of his reply on screen, then waits.
            reply("It books out by May, so book this week.", pauseAfterChunk = 1),
            *spares(),
        )
        // A work room: his follow-up waits in the queue and cuts in on the round.
        val id = room(rig, rex, kind = me.rerere.rikkahub.room.RoomKind.WORK)

        rig.send(id, "Where should we stay in Lisbon?")
        val held = rig.provider.gate(MODEL_ID, 2)
        rig.awaitGate(held, timeoutMs = 10_000)
        rig.awaitState(id, timeoutMs = 5_000) { c -> c.currentMessages.any { it.speakerId == rex.id && it.toText().startsWith("It books out") } }
        rig.send(id, "Thanks! And in Porto?")
        rig.drive { delay(300) }
        held.release()
        val live = rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "It books out by May, so book this week." } }

        assertFalse("Rex was not cut off", rig.provider.cancelled.contains("$MODEL_ID#2"))
        assertTrue(live.currentMessages.any { it.toText() == "It books out by May, so book this week." && it.speakerId == rex.id })
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `his quick burst is answered as one message`() {
        val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            // "@everyone" wakes both, in turn; the host has shown no word when his next message lands.
            reply("Hi!", pauseAfterChunk = 0),
            *spares(12),
        )
        // A work room: his follow-up waits in the queue and cuts in on the round.
        val id = room(rig, rex, kind = me.rerere.rikkahub.room.RoomKind.WORK)

        rig.send(id, "@everyone")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        rig.send(id, "where should we eat tonight?")
        rig.awaitState(id, timeoutMs = 10_000) { _ ->
            rig.provider.requests.count { r -> r.streamed && r.messages.any { it.toText().contains("where should we eat tonight?") } } >= 2
        }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val second = rig.provider.requests.filter { r -> r.streamed && r.messages.any { it.toText().contains("where should we eat tonight?") } }
        assertTrue(
            "both were asked as @everyone: ${second.size}",
            second.size >= 2 && second.all { r -> r.messages.any { it.toText().contains("asked everyone (@everyone). Give your own answer") } },
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a swipe-reply quotes the message he replied to, not her latest`() {
        val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        val old = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Let's do the lake on Sunday.")), speakerId = rex.id)
        val latest = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("Night all.")), speakerId = rex.id)
        rig.provider.script(MODEL_ID, reply("Lake Göygöl."), *spares())
        val id = room(rig, rex, history = listOf(UIMessage.user("plans?"), old, UIMessage.user("ok"), latest))

        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("which lake?")), replyTo = rex.id, replyToMessage = old.id) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Lake Göygöl." } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val rexTurn = rig.provider.requests.first { it.streamed }
        assertTrue(rexTurn.messages.any { it.toText().contains("replied to your message (\"Let's do the lake on Sunday.\")") })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
