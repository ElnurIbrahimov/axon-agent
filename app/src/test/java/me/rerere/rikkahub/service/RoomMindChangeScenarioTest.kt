package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.flow.first
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomCommit
import me.rerere.rikkahub.room.RoomConfig
import me.rerere.rikkahub.room.RoomMindChange
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * C2 in the real engine, on the in-turn rounds: hearing a dissenter out, an answer that begins
 * "CHANGED: …" is saved and shown without it, keeps the earlier view and is marked; one that is
 * only its marker is a thumbs-up on the case, and the earlier reply is marked. The sheet's one
 * fast call is made, read strictly and kept on the reply, and never made again once it found
 * something.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomMindChangeScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val rexModel = Model(modelId = "rig-rex", displayName = "Rex model")
    private val junoModel = Model(modelId = "rig-juno", displayName = "Juno model")
    private val fastModel = Model(modelId = "rig-fast", displayName = "Fast model")
    private val rex = Assistant(name = "Rex", roomRole = "travel and bookings", chatModelId = rexModel.id)
    private val juno = Assistant(name = "Juno", roomRole = "budget", chatModelId = junoModel.id)
    private val rexSays = "The Alfama is loud at night, so I'd stay in Chiado."
    private val case = "Chiado is as central, quieter at night, and the Memmo's glazing does not cover the terrace."

    // No fast model during the round (no standing card), so the fast model's script is the sheet's call alone.
    private fun newRig(): ChatEngineRig = ChatEngineRig { s ->
        s.copy(
            providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + rexModel + junoModel + fastModel) },
            assistants = s.assistants + rex + juno,
        )
    }.also { rig = it }

    private fun room(
        rig: ChatEngineRig,
        members: List<Uuid> = listOf(rex.id),
        history: List<UIMessage> = emptyList(),
        config: (RoomConfig) -> RoomConfig = { it },
    ): Uuid {
        val id = rig.newChat(history)
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = members, roomConfig = config(c.roomConfig).copy(kind = me.rerere.rikkahub.room.RoomKind.WORK))
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun said(member: Uuid, text: String, reason: String, stance: String? = null) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        speakerId = member,
        annotations = listOf(UIMessageAnnotation.RoomTurn(reason = reason, stance = stance, gist = stance?.let { text })),
    )

    private fun thumbsFrom(message: UIMessage, member: Uuid) = message.annotations.filterIsInstance<UIMessageAnnotation.Reactions>()
        .flatMap { it.items }.any { it.from == member.toString() && it.emoji == RoomCommit.AGREE_EMOJI }

    /** The round he wants Rex heard out on: the host's answer, Rex's push back, Juno's add. */
    private fun earlier(host: Uuid, junoEarlier: UIMessage) = listOf(
        UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("Where should we stay in Lisbon?"))),
        said(host, "Try the Memmo Alfama.", "host"),
        said(rex.id, rexSays, "chime", stance = "push_back"),
        junoEarlier,
    )

    @Test
    fun `an answer to a dissenter's case that is only its marker is a thumbs-up on the case, and the earlier reply is marked`() {
        val rig = newRig()
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val junoEarlier = said(juno.id, "Book the Memmo by May either way.", "chime", stance = "add")
        rig.provider.script(rexModel.modelId, reply(case), *Array(3) { reply("{}") })
        rig.provider.script(MODEL_ID, reply("Still the Memmo: the rooms face the river."), *Array(8) { reply("{}") })
        rig.provider.script(junoModel.modelId, reply("CHANGED: I now agree with Rex."), *Array(3) { reply("{}") })
        val id = room(rig, members = listOf(rex.id, juno.id), history = earlier(host, junoEarlier))

        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("Hear Rex out")), replyTo = rex.id, hearOut = true) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { m -> m.toText() == case && thumbsFrom(m, juno.id) } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertTrue("no bubble from Juno this round", live.currentMessages.none { it.speakerId == juno.id && it.id != junoEarlier.id && it.toText().isNotBlank() })
        assertTrue(live.currentMessages.none { it.toText().contains("CHANGED") })
        val mark = RoomMindChange.marks(live.currentMessages, host).getValue(junoEarlier.id)
        assertEquals(juno.id, mark.member)
        assertEquals("Book the Memmo by May either way.", mark.was)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `an answer to a dissenter's case that changed its mind shows without the marker, and what moved it is asked once`() {
        val rig = newRig()
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val junoEarlier = said(juno.id, "Book the Memmo by May either way.", "chime", stance = "add")
        rig.provider.script(rexModel.modelId, reply(case), *Array(3) { reply("{}") })
        rig.provider.script(MODEL_ID, reply("CHANGED: the Memmo Alfama\nFair point, Rex — Chiado it is."), *Array(8) { reply("{}") })
        rig.provider.script(junoModel.modelId, reply("PASS"), *Array(3) { reply("{}") })
        val id = room(rig, members = listOf(rex.id, juno.id), history = earlier(host, junoEarlier))

        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("Hear Rex out")), replyTo = rex.id, hearOut = true) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText().startsWith("Fair point, Rex") } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val asked = rig.provider.requests.single { r -> r.modelId == MODEL_ID && r.streamed && r.messages.any { it.toText().contains("Rex made their case above") } }
        assertTrue("the answer's cue asks for the marker", asked.messages.any { it.toText().contains(RoomMindChange.CUE) })
        val answer = live.currentMessages.last { it.role == MessageRole.ASSISTANT && it.speakerId == host }
        assertEquals("Fair point, Rex — Chiado it is.", answer.toText())
        assertTrue("no marker anywhere in the room", live.currentMessages.none { it.toText().contains("CHANGED") })
        val turn = answer.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single()
        assertEquals("hear_out_reply", turn.reason)
        assertEquals("the Memmo Alfama", turn.changedFrom)
        val mark = RoomMindChange.marks(live.currentMessages, host).getValue(answer.id)
        assertEquals(host, mark.member)
        assertEquals("the Memmo Alfama", mark.was)
        val saved = rig.persisted(id)!!.currentMessages.single { it.id == answer.id }
        assertEquals("saved clean too", "Fair point, Rex — Chiado it is.", saved.toText())

        // The sheet opens: a fast model is set now. A reply it cannot read keeps nothing; the next open tries again.
        rig.drive { rig.settings.update { it.copy(fastModelId = fastModel.id) } }
        rig.drive { rig.settings.settingsFlow.first { it.fastModelId == fastModel.id } }
        rig.provider.script(
            fastModel.modelId,
            reply("Hard to say what changed it."),
            reply("LABEL: new fact\nSENTENCE: $case — Rex"),
        )
        assertNull(rig.drive(timeoutMs = 10_000) { rig.service.explainRoomMindChange(id, answer.id) })
        assertNull(RoomMindChange.explanationOf(rig.service.getConversationFlow(id).value.currentMessages.single { it.id == answer.id }))
        val found = rig.drive(timeoutMs = 10_000) { rig.service.explainRoomMindChange(id, answer.id) }
        assertEquals(RoomMindChange.Explanation(RoomMindChange.NEW_FACT, case, rex.id), found)
        val ask = rig.provider.requests.last { it.modelId == fastModel.modelId }
        assertTrue("it read the first answer", ask.messages.any { it.toText().contains("Try the Memmo Alfama.") })
        assertTrue("and the colleague, by name", ask.messages.any { it.toText().contains("<msg from=\"Rex\">") && it.toText().contains(case) })

        assertEquals("cached: no new call", found, rig.drive { rig.service.explainRoomMindChange(id, answer.id) })
        assertEquals(2, rig.provider.requests.count { it.modelId == fastModel.modelId })
        val kept = rig.persisted(id)!!.currentMessages.single { it.id == answer.id }
        assertEquals("kept on the saved reply", found, RoomMindChange.explanationOf(kept))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
