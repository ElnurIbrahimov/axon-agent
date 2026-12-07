package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.MemoryRepository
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

/** N3 in the real engine: a room he chats in is a group chat; a room for work keeps its machinery. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomSocialScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun room(rig: ChatEngineRig, purpose: String, vararg members: Assistant, kind: RoomKind? = null): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = members.map { it.id },
                    roomConfig = c.roomConfig.copy(purpose = purpose, kind = kind),
                )
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    /** The room's router reads his next message as a hello to the group. */
    private fun hello(rig: ChatEngineRig) = rig.provider.route("""{"to": [], "everyone": false, "greeting": true}""")

    private fun firstTurn(rig: ChatEngineRig, id: Uuid, text: String, answer: String): me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Recorded {
        rig.send(id, text)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == answer } }
        rig.awaitIdle(id, timeoutMs = 10_000)
        return rig.provider.requests.first { it.streamed }
    }

    private fun spares(n: Int = 10) = Array(n) { reply("[]") }

    @Test
    fun `a finished round is saved without the interrupted mark`() {
        val leonie = Assistant(name = "Leonie")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Hey you!"), reply("Hi Sam!"), *spares())
        val id = room(rig, "", leonie)
        hello(rig)

        rig.send(id, "hey")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.count { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() } == 2 }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val saved = rig.persisted(id)!!.currentMessages.filter { it.role == MessageRole.ASSISTANT }
        assertEquals(2, saved.count { it.toText().isNotBlank() })
        assertTrue(saved.map { it.toText() to it.stopReason }.toString(), saved.all { it.stopReason == null })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a room with no purpose talks as a group chat, with no board tools`() {
        val leonie = Assistant(name = "Leonie")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Hey you!"), *spares())
        val id = room(rig, "", leonie)
        hello(rig)

        val turn = firstTurn(rig, id, "hey", "Hey you!")

        val all = turn.messages.joinToString("\n") { it.toText() }
        assertTrue(all, all.contains("## Group chat"))
        assertTrue(all, all.contains("Your character comes first"))
        assertFalse(all, all.contains("one of the AI agents"))
        assertFalse(all, all.contains("from=\"Owner\""))
        assertTrue(all, all.contains("call him \"you\""))
        // No board tools; only the way to stay quiet, which every turn of a room with company carries.
        assertEquals(turn.toolNames.toString(), listOf("room_pass"), turn.toolNames.filter { it.startsWith("room_") })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a room he made for work keeps the work rules and the board tools`() {
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Start with flights."), *spares())
        val id = room(rig, "plan the Lisbon trip", rex, kind = RoomKind.WORK)

        val turn = firstTurn(rig, id, "where do we start?", "Start with flights.")

        val all = turn.messages.joinToString("\n") { it.toText() }
        assertTrue(all, all.contains("## Room"))
        assertTrue(turn.toolNames.toString(), "room_task" in turn.toolNames)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a worker's result goes back to the member that sent it, not to him`() {
        val leonie = Assistant(name = "Leonie")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("It found three flights under 200."), *spares())
        val id = room(rig, "", leonie)
        val result = UIMessagePart.SubAgentResult(
            runId = "run-1",
            label = "flights",
            status = "SUCCEEDED",
            result = "found 3 flights under 200",
            requester = leonie.id.toString(),
        )

        rig.drive { rig.service.sendMessage(id, listOf(result)) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "It found three flights under 200." } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val answer = rig.service.getConversationFlow(id).value.currentMessages.single { it.toText() == "It found three flights under 200." }
        assertEquals("Leonie sent the helper, so Leonie answers", leonie.id, answer.speakerId)
        val streamed = rig.provider.requests.filter { it.streamed }
        assertEquals(1, streamed.size)
        val all = streamed.single().messages.joinToString("\n") { it.toText() }
        assertTrue(all, all.contains("Stay in character as Leonie."))
        assertTrue(all, all.contains("The helper you sent off came back"))
        rig.provider.requests.forEach { request ->
            request.messages.filter { it.toText().contains("found 3 flights under 200") }.forEach { m ->
                assertFalse("the result is the app's, never his: ${m.toText()}", m.toText().contains("<msg from="))
            }
        }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `in a one-at-a-time room a worker's result also goes back to the member that sent it`() {
        val leonie = Assistant(name = "Leonie")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("It found three flights under 200."), *spares())
        val id = room(rig, "", leonie)
        rig.drive {
            rig.service.updateConversationState(id) { c -> c.copy(roomConfig = c.roomConfig.copy(parallel = false)) }
            rig.service.persistLiveState(id)
        }
        val result = UIMessagePart.SubAgentResult(
            runId = "run-1", label = "flights", status = "SUCCEEDED", result = "found 3 flights under 200", requester = leonie.id.toString(),
        )

        rig.drive { rig.service.sendMessage(id, listOf(result)) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "It found three flights under 200." } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val answers = rig.service.getConversationFlow(id).value.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        assertEquals("only Leonie answers", listOf(leonie.id), answers.map { it.speakerId })
        val all = rig.provider.requests.single { it.streamed }.messages.joinToString("\n") { it.toText() }
        assertTrue(all, all.contains("Stay in character as Leonie."))
        assertTrue(all, all.contains("The helper you sent off came back"))
        assertFalse(all, all.contains("just wrote to the group"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `his message shows at once even while a helper's result waits its turn`() {
        val leonie = Assistant(name = "Leonie")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        rig.provider.script(MODEL_ID, reply("Hey you!", pauseAfterChunk = 1), *Array(14) { reply("Sure.") })
        val id = room(rig, "", leonie)
        val result = UIMessagePart.SubAgentResult(runId = "run-1", label = "flights", status = "SUCCEEDED", requester = leonie.id.toString())
        hello(rig)

        rig.send(id, "hey")
        // The host is half way through its hello; Leonie's turn comes after it.
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        rig.drive { rig.service.sendMessage(id, listOf(result)) }
        assertEquals("the result waits in the queue", 1, rig.service.getMessageQueueFlow(id).value.messages.size)
        rig.send(id, "so?")

        assertTrue(
            "his message is in the chat at once",
            rig.service.getConversationFlow(id).value.currentMessages.any { it.role == MessageRole.USER && it.toText() == "so?" },
        )
        assertTrue(rig.service.getMessageQueueFlow(id).value.messages.none { m -> m.parts.any { it is UIMessagePart.Text } })
        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitIdle(id, timeoutMs = 15_000)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a whisper right after a hello lets everyone answer the hello first`() {
        val leonie = Assistant(name = "Leonie")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        val whispered = "No, just tired tonight."
        // Each says hi in turn; the host has shown nothing when he whispers; every later reply is the same.
        rig.provider.script(MODEL_ID, reply("Hey you!", pauseAfterChunk = 0), reply("Hi Sam!", pauseAfterChunk = 0), *Array(14) { reply(whispered) })
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, "", leonie)
        hello(rig)

        rig.send(id, "hey")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        rig.drive {
            rig.service.sendMessage(id, listOf(UIMessagePart.Text("is the host upset?")), replyTo = leonie.id, whisper = true)
        }
        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitGate(rig.provider.gate(MODEL_ID, 2), timeoutMs = 10_000)
        rig.provider.gate(MODEL_ID, 2).release()
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.speakerId == leonie.id && it.toText() == whispered } }
        val live = rig.awaitIdle(id, timeoutMs = 15_000)

        assertFalse("nobody's hello was dropped", rig.provider.cancelled.any { it == "$MODEL_ID#1" || it == "$MODEL_ID#2" })
        val answers = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
        val hellos = answers.filter { it.toText() == "Hey you!" || it.toText() == "Hi Sam!" }
        assertEquals("both said hi back", setOf(host, leonie.id), hellos.mapNotNull { it.speakerId }.toSet())
        val whisperRound = answers.filter { it.toText() == whispered }
        assertEquals("then only Leonie answers the whisper, once", listOf(leonie.id), whisperRound.map { it.speakerId })
        val lastRound = rig.provider.requests.last { r -> r.streamed && r.messages.any { it.toText().contains("Stay in character as Leonie.") } }
        val herLast = lastRound.messages.joinToString("\n") { it.toText() }
        assertTrue("her whisper turn came after the hellos", herLast.contains("whispered this to you"))
        assertTrue("her whisper turn sees the round's replies: $herLast", herLast.contains("Hey you!") && herLast.contains("Hi Sam!"))
        val whisper = live.currentMessages.indexOfFirst { it.toText() == "is the host upset?" }
        assertTrue("the whisper sits below the hellos", live.currentMessages.take(whisper).count { it.toText() in setOf("Hey you!", "Hi Sam!") } == 2)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a whisper while the lead writes never reaches the round's other turns`() {
        val leonie = Assistant(name = "Leonie")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        val secret = "act surprised, she doesn't know yet"
        // The host leads and waits half written; every later reply is the same.
        rig.provider.script(MODEL_ID, reply("No way, congrats!! Which one?", pauseAfterChunk = 1), *Array(14) { reply("Oh wow, well done!") })
        val id = room(rig, "", leonie)

        rig.send(id, "I got the job!")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        rig.drive { rig.service.sendMessage(id, listOf(UIMessagePart.Text(secret)), replyTo = leonie.id, whisper = true) }
        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == secret } }
        rig.awaitIdle(id, timeoutMs = 15_000)

        val seen = rig.provider.requests.filter { r -> r.messages.any { it.toText().contains(secret) } }
        assertTrue("the whisper round ran", seen.isNotEmpty())
        seen.forEach { r ->
            val cue = r.messages.joinToString("\n") { it.toText() }.substringAfterLast("## Your turn")
            assertTrue("only the whisper round sees the whisper: $cue", cue.contains("whispered this to you"))
        }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a member's spend counts the moment it finishes`() {
        // The round's spend was added only when the whole round ended, so while a member was still
        // writing (or after a process death mid-round) the others' cost was missing from the cap.
        val junoModel = me.rerere.ai.provider.Model(modelId = "rig-juno", displayName = "Juno model")
        val juno = Assistant(name = "Juno", chatModelId = junoModel.id)
        val rig = ChatEngineRig { s ->
            s.copy(
                providers = s.providers.map { p -> (p as me.rerere.ai.provider.ProviderSetting.OpenAI).copy(models = p.models + junoModel) },
                assistants = s.assistants + juno,
            )
        }.also { rig = it }
        val hostUsage = me.rerere.ai.core.TokenUsage(promptTokens = 200, completionTokens = 20)
        val junoUsage = me.rerere.ai.core.TokenUsage(promptTokens = 3_000, completionTokens = 300)
        rig.provider.script(MODEL_ID, reply("Hey there!", usage = hostUsage), *spares())
        rig.provider.script(junoModel.modelId, reply("Hi from Juno!", pauseAfterChunk = 0, usage = junoUsage), *spares())
        val id = room(rig, "", juno)
        hello(rig)

        rig.send(id, "hey")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Hey there!" } }
        rig.awaitGate(rig.provider.gate(junoModel.modelId, 1), timeoutMs = 10_000)
        // The host is done and Juno is still writing: the host's tokens already count.
        val during = rig.awaitState(id, timeoutMs = 10_000) { c -> c.roomConfig.spend.tokens > 0 }
        assertEquals(220L, during.roomConfig.spend.tokens)

        rig.provider.gate(junoModel.modelId, 1).release()
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Hi from Juno!" } }
        val after = rig.awaitIdle(id, timeoutMs = 10_000)
        assertEquals("each member's turn counted once", 220L + 3_300L, after.roomConfig.spend.tokens)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `only the unpriced member's own tokens count toward the token allowance`() {
        // One reply from a model with no price used to put every turn's tokens under the 400k test,
        // so a priced host's busy day could lock the room although almost nothing was spent.
        val junoModel = me.rerere.ai.provider.Model(modelId = "rig-juno", displayName = "Juno model")
        val juno = Assistant(name = "Juno", chatModelId = junoModel.id)
        val rig = ChatEngineRig { s ->
            s.copy(
                providers = s.providers.map { p ->
                    val openAi = p as me.rerere.ai.provider.ProviderSetting.OpenAI
                    val priced = openAi.models.map { m ->
                        if (m.modelId == MODEL_ID) m.copy(pricePromptPerToken = 0.000001, priceCompletionPerToken = 0.000002) else m
                    }
                    openAi.copy(models = priced + junoModel)
                },
                assistants = s.assistants + juno,
            )
        }.also { rig = it }
        val hostUsage = me.rerere.ai.core.TokenUsage(promptTokens = 200, completionTokens = 20)
        val junoUsage = me.rerere.ai.core.TokenUsage(promptTokens = 3_000, completionTokens = 300)
        rig.provider.script(MODEL_ID, reply("Hey there!", usage = hostUsage), *spares())
        rig.provider.script(junoModel.modelId, reply("Hi from Juno!", usage = junoUsage), *spares())
        val id = room(rig, "", juno)
        hello(rig)

        rig.send(id, "hey")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Hi from Juno!" } }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.roomConfig.spend.tokens >= 220L + 3_300L }
        val after = rig.awaitIdle(id, timeoutMs = 10_000)

        val spend = after.roomConfig.spend
        assertEquals("every turn stays in the day's record", 220L + 3_300L, spend.tokens)
        assertEquals("only Juno's reply counts toward the allowance", 3_300L, spend.unpricedTokens)
        assertTrue("the host's reply is priced", spend.usd > 0.0)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `with no nickname the room calls him by the name his profile uses`() {
        val leonie = Assistant(name = "Leonie")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + leonie) }.also { rig = it }
        rig.drive {
            rig.koin.get<MemoryRepository>().setUserProfile(MemoryRepository.GLOBAL_MEMORY_ID, "Sam is a chef in Lisbon.")
        }
        rig.provider.script(MODEL_ID, reply("Hey Sam!"), *spares())
        val id = room(rig, "", leonie)
        hello(rig)

        firstTurn(rig, id, "hey", "Hey Sam!")
        // A hello wakes both, in turn: the host's own turn is the one that names Leonie.
        val turn = rig.provider.requests.filter { it.streamed }.first { r -> r.messages.none { it.toText().contains("Stay in character as Leonie.") } }

        val all = turn.messages.joinToString("\n") { it.toText() }
        assertTrue(all, all.contains("<msg from=\"Sam\">"))
        assertTrue(all, all.contains("in a group chat with Sam and Leonie"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
