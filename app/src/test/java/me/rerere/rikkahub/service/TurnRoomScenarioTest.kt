package me.rerere.rikkahub.service

import android.app.Application
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.rikkahub.data.ai.tools.DeviceLock
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.RoomOutputCap
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What a member's own turn does in a room, apart from who speaks when (RoomInTurnScenarioTest): side
 * talk is kept short, what the app remembers about him is known to all, a request too long for one
 * member is summed up and sent again without a card, and the phone is free after it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnRoomScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        DeviceLock.holder.value?.let { DeviceLock.release(it.key) }
        rig?.close()
    }

    private val leonieModel = Model(modelId = "rig-leonie", displayName = "Leonie model")
    private val rexModel = Model(modelId = "rig-rex", displayName = "Rex model")
    private val summaries = Model(modelId = "rig-compress", displayName = "Summaries")
    private val leonie = Assistant(name = "Leonie", chatModelId = leonieModel.id, enableMemory = true)
    private val rex = Assistant(name = "Rex", chatModelId = rexModel.id, enableMemory = true)
    private val tooLong = IllegalStateException("This model's maximum context length is 8192 tokens")

    private fun newRig() = ChatEngineRig { s ->
        s.copy(
            providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + leonieModel + rexModel + summaries) },
            compressModelId = summaries.id,
            enableAutoCompaction = true,
            assistants = s.assistants + leonie + rex,
        )
    }.also { rig = it }

    /** The host (the rig's own assistant, on the rig model), Leonie and Rex, in a chat room. */
    private fun ChatEngineRig.room(history: List<UIMessage> = emptyList()): Uuid {
        val id = newChat(history)
        drive {
            service.updateConversationState(id) { c ->
                c.copy(
                    title = "Weekend",
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(leonie.id, rex.id),
                    roomConfig = c.roomConfig.copy(kind = RoomKind.SOCIAL),
                )
            }
            service.persistLiveState(id)
        }
        return id
    }

    private fun spares() = Array(6) { reply("{}") }

    private fun ChatEngineRig.asked(model: String): List<GatedScriptedProvider.Recorded> =
        provider.requests.filter { it.streamed && it.modelId == model }

    private fun GatedScriptedProvider.Recorded.text(): String = messages.joinToString("\n") { it.toText() }

    private fun ChatEngineRig.cards(id: Uuid): List<ChatError> = service.errors.value.filter { it.conversationId == id }

    @Test
    fun `a chime-in gets a small answer, the one who leads its own`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, reply("The lake hotel."), *spares())
        rig.provider.script(leonieModel.modelId, reply("It has a sauna."), *spares())
        rig.provider.script(rexModel.modelId, reply("Book it before Friday."), *spares())
        val id = rig.room()

        rig.send(id, "where should we stay?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Book it before Friday." } }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val reasons = live.currentMessages.filter { it.role == MessageRole.ASSISTANT && it.toText().isNotBlank() }
            .map { reply -> reply.annotations.filterIsInstance<UIMessageAnnotation.RoomTurn>().single().reason }
        assertEquals("the host leads, both others chime in", listOf("host", "chime", "chime"), reasons)
        assertNull("the host has no limit but its own", rig.asked(MODEL_ID).single().maxTokens)
        assertEquals(RoomOutputCap.CHAT_TOKENS, rig.asked(leonieModel.modelId).single().maxTokens)
        assertEquals(RoomOutputCap.CHAT_TOKENS, rig.asked(rexModel.modelId).single().maxTokens)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `every member knows what the app remembers about him`() {
        val rig = newRig()
        rig.provider.script(leonieModel.modelId, reply("Rice with herbs."), *spares())
        rig.provider.script(rexModel.modelId, reply("And a soup."), *spares())
        val id = rig.room()
        rig.drive { rig.koin.get<MemoryRepository>().addMemory(MemoryRepository.GLOBAL_MEMORY_ID, "Sam is allergic to peanuts") }

        rig.send(id, "@Leonie @Rex what should we cook for Sam?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "And a soup." } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        listOf(leonieModel, rexModel).forEach { model ->
            val sent = rig.asked(model.modelId).single().text()
            assertTrue("${model.displayName} was told: $sent", sent.contains("Sam is allergic to peanuts"))
        }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private fun history() = (1..3).flatMap { i -> listOf(UIMessage.user("question $i"), UIMessage.assistant("answer $i")) }

    @Test
    fun `a request too long for a member is summed up and sent again, with no card in between`() {
        val rig = newRig()
        rig.provider.script(rexModel.modelId, GatedScriptedProvider.Step.Fail(tooLong), reply("The 9:40."), *spares())
        rig.provider.script(summaries.modelId, *Array(20) { reply("Sam and Dana plan a trip.") })
        val id = rig.room(history())

        rig.send(id, "@Rex which train?")
        rig.awaitState(id, timeoutMs = 20_000) { c -> c.currentMessages.any { it.toText() == "The 9:40." } }
        rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals("refused once, then answered", 2, rig.asked(rexModel.modelId).size)
        assertTrue("from the summary", rig.asked(rexModel.modelId).last().text().contains("Sam and Dana plan a trip."))
        assertEquals("he never saw the refusal", emptyList<String?>(), rig.cards(id).map { it.error.message })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `when the second try is refused too, one card names the member`() {
        val rig = newRig()
        rig.provider.script(rexModel.modelId, GatedScriptedProvider.Step.Fail(tooLong), GatedScriptedProvider.Step.Fail(tooLong))
        rig.provider.script(summaries.modelId, *Array(20) { reply("Sam and Dana plan a trip.") })
        val id = rig.room(history())

        rig.send(id, "@Rex which train?")
        rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals(2, rig.asked(rexModel.modelId).size)
        val card = rig.cards(id).single()
        assertEquals("Rex", card.title)
        assertEquals(tooLong.message, card.error.message)
        assertEquals("with Retry and Switch model", ChatErrorOrigin.REPLY, card.origin)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a member that drove the phone gives it back when its turn ends`() {
        val rig = newRig()
        rig.provider.script(rexModel.modelId, reply("The 9:40."), *spares())
        val id = rig.room()
        // As after a tap of Rex's: every other agent waits until it is given back.
        assertNull(DeviceLock.tryTake(DeviceLock.Holder(DeviceLock.keyOf(id, rex.id), "Rex"), System.currentTimeMillis()))

        rig.send(id, "@Rex which train?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "The 9:40." } }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertNull(DeviceLock.holder.value)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
