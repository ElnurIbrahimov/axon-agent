package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomClosingChip
import me.rerere.rikkahub.room.RoomDissent
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomProjection
import me.rerere.rikkahub.room.RoomRoundSummary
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
 * C1 in the real engine: the round's lone dissent is found from the transcript and the room's
 * standing (after a restart too); "Hear Rex out" wakes Rex first for his full case, then each
 * other member in turn for one line answering it, with no call deciding who.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomHearOutScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val rexModel = Model(modelId = "rig-rex", displayName = "Rex model")
    private val junoModel = Model(modelId = "rig-juno", displayName = "Juno model")
    private val rex = Assistant(name = "Rex", roomRole = "travel and bookings", chatModelId = rexModel.id)
    private val juno = Assistant(name = "Juno", roomRole = "budget", chatModelId = junoModel.id)
    private val names = mapOf(rex.id to "Rex", juno.id to "Juno")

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
                // A work room: it keeps a standing card after a round (a chat room has none).
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = listOf(rex.id, juno.id),
                    roomConfig = c.roomConfig.copy(kind = me.rerere.rikkahub.room.RoomKind.WORK),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private val rexSays = "The Alfama is loud at night, so I'd stay in Chiado."

    @Test
    fun `the others answer in turn, and the one the room's standing names as disputing alone is marked and offered`() {
        val fast = Model(modelId = "rig-fast", displayName = "Fast model")
        val rig = ChatEngineRig { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + rexModel + junoModel + fast) },
                assistants = s.assistants + rex + juno,
                fastModelId = fast.id,
            )
        }.also { rig = it }
        val standing = """{"agreed": "The Memmo Alfama is a good pick", "disputed": "Rex would stay in Chiado instead", "open": ""}"""
        // Whatever short call reads the fast model (the standing card, a title) reads the card.
        rig.provider.script(fast.modelId, *Array(6) { reply(standing) })
        rig.provider.script(MODEL_ID, reply("Try the Memmo Alfama."), *Array(4) { reply("{}") })
        rig.provider.script(rexModel.modelId, reply(rexSays), *Array(3) { reply("{}") })
        rig.provider.script(junoModel.modelId, reply("Book the Memmo by May, it fills up."), *Array(3) { reply("{}") })
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig)

        rig.send(id, "Where should we stay in Lisbon?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.roomConfig.standing != null }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals("the host first, then the others in turn", listOf(host, rex.id, juno.id), answers.map { it.speakerId })
        val first = rig.provider.requests.indexOfFirst { it.streamed && it.modelId == rexModel.modelId }
        assertTrue("Rex read the host's answer", rig.provider.requests[first].messages.any { it.toText().contains("Try the Memmo Alfama.") })
        assertEquals("chime", answers[1].annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single().reason)

        // Read back from the database, as after a restart.
        val saved = rig.awaitValue(what = { "the standing card was never saved" }) { rig.persisted(id)?.takeIf { it.roomConfig.standing != null } }
        val pushBack = saved.currentMessages.single { it.toText() == rexSays }
        val marks = RoomDissent.marks(saved.currentMessages, host, saved.roomConfig.standing, names)
        assertEquals(mapOf(pushBack.id to rex.id), marks)
        val summary = RoomRoundSummary.of(saved.roomConfig.lastRound, saved.currentMessages, host, saved.roomConfig.standing, names)!!
        assertEquals(rex.id, summary.dissenter)
        assertTrue(summary.chips(disagreement = false).contains(RoomClosingChip.HEAR_OUT))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `hearing Rex out gives his full case first, then one line from each of the others`() {
        val rig = newRig()
        val case = "Chiado is as central, quieter at night, and the Memmo's glazing does not cover the terrace."
        rig.provider.script(rexModel.modelId, reply(case), *Array(3) { reply("{}") })
        rig.provider.script(MODEL_ID, reply("Still the Memmo: the rooms face the river, not the street."), *Array(8) { reply("{}") })
        rig.provider.script(junoModel.modelId, reply("REACT 👍"), *Array(3) { reply("{}") })
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig)

        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("Hear Rex out")), replyTo = rex.id, hearOut = true) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText().startsWith("Still the Memmo") } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val ask = live.currentMessages.first { it.role == MessageRole.USER }
        assertEquals("Hear Rex out", ask.toText())
        assertEquals(rex.id, RoomProjection.hearOutFor(ask))

        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals(answers.map { "${it.speakerId}: ${it.toText()}" }.toString(), listOf(rex.id, host), answers.map { it.speakerId })
        assertEquals("hear_out", answers[0].annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single().reason)
        val answer = answers[1].annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single()
        assertEquals("hear_out_reply", answer.reason)
        assertEquals("shown as answering Rex", rex.id, RoomThread.asker(answers[1]))
        // Juno was convinced: a thumbs-up on Rex's case, no bubble.
        val reactions = answers[0].annotations.filterIsInstance<UIMessageAnnotation.Reactions>().single().items
        assertTrue(reactions.toString(), reactions.any { it.from == juno.id.toString() && it.emoji == "👍" })

        val rexAsked = rig.provider.requests.filter { r -> r.modelId == rexModel.modelId && r.streamed }
        assertEquals(1, rexAsked.size)
        assertTrue(rexAsked.single().messages.any { it.toText().contains("wants to hear you out") })
        val answered = rig.provider.requests.filter { r -> r.streamed && r.messages.any { it.toText().contains("Rex made their case above") } }
        assertEquals("the host and Juno, once each", setOf(MODEL_ID, junoModel.modelId), answered.map { it.modelId }.toSet())
        assertEquals(2, answered.size)
        assertTrue("they read his case", answered.all { r -> r.messages.any { it.toText().contains(case) } })
        assertFalse(
            "no call decides who answers",
            rig.provider.requests.any { r -> !r.streamed && r.messages.any { it.toText().contains("push_back") } },
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `in a room saved to take turns, hearing Rex out still asks Rex first for his full case`() {
        val rig = newRig()
        val case = "Chiado is as central and quieter at night."
        rig.provider.script(rexModel.modelId, reply(case), *Array(3) { reply("{}") })
        rig.provider.script(MODEL_ID, reply("Still the Memmo: the rooms face the river."), *Array(8) { reply("{}") })
        rig.provider.script(junoModel.modelId, reply("REACT 👍"), *Array(3) { reply("{}") })
        val id = room(rig)
        rig.drive {
            rig.service.updateConversationState(id) { it.copy(roomConfig = it.roomConfig.copy(parallel = false)) }
            rig.service.persistLiveState(id)
        }

        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("Hear Rex out")), replyTo = rex.id, hearOut = true) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == case } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val first = rig.provider.requests.first { it.streamed }
        assertEquals("Rex is asked first", rexModel.modelId, first.modelId)
        assertTrue(first.messages.any { it.toText().contains("wants to hear you out") })
        val made = live.currentMessages.single { it.toText() == case }
        assertEquals("hear_out", made.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single().reason)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
