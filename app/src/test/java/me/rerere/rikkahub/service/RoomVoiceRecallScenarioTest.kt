package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.room.privateRecallCount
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

/**
 * Rooms v3: a member speaks in its own voice and from what only it remembers. Its request ends
 * with its voice card and lists its own matching memories; its reply records them for the
 * "from Rex's memory" chip.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomVoiceRecallScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `a member's turn carries its voice and its private memory, and its reply records it`() {
        val rex = Assistant(
            name = "Rex",
            roomRole = "budget",
            roomVoice = "blunt numbers guy, short",
            enableMemory = true,
        )
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        // Rex answers; a colleague who reads it after may pass.
        rig.provider.script(MODEL_ID, reply("Plan for 800, not a manat more."), reply("PASS"))
        val id = rig.newChat()
        rig.drive {
            rig.koin.get<MemoryRepository>().addMemory(rex.id.toString(), "Sam's budget for the Gabala trip is 800 AZN")
            rig.service.updateConversationState(id) { c ->
                c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = listOf(rex.id))
            }
            rig.service.persistLiveState(id)
        }

        rig.send(id, "@Rex what budget should we plan for the Gabala trip?")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.toText() == "Plan for 800, not a manat more." } }
        val live = rig.awaitIdle(id)

        val sent = rig.provider.requests.joinToString("\n---\n") { request -> request.messages.joinToString("\n") { it.toText() } }
        assertTrue(sent, sent.contains("that the others don't:\n- Sam's budget for the Gabala trip is 800 AZN"))
        assertTrue(sent, sent.contains("How you talk here: blunt numbers guy, short."))
        val answer = live.currentMessages.single { it.role == MessageRole.ASSISTANT && it.toText() == "Plan for 800, not a manat more." }
        assertEquals(1, privateRecallCount(answer))
    }
}
