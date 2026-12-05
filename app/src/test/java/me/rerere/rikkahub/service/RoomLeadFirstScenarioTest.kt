package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessageAnnotation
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
 * Rooms v3 in the real engine: the lead answers first and the others read it before they speak;
 * replies of a blind round appear one at a time, so two that finish together never both post the
 * same point (B2).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomLeadFirstScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun room(rig: ChatEngineRig, vararg members: Assistant): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                // A work room: raised hands and the read's lines are its machinery.
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = members.map { it.id },
                    roomConfig = c.roomConfig.copy(kind = me.rerere.rikkahub.room.RoomKind.WORK),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    @Test
    fun `the host answers first and a colleague chimes in having read it`() {
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        // The call after the host reads its answer and gives Rex a line; Rex says it.
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            reply("""[{"member": "Rex", "add": "It books out by May"}]"""),
            reply("It books out by May, so book this week."),
        )
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, rex)

        rig.send(id, "Where should we stay in Lisbon?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "It books out by May, so book this week." } }
        val live = rig.awaitIdle(id)

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT }
        assertEquals(answers.map { "${it.speakerId}: ${it.toText()}" }.toString(), listOf(host, rex.id), answers.map { it.speakerId })
        assertTrue("the lead answers without anyone's reply", rig.provider.requests[0].messages.none { it.toText().contains("Memmo") })
        assertTrue("the call read the lead's answer", rig.provider.requests[1].messages.single().toText().contains("Try the Memmo Alfama."))
        assertTrue("Rex read the lead's answer", rig.provider.requests[2].messages.any { it.toText().contains("Try the Memmo Alfama.") })
        val tag = answers.last().annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single()
        assertEquals("chime", tag.reason)
        assertEquals(host.toString(), tag.addressedBy)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a host that leaves it to a colleague with a note still gets him an answer`() {
        // The host was offered PASS (Rex is due after it); its "PASS: <note>" is a raised hand, and
        // the round must go on to Rex instead of ending with nobody answering.
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            reply("PASS: Rex knows this better"),
            reply("The Memmo Alfama, book this week."),
        )
        val id = room(rig, rex)

        rig.send(id, "Where should we stay in Lisbon?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "The Memmo Alfama, book this week." } }
        val live = rig.awaitIdle(id)

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals(answers.map { "${it.speakerId}: ${it.toText()}" }.toString(), listOf(rex.id), answers.map { it.speakerId })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `letting one raised hand speak keeps the other hands on offer (pick who answers off)`() {
        // B7: the next round's presence kept only members waiting on an approval.
        val rex = Assistant(name = "Rex")
        val juno = Assistant(name = "Juno")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex + juno) }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            reply("Qafqaz Riviera, on the lake."),
            reply("PASS: the museum is closed on Mondays"),
            reply("PASS: bring cash for the cable car"),
            reply("Worth knowing: plan the museum for another day."),
        )
        val id = room(rig, rex, juno)
        // "Pick who answers" off: every chime-in reads the answer and answers, and may pass with a line.
        rig.drive { rig.service.updateConversationState(id) { c -> c.copy(roomConfig = c.roomConfig.copy(smartPick = false)) } }

        rig.send(id, "Where should we stay in Gabala?")
        rig.awaitState(id, timeoutMs = 10_000) { rig.service.roomPresenceFlow(id).value.raisedHands.size == 2 }
        rig.awaitIdle(id)
        val first = rig.service.roomPresenceFlow(id).value.raisedHands.keys.first()
        val other = rig.service.roomPresenceFlow(id).value.raisedHands.keys.single { it != first }

        assertTrue(rig.service.letRaisedHandSpeak(id, first))
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Worth knowing: plan the museum for another day." } }
        rig.awaitIdle(id)

        assertEquals(setOf(other), rig.service.roomPresenceFlow(id).value.raisedHands.keys)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `just this once lasts one round, even one that did not need it`() {
        // L3: it was taken only by a round already over budget, so it could lift a later cap.
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Morning, Sam."), reply("Hi Sam."), reply("Gabala, by the lake."), reply("Spare."))
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, rex)
        rig.drive {
            rig.service.updateConversationState(id) { c -> c.copy(roomConfig = c.roomConfig.copy(leadFirst = false)) }
        }

        rig.service.allowRoomOnce(id)
        rig.send(id, "hi there everyone")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.count { it.role == MessageRole.ASSISTANT } == 2 }
        rig.awaitIdle(id)

        val today = java.time.LocalDate.now().toString()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomConfig = c.roomConfig.copy(spend = me.rerere.rikkahub.room.RoomSpend(day = today, usd = 5.0)))
            }
        }
        rig.send(id, "where should we stay?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Gabala, by the lake." } }
        val live = rig.awaitIdle(id)

        val last = live.currentMessages.takeLastWhile { it.role == MessageRole.ASSISTANT }
        assertEquals("over the cap the host answers alone", listOf(host), last.map { it.speakerId })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `two near-copies finishing together - one posts, the other folds into agrees`() {
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        // Both replies are written in full, then held until both are released at once.
        rig.provider.script(
            MODEL_ID,
            reply("Qafqaz Riviera is the best pick, right on the lake.", pauseAfterChunk = 2),
            reply("Qafqaz Riviera is the best pick, it is right on the lake.", pauseAfterChunk = 2),
        )
        val id = room(rig, rex)

        rig.send(id, "@everyone where should we stay in Gabala?")
        val first = rig.provider.gate(MODEL_ID, 1)
        val second = rig.provider.gate(MODEL_ID, 2)
        rig.awaitGate(first, timeoutMs = 10_000)
        rig.awaitGate(second, timeoutMs = 10_000)
        first.release()
        second.release()
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT }
        assertEquals(answers.map { it.toText() }.toString(), 2, answers.size)
        val folded = answers.filter { message ->
            message.annotations.any { it is UIMessageAnnotation.RoomTurn && it.reason == "duplicate" }
        }
        assertEquals("exactly one reply folds", 1, folded.size)
        val kept = answers.single { it !in folded }
        val agreed = kept.annotations.filterIsInstance<UIMessageAnnotation.Reactions>().flatMap { it.items }.single { it.kind == "dup" }
        assertEquals("the kept reply shows who agreed", folded.single().speakerId.toString(), agreed.from)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
