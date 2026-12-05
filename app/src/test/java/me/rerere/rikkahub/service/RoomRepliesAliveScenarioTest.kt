package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.failMidway
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.think
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/**
 * A3 in the real engine: the host's thinking shows as in a 1:1 chat and is never thrown away (a
 * stop, a pass); a held reply that fails shows the words it wrote, marked failed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomRepliesAliveScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun room(rig: ChatEngineRig, vararg members: Assistant): Uuid {
        val id = rig.newChat()
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(roomMode = RoomMode.OPEN_FLOOR, roomHostId = c.assistantId, participants = members.map { it.id })
            }
            rig.service.persistLiveState(id)
        }
        return id
    }

    private fun Conversation.by(member: Uuid): UIMessage? =
        currentMessages.lastOrNull { it.role == MessageRole.ASSISTANT && it.speakerId == member }

    private fun UIMessage.thought(): String? = parts.filterIsInstance<UIMessagePart.Reasoning>().firstOrNull()?.reasoning

    private fun UIMessage.words(): String = parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    @Test
    fun `the host's thinking shows while it thinks, and a stop keeps it as a stopped card`() {
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        // Paused right after the thinking arrived (chunk 1), before any words.
        rig.provider.script(MODEL_ID, think("Gabala or Sheki? Gabala is closer.", "Gabala Garden, by the lake.", pauseAfterChunk = 1))
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, rex)

        rig.send(id, "Where should we stay?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        val thinking = rig.awaitState(id) { c -> c.by(host)?.thought() != null }.by(host)!!
        assertEquals("Gabala or Sheki? Gabala is closer.", thinking.thought())
        assertEquals("no words yet", "", thinking.words())

        rig.drive { rig.service.stopGeneration(id) }
        val live = rig.awaitIdle(id)
        val card = live.by(host)
        assertNotNull("the thinking stays, as in a 1:1 chat", card)
        assertEquals("Gabala or Sheki? Gabala is closer.", card!!.thought())
        assertNotNull("marked stopped", card.stopReason)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a host that thinks and then passes keeps its thinking, never the pass`() {
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        rig.provider.script(MODEL_ID, think("Nothing worth adding here.", "PASS"))
        val host = rig.settings.settingsFlow.value.assistants.first().id
        val id = room(rig, rex)

        rig.send(id, "Which one would you pick?")
        val live = rig.awaitIdle(id, timeoutMs = 10_000)
        val card = live.by(host)
        assertNotNull("the thinking card stays", card)
        assertEquals("Nothing worth adding here.", card!!.thought())
        assertEquals("the pass never shows", "", card.words())
        assertNotNull("finished", card.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a chime-in that fails mid-reply shows the words it wrote, marked failed`() {
        val rex = Assistant(name = "Rex")
        val rig = ChatEngineRig { s -> s.copy(assistants = s.assistants + rex) }.also { rig = it }
        // A chat room (N4): Rex takes his own turn after the host; his reply then breaks half way.
        rig.provider.script(
            MODEL_ID,
            reply("Try the Memmo Alfama."),
            failMidway("It books out by May, so book this week."),
        )
        val id = room(rig, rex)

        rig.send(id, "Where should we stay in Lisbon?")
        val live = rig.awaitIdle(id, timeoutMs = 10_000)
        val partial = live.by(rex.id)
        assertNotNull("the words it wrote show", partial)
        assertEquals("It books out by May", partial!!.words().trim())
        assertEquals("failed", partial.stopReason)
    }
}
