package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomPresence
import me.rerere.rikkahub.room.RoomRoundSummary
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.fail
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid

/**
 * B2 in the real engine: the host answers, one fast call reads the answer, emoji land on it, and
 * only the member with a line to add gets a real turn (and is the only one shown working).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomReadAfterLeadScenarioTest {

    private var rig: ChatEngineRig? = null
    private var watch: CoroutineScope? = null

    @After
    fun tearDown() {
        watch?.cancel()
        rig?.close()
    }

    private fun room(rig: ChatEngineRig, vararg members: Assistant): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                // A work room: the read's lines, raised hands and the closing line are its machinery.
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = members.map { it.id },
                    roomConfig = c.roomConfig.copy(kind = me.rerere.rikkahub.room.RoomKind.WORK),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    /** Every presence the room goes through (best effort: a value replaced at once may be missed). */
    private fun watchPresence(rig: ChatEngineRig, id: Uuid): List<RoomPresence> {
        val seen = CopyOnWriteArrayList<RoomPresence>()
        watch = CoroutineScope(Dispatchers.Unconfined).also { scope ->
            scope.launch { rig.service.roomPresenceFlow(id).collect { seen += it } }
        }
        return seen
    }

    private fun asked(rig: ChatEngineRig, name: String) =
        rig.provider.requests.count { request -> request.messages.any { it.toText().contains("Answer as $name,") } }

    @Test
    fun `the host answers, reactions land on it, and only the member with a line types in`() {
        val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
        val juno = Assistant(name = "Juno", roomRole = "budget")
        val ana = Assistant(name = "Ana", roomRole = "food")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex + juno + ana, fastModelId = s.chatModelId) }
            .also { rig = it }
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            // The one fast call: Rex reacts, Juno has a line, Ana has nothing.
            reply("""[{"member": "Rex", "react": "👍"}, {"member": "Juno", "add": "It books out by May"}]"""),
            reply("It books out by May, so book this week."),
            reply("{}"),
            reply("{}"),
            reply("{}"),
            reply("{}"),
        )
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, rex, juno, ana)
        val seen = watchPresence(rig, id)

        rig.send(id, "Where should we stay in Lisbon?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "It books out by May, so book this week." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT }
        assertEquals(answers.map { "${it.speakerId}: ${it.toText()}" }.toString(), listOf(host, juno.id), answers.map { it.speakerId })
        val hostAnswer = answers.first()
        val reactions = hostAnswer.annotations.filterIsInstance<UIMessageAnnotation.Reactions>().flatMap { it.items }
        assertTrue(reactions.toString(), reactions.any { it.emoji == "👍" && it.from == rex.id.toString() && it.kind == "react" })

        // The calls: the host, the one fast call (it read the host's answer), then Juno alone.
        assertFalse("no pick before the host", rig.provider.requests[0].messages.any { it.toText().contains("You choose who answers") })
        val read = rig.provider.requests[1]
        assertFalse(read.streamed)
        assertTrue(read.messages.single().toText().contains("Try the Memmo Alfama."))
        val junoRequest = rig.provider.requests[2]
        assertTrue("Juno read the host's answer", junoRequest.messages.any { it.toText().contains("Try the Memmo Alfama.") })
        assertTrue("Juno got her line as her intent", junoRequest.messages.any { it.toText().contains("You have one thing to add: \"It books out by May\"") })
        assertEquals(1, asked(rig, "Juno"))
        assertEquals("Rex only reacted: no model call", 0, asked(rig, "Rex"))
        assertEquals("Ana had nothing: no model call", 0, asked(rig, "Ana"))
        assertEquals(1, rig.provider.requests.count { r -> r.messages.any { it.toText().contains("have just read") } })

        val presence = rig.service.roomPresenceFlow(id).value
        assertEquals(MemberState.REACTED, presence.members[rex.id]?.state)
        assertEquals(listOf(ana.id), presence.skippedMembers)
        assertEquals(MemberState.DONE, presence.members[juno.id]?.state)
        val ghosts = seen.flatMap { p -> listOf(rex.id, ana.id).mapNotNull { m -> p.members[m]?.takeIf { it.live || it.state == MemberState.QUEUED }?.let { m } } }
        assertTrue("never shown working: $ghosts", ghosts.isEmpty())
        assertTrue("Juno was shown working", seen.any { it.members[juno.id]?.live == true })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the call fails - each member decides in its own turn, and nobody is shown as staying quiet`() {
        // B3: a failed read used to mark everyone "stayed quiet", exactly like a read that chose nobody.
        val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
        val juno = Assistant(name = "Juno", roomRole = "budget")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex + juno, fastModelId = s.chatModelId) }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            fail("the read broke"),
            reply("PASS"),
            reply("PASS"),
            reply("{}"),
            reply("{}"),
            reply("{}"),
        )
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, rex, juno)

        rig.send(id, "Where should we stay in Lisbon?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Try the Memmo Alfama." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(listOf(host), live.currentMessages.filter { it.role == MessageRole.ASSISTANT }.map { it.speakerId })
        assertEquals("each member had its own turn", 1, asked(rig, "Rex"))
        assertEquals("each member had its own turn", 1, asked(rig, "Juno"))
        val presence = rig.service.roomPresenceFlow(id).value
        assertEquals(me.rerere.rikkahub.room.RoundPhase.ENDED, presence.phase)
        assertTrue("nobody stayed quiet unasked: ${presence.skippedMembers}", presence.skippedMembers.isEmpty())
        assertEquals(MemberState.PASSED, presence.members[rex.id]?.state)
        assertNotNull("the closing line shows", RoomRoundSummary.of(live.roomConfig.lastRound, live.currentMessages, host))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `cutting in while the call reads the answer ends the wait at once`() {
        val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex, fastModelId = s.chatModelId) }.also { rig = it }
        // The read (the second reply) hangs until released; it never is. The spares answer the
        // correction's round and its after-work, in whatever order they ask.
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            reply("""[{"member": "Rex", "react": "👍"}]""", pauseAfterChunk = 0),
            *Array(6) { reply("Porto, then: the Infante Sagres.") },
        )
        val id = room(rig, rex)

        rig.send(id, "Where should we stay in Lisbon?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 2), timeoutMs = 10_000)
        rig.send(id, "Actually, Porto.")
        // Well inside the read's own 8 s limit: the correction's round has started.
        rig.awaitState(id, timeoutMs = 4_000) {
            rig.provider.requests.any { request -> request.streamed && request.messages.any { it.toText().contains("Actually, Porto.") } }
        }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertTrue("the hanging read was cancelled", rig.provider.cancelled.contains("$MODEL_ID#2"))
        val first = live.currentMessages.first { it.toText() == "Try the Memmo Alfama." }
        assertTrue("nothing landed from the cut-off read", first.annotations.filterIsInstance<UIMessageAnnotation.Reactions>().isEmpty())
        assertEquals(0, asked(rig, "Rex"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a member given a line that then passes waits as a raised hand with its line`() {
        val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
        val juno = Assistant(name = "Juno", roomRole = "budget")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex + juno, fastModelId = s.chatModelId) }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            reply("""[{"member": "Juno", "add": "Prices double in June"}]"""),
            reply("PASS"),
            reply("{}"),
            reply("{}"),
            reply("{}"),
        )
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, rex, juno)

        rig.send(id, "Where should we stay in Lisbon?")
        rig.awaitState(id, timeoutMs = 10_000) { rig.service.roomPresenceFlow(id).value.raisedHands.isNotEmpty() }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(listOf(host), live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }.map { it.speakerId })
        assertEquals(mapOf(juno.id to "Prices double in June"), rig.service.roomPresenceFlow(id).value.raisedHands)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `no fast model - the call runs on the host's own model, and a reaction still costs no member call`() {
        val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
        // No fast model picked: its id never resolves.
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex, fastModelId = Uuid.random()) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Try the Memmo Alfama."), reply("""[{"member": "Rex", "react": "👍"}]"""), reply("{}"), reply("{}"), reply("{}"))
        val id = room(rig, rex)

        rig.send(id, "Where should we stay in Lisbon?")
        rig.awaitState(id, timeoutMs = 10_000) { c ->
            c.currentMessages.any { m -> m.annotations.filterIsInstance<UIMessageAnnotation.Reactions>().any { r -> r.items.any { it.from == rex.id.toString() } } }
        }
        rig.awaitIdle(id, timeoutMs = 20_000)

        val read = rig.provider.requests[1]
        assertFalse(read.streamed)
        assertEquals(MODEL_ID, read.modelId)
        assertTrue(read.messages.single().toText().contains("have just read"))
        assertEquals(0, asked(rig, "Rex"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a two-member room - a reaction costs no model call`() {
        val rex = Assistant(name = "Rex", roomRole = "travel and bookings")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex, fastModelId = s.chatModelId) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Try the Memmo Alfama."), reply("""[{"member": "Rex", "react": "😂"}]"""), reply("{}"), reply("{}"), reply("{}"))
        val id = room(rig, rex)

        rig.send(id, "Where should we stay in Lisbon? Somewhere funny.")
        rig.awaitState(id, timeoutMs = 10_000) { c ->
            c.currentMessages.any { m -> m.annotations.filterIsInstance<UIMessageAnnotation.Reactions>().any { r -> r.items.any { it.emoji == "😂" } } }
        }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(1, live.currentMessages.count { it.role == MessageRole.ASSISTANT })
        assertEquals(0, asked(rig, "Rex"))
        assertEquals(MemberState.REACTED, rig.service.roomPresenceFlow(id).value.members[rex.id]?.state)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `an approval carried on marks the member as spoken, so the round can settle`() {
        val tool = Tool(name = "send_note", description = "test tool", needsApproval = { true }, execute = { listOf(UIMessagePart.Text("sent")) })
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig(listOf(tool)) { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{\"to\":\"Sam\"}"), reply("Sent it to Sam."), reply("{}"), reply("{}"))
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, rex)

        rig.send(id, "Send Sam the note")
        rig.awaitState(id, timeoutMs = 10_000) { c ->
            c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending }
        }
        rig.awaitIdle(id, timeoutMs = 10_000)
        val parked = rig.service.getConversationFlow(id).value
        assertEquals("parked", parked.roomConfig.lastRound?.outcomes?.single { it.member == host.toString() }?.outcome)
        assertNull(RoomRoundSummary.of(parked.roomConfig.lastRound, parked.currentMessages, host))

        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText().contains("Sent it to Sam.") } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("spoke", live.roomConfig.lastRound?.outcomes?.single { it.member == host.toString() }?.outcome)
        assertNotNull("the closing line shows", RoomRoundSummary.of(live.roomConfig.lastRound, live.currentMessages, host))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
