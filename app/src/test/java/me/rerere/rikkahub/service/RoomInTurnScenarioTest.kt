package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.ROOM_PASS_TOOL
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomPass
import me.rerere.rikkahub.room.RoomSpend
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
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
 * Every room in the real engine answers in turn: whoever he addressed (the router or a hard rule)
 * first, then the others one at a time, each having read what was said and free to stay quiet
 * with room_pass. An @name keeps the others out; "Hear X out" gives X's case first; a member asked
 * by name answers next; over today's budget the host answers alone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomInTurnScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val leonieModel = Model(modelId = "rig-leonie", displayName = "Leonie model")
    private val rexModel = Model(modelId = "rig-rex", displayName = "Rex model")
    private val leonie = Assistant(name = "Leonie", chatModelId = leonieModel.id)
    private val rex = Assistant(name = "Rex", chatModelId = rexModel.id)

    private fun newRig(): ChatEngineRig = ChatEngineRig { s ->
        s.copy(
            providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + leonieModel + rexModel) },
            assistants = s.assistants + leonie + rex,
        )
    }.also { rig = it }

    /** The host (the rig's own assistant, on the rig model), Leonie and Rex; a chat room unless [kind] says. */
    private fun room(rig: ChatEngineRig, kind: RoomKind = RoomKind.SOCIAL): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    title = "Weekend",
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(leonie.id, rex.id),
                    roomConfig = c.roomConfig.copy(kind = kind),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun spares() = Array(6) { reply("{}") }

    private fun hostOf(rig: ChatEngineRig) = rig.settings.settingsFlow.value.assistants.first().id

    private fun streamed(rig: ChatEngineRig) = rig.provider.requests.filter { it.streamed }

    private fun asked(rig: ChatEngineRig, model: String) = streamed(rig).filter { it.modelId == model }

    private fun answers(conversation: Conversation) =
        conversation.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }

    private fun UIMessage.reactions() = annotations.filterIsInstance<UIMessageAnnotation.Reactions>().flatMap { it.items }

    private fun UIMessage.turn() = annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single()

    private fun read(request: me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Recorded, text: String) =
        request.messages.any { it.toText().contains(text) }

    @Test
    fun `the member the router reads answers first, then the others in turn, each having read it, one staying quiet`() {
        val rig = newRig()
        val leonieSays = "The lake path takes about an hour."
        rig.provider.script(leonieModel.modelId, reply(leonieSays), *spares())
        rig.provider.script(MODEL_ID, toolCall("p1", ROOM_PASS_TOOL, "{}"), *spares())
        rig.provider.script(rexModel.modelId, reply("Take water, it gets hot by noon."), *spares())
        rig.provider.route("""{"to": ["Leonie"], "everyone": false, "greeting": false}""")
        val host = hostOf(rig)
        val id = room(rig)

        rig.send(id, "how long is that walk?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Take water, it gets hot by noon." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("Leonie, then the host, then Rex", listOf(leonieModel.modelId, MODEL_ID, rexModel.modelId), streamed(rig).map { it.modelId })
        assertEquals(listOf(leonie.id, rex.id), answers(live).map { it.speakerId })
        assertTrue("the host read her answer", read(asked(rig, MODEL_ID).single(), leonieSays))
        assertTrue("Rex read it too", read(asked(rig, rexModel.modelId).single(), leonieSays))
        assertTrue("staying quiet was on offer", ROOM_PASS_TOOL in asked(rig, MODEL_ID).single().toolNames)
        val rexTurn = answers(live).last().turn()
        assertEquals("chime", rexTurn.reason)
        assertEquals("the first answer it read", leonie.id.toString(), rexTurn.addressedBy)
        val mine = live.currentMessages.first { it.role == MessageRole.USER }
        assertTrue("the host's quiet turn is on record", mine.reactions().any { it.from == host.toString() && it.kind == RoomPass.REACTION_KIND })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `an @name wakes only that member, with no router call`() {
        val rig = newRig()
        rig.provider.script(rexModel.modelId, reply("The 9:40, it is the fast one."), *spares())
        val id = room(rig)

        rig.send(id, "@Rex which train?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "The 9:40, it is the fast one." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertTrue(rig.provider.routerPrompts.isEmpty())
        assertEquals(listOf(rex.id), answers(live).map { it.speakerId })
        assertEquals("nobody else was asked", listOf(rexModel.modelId), streamed(rig).map { it.modelId })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `hearing Rex out gives his case first, then one answer from each of the others in turn, and nothing is handed on`() {
        val rig = newRig()
        val case = "The early train skips the traffic and gets us there by ten. Leonie, you agree?"
        rig.provider.script(rexModel.modelId, reply(case), *spares())
        rig.provider.script(MODEL_ID, reply("Still the bus: it stops at the door."), *spares())
        rig.provider.script(leonieModel.modelId, reply("REACT 👍"), *spares())
        val host = hostOf(rig)
        val id = room(rig)

        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text("Hear Rex out")), replyTo = rex.id, hearOut = true) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == case && it.reactions().any { r -> r.from == leonie.id.toString() } } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("his case first, then the others", listOf(rexModel.modelId, MODEL_ID, leonieModel.modelId), streamed(rig).map { it.modelId })
        assertEquals(listOf(rex.id, host), answers(live).map { it.speakerId })
        assertEquals("hear_out", answers(live).first().turn().reason)
        assertEquals("hear_out_reply", answers(live).last().turn().reason)
        assertTrue("both read the case", streamed(rig).drop(1).all { read(it, case) })
        val thumbs = live.currentMessages.single { it.toText() == case }.reactions().single { it.from == leonie.id.toString() }
        assertEquals("👍", thumbs.emoji)
        assertEquals("one turn each, no hand-off", 1, asked(rig, leonieModel.modelId).size)
        assertEquals(0, live.roomConfig.lastRound?.hops)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a member asked by name answers next, and one asked after it spoke gets a hand-off`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, reply("The lake hotel. Rex, is the cable car running?"), *spares())
        rig.provider.script(rexModel.modelId, reply("Until 6pm. Leonie, you went last week?"), reply("Yes, it works again."), *spares())
        rig.provider.script(leonieModel.modelId, reply("I did, it was lovely. Rex, did they fix the lift?"), *spares())
        val id = room(rig)

        rig.send(id, "where should we stay?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Yes, it works again." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(
            "Rex ahead of Leonie, then Leonie as asked, then Rex answering her",
            listOf(MODEL_ID, rexModel.modelId, leonieModel.modelId, rexModel.modelId),
            streamed(rig).map { it.modelId },
        )
        val (rexAsked, rexAgain) = asked(rig, rexModel.modelId)
        assertTrue("Rex was told what the host asked him", read(rexAsked, "Rex, is the cable car running?"))
        assertTrue("Leonie was told what Rex asked her", read(asked(rig, leonieModel.modelId).single(), "Leonie, you went last week?"))
        assertTrue("Rex's second turn answers her", read(rexAgain, "Rex, did they fix the lift?"))
        assertEquals(listOf("handoff", "handoff", "handoff"), answers(live).drop(1).map { it.turn().reason })
        assertEquals("only the answer to Leonie cost a hand-off", 1, live.roomConfig.lastRound?.hops)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `over today's budget the host answers alone, and one that stays quiet answers again`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, toolCall("p1", ROOM_PASS_TOOL, "{}"), reply("Sorry, here: the lake path, an hour."), *spares())
        val host = hostOf(rig)
        val id = room(rig)
        val today = java.time.LocalDate.now().toString()
        rig.drive { rig.service.updateConversationState(id) { c -> c.copy(roomConfig = c.roomConfig.copy(spend = RoomSpend(day = today, usd = 5.0))) } }

        rig.send(id, "where should we walk?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Sorry, here: the lake path, an hour." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertTrue("no router call over the cap", rig.provider.routerPrompts.isEmpty())
        assertEquals(listOf(host), answers(live).map { it.speakerId })
        assertEquals("nobody else was asked", listOf(MODEL_ID, MODEL_ID), streamed(rig).map { it.modelId })
        assertTrue("told nobody else will answer", read(asked(rig, MODEL_ID).last(), "nobody else will answer"))
        assertTrue(rig.service.roomPresenceFlow(id).value.budgetStop)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `everyone answers blind, in turn, and a near-copy folds into agrees`() {
        val rig = newRig()
        val first = "Qafqaz Riviera is the best pick, right on the lake."
        rig.provider.script(MODEL_ID, reply(first), *spares())
        rig.provider.script(leonieModel.modelId, reply("Qafqaz Riviera is the best pick, it is right on the lake."), *spares())
        rig.provider.script(rexModel.modelId, reply("Gabala Garden is quieter and cheaper."), *spares())
        val id = room(rig, RoomKind.WORK)

        rig.send(id, "@everyone where should we stay in Gabala?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Gabala Garden is quieter and cheaper." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(listOf(MODEL_ID, leonieModel.modelId, rexModel.modelId), streamed(rig).map { it.modelId })
        assertTrue("nobody read another's answer", streamed(rig).drop(1).none { read(it, first) })
        val folded = live.currentMessages.single { it.speakerId == leonie.id }
        assertEquals("duplicate", folded.turn().reason)
        assertEquals("written blind", true, folded.turn().blind)
        val kept = live.currentMessages.single { it.toText() == first }
        assertEquals(leonie.id.toString(), kept.reactions().single { it.kind == "dup" }.from)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a host that leaves it to the others with a note, and a member who stays quiet, still get him an answer`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, reply("PASS: Rex knows this better"), *spares())
        rig.provider.script(leonieModel.modelId, reply("PASS"), *spares())
        rig.provider.script(rexModel.modelId, reply("The Memmo Alfama, book this week."), *spares())
        val id = room(rig, RoomKind.WORK)

        rig.send(id, "where should we stay in Lisbon?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "The Memmo Alfama, book this week." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(listOf(rex.id), answers(live).map { it.speakerId })
        assertFalse("nothing is kept as a raised hand", live.roomConfig.lastRound?.outcomes.orEmpty().any { it.gist != null })
        assertEquals("the last one answers as the first", "host", answers(live).single().turn().reason)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `just this once lasts one round, even one that did not need it`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, reply("Morning, Sam."), reply("Gabala, by the lake."), *spares())
        rig.provider.script(leonieModel.modelId, reply("Hi Sam."), *spares())
        rig.provider.script(rexModel.modelId, reply("Hey."), *spares())
        val host = hostOf(rig)
        val id = room(rig)

        rig.service.allowRoomOnce(id)
        rig.provider.route("""{"to": [], "everyone": true, "greeting": false}""")
        rig.send(id, "hi there everyone")
        rig.awaitState(id, timeoutMs = 10_000) { c -> answers(c).size == 3 }
        rig.awaitIdle(id)

        val today = java.time.LocalDate.now().toString()
        rig.drive { rig.service.updateConversationState(id) { c -> c.copy(roomConfig = c.roomConfig.copy(spend = RoomSpend(day = today, usd = 5.0))) } }
        rig.send(id, "where should we stay?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Gabala, by the lake." } }
        val live = rig.awaitIdle(id)

        val last = live.currentMessages.takeLastWhile { it.role == MessageRole.ASSISTANT }
        assertEquals("over the cap the host answers alone", listOf(host), last.map { it.speakerId })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
