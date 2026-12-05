package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.delay
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.room.RoomKind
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

/**
 * N4 in the real engine: in a chat room each member takes its own turn after the first reply (no
 * read call decides for it), replies stream as they come, a PASS leaves nothing behind, and work
 * rooms and big chat rooms keep the read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomNaturalTurnsScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun room(rig: ChatEngineRig, vararg members: Assistant, kind: RoomKind? = null): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = members.map { it.id },
                    roomConfig = c.roomConfig.copy(purpose = "Late chat", kind = kind),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun spares(n: Int = 12) = Array(n) { reply("[]") }

    private fun reads(rig: ChatEngineRig) = rig.provider.requests.count { r -> r.messages.any { it.toText().contains("have just read") } }

    private fun turnsOf(rig: ChatEngineRig, name: String) =
        rig.provider.requests.filter { r -> r.streamed && r.messages.any { it.toText().contains("Stay in character as $name.") } }

    @Test
    fun `hey in a chat room - everyone says hi back at once, no read call decides, and both stream`() {
        val leonie = Assistant(name = "Leonie")
        // A fast model is set: the read could run, and must not.
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie, fastModelId = s.chatModelId) }.also { rig = it }
        val lines = listOf("Hey Sam! Still up this late, are you?", "Hey you, night owl! What's keeping you up?")
        rig.provider.script(MODEL_ID, reply(lines[0], pauseAfterChunk = 1), reply(lines[1], pauseAfterChunk = 1), *spares())
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, leonie)

        rig.send(id, "hey")
        // Both are writing at the same time: nobody waits for the host's whole reply.
        val first = rig.provider.gate(MODEL_ID, 1)
        val second = rig.provider.gate(MODEL_ID, 2)
        rig.awaitGate(first, timeoutMs = 10_000)
        rig.awaitGate(second, timeoutMs = 10_000)
        // Each is on screen half written, while its model is still writing.
        val halves = lines.map { it.substring(0, it.length / 2) }.toSet()
        rig.awaitState(id, timeoutMs = 5_000) { c ->
            c.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText() in halves }.mapNotNull { it.speakerId }.toSet() ==
                setOf(host, leonie.id)
        }
        assertTrue("shown as typing while she writes", rig.service.roomPresenceFlow(id).value.members[leonie.id]?.live == true)
        first.release()
        second.release()
        rig.awaitState(id, timeoutMs = 10_000) { c -> lines.all { line -> c.currentMessages.any { it.toText() == line } } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals(setOf(host, leonie.id), answers.mapNotNull { it.speakerId }.toSet())
        assertEquals(lines.toSet(), answers.map { it.toText() }.toSet())
        assertEquals("no read call", 0, reads(rig))
        val cue = turnsOf(rig, "Leonie").single().messages.joinToString("\n") { it.toText() }
        assertFalse("she said hi back without waiting for the host", lines.any { cue.contains(it) })
        assertTrue(cue, cue.contains("say something back"))
        assertFalse("a hello offers nobody PASS", cue.substringAfterLast("## Your turn").contains("PASS"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a member that passes leaves no bubble and is never shown as staying quiet`() {
        val leonie = Assistant(name = "Leonie")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie, fastModelId = s.chatModelId) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Which one did you go with in the end?"), reply("PASS"), *spares())
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, leonie)

        rig.send(id, "I finally finished the book.")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Which one did you go with in the end?" } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertTrue("no bubble of hers at all", live.currentMessages.none { it.speakerId == leonie.id })
        assertEquals(listOf(host), live.currentMessages.filter { it.role == MessageRole.ASSISTANT }.map { it.speakerId })
        val cue = turnsOf(rig, "Leonie").single().messages.joinToString("\n") { it.toText() }
        assertTrue(cue, cue.contains("If a real person in your place would stay quiet, answer only PASS."))
        assertEquals(0, reads(rig))
        val presence = rig.service.roomPresenceFlow(id).value
        assertEquals(MemberState.PASSED, presence.members[leonie.id]?.state)
        assertTrue("nobody stayed quiet unasked: ${presence.skippedMembers}", presence.skippedMembers.isEmpty())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a work room still uses the read call`() {
        val leonie = Assistant(name = "Leonie", roomRole = "bookings")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie, fastModelId = s.chatModelId) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Start with flights."), reply("""[{"member": "Leonie", "react": "👍"}]"""), *spares())
        val id = room(rig, leonie, kind = RoomKind.WORK)

        rig.send(id, "where do we start?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Start with flights." } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(1, reads(rig))
        assertTrue("the read decided for her: no turn of her own", rig.provider.requests.none { r ->
            r.streamed && r.messages.any { it.toText().contains("Answer as Leonie,") }
        })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a chat room of six still uses the read call`() {
        val five = (1..5).map { Assistant(name = "Friend$it") }
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + five, fastModelId = s.chatModelId) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Which one did you go with in the end?"), reply("[]"), *spares())
        val id = room(rig, *five.toTypedArray())

        rig.send(id, "I finally finished the book.")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Which one did you go with in the end?" } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(1, reads(rig))
        five.forEach { friend -> assertTrue("${friend.name} had no turn", turnsOf(rig, friend.name).isEmpty()) }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private fun queued(rig: ChatEngineRig, id: Uuid) = rig.service.getMessageQueueFlow(id).value.messages

    private fun persisted(rig: ChatEngineRig, id: Uuid, text: String) =
        rig.persisted(id)?.currentMessages?.any { it.role == MessageRole.USER && it.toText() == text } == true

    @Test
    fun `hey then Leoni before anyone shows a word - his message shows at once, one round answers both, and Leonie answers once`() {
        val leonie = Assistant(name = "Leonie")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        // Both say hi at once and have shown nothing when he writes again. Every later reply is the
        // same, so the round's after-work may take any of them.
        val answer = "I'm here! Just reading in bed."
        rig.provider.script(MODEL_ID, reply("Hey you!", pauseAfterChunk = 0), reply("Hi Sam!", pauseAfterChunk = 0), *Array(14) { reply(answer) })
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, leonie)

        rig.send(id, "hey")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        rig.awaitGate(rig.provider.gate(MODEL_ID, 2), timeoutMs = 10_000)
        rig.send(id, "Leoni?")
        // In the chat at once, never only in the queue, and saved.
        assertTrue(rig.service.getConversationFlow(id).value.currentMessages.any { it.role == MessageRole.USER && it.toText() == "Leoni?" })
        assertTrue(queued(rig, id).toString(), queued(rig, id).isEmpty())
        rig.awaitState(id, timeoutMs = 5_000) { persisted(rig, id, "Leoni?") }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.speakerId == leonie.id && it.toText() == answer } }
        val live = rig.awaitIdle(id, timeoutMs = 15_000)

        assertTrue("the hellos nobody had seen were dropped", rig.provider.cancelled.containsAll(listOf("$MODEL_ID#1", "$MODEL_ID#2")))
        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals(answers.map { "${it.speakerId}: ${it.toText()}" }.toString(), listOf(leonie.id), answers.map { it.speakerId })
        assertFalse(answers.any { it.speakerId == host })
        val asked = turnsOf(rig, "Leonie").last().messages.joinToString("\n") { it.toText() }
        assertTrue("one round read both", asked.contains("hey") && asked.contains("Leoni?"))
        assertTrue(asked, asked.contains("is talking to you"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a follow-up while the host is mid-reply - the host finishes, the others are dropped, and the next round reads it all`() {
        val leonie = Assistant(name = "Leonie")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        val first = "Which one did you go with in the end?"
        val next = "Ah, Norwegian Wood? I loved that one."
        // The host shows half its reply, then waits; every later reply is the same.
        rig.provider.script(MODEL_ID, reply(first, pauseAfterChunk = 1), *Array(14) { reply(next) })
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, leonie)

        rig.send(id, "I finally finished the book.")
        val hostGate = rig.provider.gate(MODEL_ID, 1)
        rig.awaitGate(hostGate, timeoutMs = 10_000)
        rig.awaitState(id, timeoutMs = 5_000) { c -> c.currentMessages.any { it.speakerId == host && it.toText() == first.substring(0, first.length / 2) } }
        rig.send(id, "The Murakami one")
        assertTrue(rig.service.getConversationFlow(id).value.currentMessages.any { it.role == MessageRole.USER && it.toText() == "The Murakami one" })
        assertTrue(queued(rig, id).toString(), queued(rig, id).isEmpty())
        rig.awaitState(id, timeoutMs = 5_000) { persisted(rig, id, "The Murakami one") }
        hostGate.release()
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.speakerId == host && it.toText() == next } }
        val live = rig.awaitIdle(id, timeoutMs = 15_000)

        assertFalse("the host was not cut off", rig.provider.cancelled.contains("$MODEL_ID#1"))
        val messages = live.currentMessages
        val followUp = messages.indexOfFirst { it.role == MessageRole.USER && it.toText() == "The Murakami one" }
        assertTrue("the host's first reply, finished, before his follow-up", messages.take(followUp).any { it.speakerId == host && it.toText() == first })
        assertTrue("Leonie had not started: she was dropped from the old round", turnsOf(rig, "Leonie").none { r ->
            r.messages.none { it.toText().contains("The Murakami one") }
        })
        val round = rig.provider.requests.last { r -> r.streamed && r.messages.any { it.toText().contains("The Murakami one") } }
        assertTrue("the next round read the whole chat", round.messages.any { it.toText().contains(first) })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
