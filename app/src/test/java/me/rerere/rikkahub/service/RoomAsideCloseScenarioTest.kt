package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.room.RoomAside
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.fail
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

/**
 * C3 in the real engine: closing an aside brings its one line back to the room, written into the
 * room's state (never sent), from one fast call or, when that call fails, the last reply's first
 * sentence; nothing without a member reply, and no second call when nothing new was said.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomAsideCloseScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun newRig(): ChatEngineRig = ChatEngineRig { s -> s.copy(fastModelId = s.chatModelId) }.also { rig = it }

    /**
     * For a room with a turn running: no fast model, so the summary runs on the aside reply's own
     * model ([asideModel]) and never shares a script with the room's turn or its helpers.
     */
    private val asideModel = Model(modelId = "rig-aside", displayName = "Aside model")

    private fun busyRig(): ChatEngineRig = ChatEngineRig { s ->
        s.copy(providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + asideModel) })
    }.also { rig = it }

    private fun asideSaid(text: String) = said(text).copy(modelId = asideModel.id)

    private fun said(text: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))

    /** A room holding [roomTalk] (one answered message by default), and an aside of it holding [talk]. */
    private fun roomAndAside(
        rig: ChatEngineRig,
        vararg talk: UIMessage,
        roomTalk: List<UIMessage> = listOf(UIMessage.user("Where do we meet?"), said("Baku or Gabala.")),
    ): Pair<Uuid, Uuid> {
        val room = rig.newChat(roomTalk)
        val aside = rig.newChat(talk.toList())
        rig.drive {
            val host = rig.service.getConversationFlow(room).value.assistantId
            rig.service.updateConversationState(room) { it.copy(roomMode = RoomMode.MENTION, roomHostId = host, participants = listOf(host)) }
            rig.service.persistLiveState(room)
            rig.service.updateConversationState(aside) {
                it.copy(roomMode = RoomMode.MENTION, roomHostId = host, participants = listOf(host), roomConfig = RoomConfig(asideOf = room))
            }
            rig.service.persistLiveState(aside)
        }
        return room to aside
    }

    private fun close(rig: ChatEngineRig, aside: Uuid) = rig.drive(timeoutMs = 10_000) { rig.service.rooms.roomAside.close(aside) }

    @Test
    fun `no member reply posts nothing and calls nothing`() {
        val rig = newRig()
        val (room, aside) = roomAndAside(rig, UIMessage.user("Why Baku?"))
        val before = rig.service.getConversationFlow(room).value.currentMessages

        close(rig, aside)

        assertEquals(before, rig.service.getConversationFlow(room).value.currentMessages)
        assertTrue(rig.provider.requests.toString(), rig.provider.requests.isEmpty())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a failed call brings back the last reply's first sentence`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, fail("provider down"))
        val (room, aside) = roomAndAside(rig, UIMessage.user("Why Baku?"), said("Baku wins on transport. Gabala is far."))

        close(rig, aside)

        val line = rig.service.getConversationFlow(room).value.currentMessages.last()
        assertTrue(RoomAside.isLine(line))
        assertEquals("Baku wins on transport", RoomAside.resultOf(line))
        assertEquals(1, rig.provider.requests.count { !it.streamed })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the line is written into the room, never sent, and only a newer reply makes a new one`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, reply("settled on Baku"), reply("Baku, for the trains"))
        val (room, aside) = roomAndAside(rig, UIMessage.user("Why Baku?"), said("Baku wins on transport."))

        // Done twice at once still makes one call.
        rig.drive(timeoutMs = 10_000) {
            coroutineScope {
                launch { rig.service.rooms.roomAside.close(aside) }
                launch { rig.service.rooms.roomAside.close(aside) }
            }
        }

        val live = rig.service.getConversationFlow(room).value
        val line = live.currentMessages.last()
        assertTrue(RoomAside.isLine(line))
        assertEquals("settled on Baku", RoomAside.resultOf(line))
        // What the members read (the rig's assistant may have no name: "(Aside: …)").
        val member = rig.settings.settingsFlow.value.assistants.first { it.id == live.assistantId }.name
        assertEquals(RoomAside.memberText(RoomAside.names(listOf(member)), "settled on Baku"), line.toText())
        // Not sent: no turn ran, nothing waits in the queue, no reply was streamed.
        assertFalse(room in rig.service.generatingConversationIds())
        assertTrue(rig.service.getMessageQueueFlow(room).value.messages.isEmpty())
        assertTrue(rig.provider.requests.none { it.streamed })
        assertEquals(1, rig.provider.requests.size)
        // Saved, as after a restart.
        assertTrue(RoomAside.isLine(rig.persisted(room)!!.currentMessages.last()))

        // Closing again with nothing new: no call, the same line.
        close(rig, aside)
        assertEquals(1, rig.provider.requests.size)
        assertEquals(line, rig.service.getConversationFlow(room).value.currentMessages.last())

        // A newer reply: one more call, the line replaced where it stood.
        rig.drive {
            rig.service.updateConversationState(aside) { it.copy(messageNodes = it.messageNodes + me.rerere.rikkahub.data.model.MessageNode.of(said("And it has the trains."))) }
            rig.service.persistLiveState(aside)
        }
        close(rig, aside)
        assertEquals(2, rig.provider.requests.size)
        val lines = rig.service.getConversationFlow(room).value.currentMessages.filter(RoomAside::isLine)
        assertEquals(1, lines.size)
        assertEquals("Baku, for the trains", RoomAside.resultOf(lines.single()))
        assertEquals(line.id, lines.single().id)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    // ---- the room is busy ----

    @Test
    fun `a room waiting on an approval gets the line at once, and the waiting reply stays last`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, reply("Baku it is"))
        val waiting = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("Booking the Baku venue."),
                UIMessagePart.Tool(toolCallId = "call-1", toolName = "book_venue", input = "{}", approvalState = ToolApprovalState.Pending),
            ),
        )
        val (room, aside) = roomAndAside(
            rig,
            UIMessage.user("Should I approve it?"),
            said("Yes: Baku has the trains."),
            roomTalk = listOf(UIMessage.user("Book the venue"), waiting),
        )

        // Returns: an approval waiting is no reason to hold the line.
        close(rig, aside)

        // As saved (both ways of writing the line save it).
        val messages = rig.persisted(room)!!.currentMessages
        assertEquals(3, messages.size)
        assertTrue(RoomAside.isLine(messages[1]))
        assertEquals("Baku it is", RoomAside.resultOf(messages[1]))
        assertEquals(waiting.id, messages.last().id)
        assertTrue("still waiting on him", messages.last().parts.any { it is UIMessagePart.Tool && it.isPending })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `while a turn runs in the room the line waits, then lands when it ends`() {
        val rig = busyRig()
        rig.provider.script(MODEL_ID, reply("Gabala, since you ask.", pauseAfterChunk = 1), *Array(4) { reply("{}") })
        rig.provider.script(asideModel.modelId, reply("settled on Baku"))
        val (room, aside) = roomAndAside(rig, UIMessage.user("Why Baku?"), asideSaid("Baku wins on transport."))
        rig.send(room, "And dinner?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))

        rig.drive { rig.service.closeRoomAside(aside) }
        rig.awaitState(room, timeoutMs = 10_000) { rig.service.rooms.roomAside.waiting(aside) != null }
        assertTrue("the turn still runs", room in rig.service.generatingConversationIds())
        assertTrue(rig.service.getConversationFlow(room).value.currentMessages.none(RoomAside::isLine))

        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitIdle(room, timeoutMs = 10_000)
        val live = rig.awaitState(room, timeoutMs = 10_000) { c -> c.currentMessages.any(RoomAside::isLine) }

        val line = live.currentMessages.last()
        assertTrue(RoomAside.isLine(line))
        assertEquals("settled on Baku", RoomAside.resultOf(line))
        assertEquals("Gabala, since you ask.", live.currentMessages[live.currentMessages.size - 2].toText())
        // Nothing waits once it is written (cleared right after the room is saved).
        rig.awaitState(room, timeoutMs = 10_000) { rig.service.rooms.roomAside.waiting(aside) == null }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a second close while the line waits replaces it with the newer one`() {
        val rig = busyRig()
        rig.provider.script(MODEL_ID, reply("Gabala, since you ask.", pauseAfterChunk = 1), *Array(4) { reply("{}") })
        rig.provider.script(asideModel.modelId, reply("leaning to Baku"), reply("settled on Baku"))
        val (room, aside) = roomAndAside(rig, UIMessage.user("Why Baku?"), asideSaid("Baku wins on transport."))
        rig.send(room, "And dinner?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))

        rig.drive { rig.service.closeRoomAside(aside) }
        rig.awaitState(room, timeoutMs = 10_000) { RoomAside.resultOf(rig.service.rooms.roomAside.waiting(aside) ?: return@awaitState false) == "leaning to Baku" }
        rig.drive {
            rig.service.updateConversationState(aside) { it.copy(messageNodes = it.messageNodes + me.rerere.rikkahub.data.model.MessageNode.of(asideSaid("And the venue has parking."))) }
            rig.service.persistLiveState(aside)
        }
        rig.drive { rig.service.closeRoomAside(aside) }
        rig.awaitState(room, timeoutMs = 10_000) { RoomAside.resultOf(rig.service.rooms.roomAside.waiting(aside) ?: return@awaitState false) == "settled on Baku" }

        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitIdle(room, timeoutMs = 10_000)
        val live = rig.awaitState(room, timeoutMs = 10_000) { c -> c.currentMessages.any(RoomAside::isLine) }

        val lines = live.currentMessages.filter(RoomAside::isLine)
        assertEquals(1, lines.size)
        assertEquals("settled on Baku", RoomAside.resultOf(lines.single()))
        // Nothing waits once it is written (cleared right after the room is saved).
        rig.awaitState(room, timeoutMs = 10_000) { rig.service.rooms.roomAside.waiting(aside) == null }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
