package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R3.2: every new generation cancels the previous turn's background work. Only send, regenerate
 * and continue did; an approval resuming the turn (and a room round) left a title or extraction
 * job reading the conversation, working on, and saving over the turn in progress.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatAuxCancelScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `approving a parked tool cancels the background title job`() {
        val tool = Tool(
            name = "send_note",
            description = "test tool",
            needsApproval = { true },
            execute = { listOf(UIMessagePart.Text("sent")) },
        )
        val fast = Model(modelId = "rig-fast", displayName = "Fast")
        val rig = ChatEngineRig(listOf(tool)) { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + fast) },
                fastModelId = fast.id,
            )
        }.also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("c1", "send_note", "{}"), reply("done", pauseAfterChunk = 1))
        // The chat's title is written when the turn parks for the approval, and hangs.
        rig.provider.script("rig-fast", reply("A title", pauseAfterChunk = 0), reply("A title"), reply("A title"))
        val id = rig.newChat()

        rig.send(id, "send the note")
        rig.awaitState(id) { c -> c.currentMessages.flatMap { it.getTools() }.any { it.isPending } }
        rig.awaitGate(rig.provider.gate("rig-fast", 1))

        rig.drive { rig.service.handleToolApproval(id, "c1", approved = true) }
        // The resumed turn is writing its answer: the old title job must be gone by now (once
        // the turn ends a new title job replaces it anyway, which would hide the race).
        rig.awaitGate(rig.provider.gate(MODEL_ID, 2))
        assertTrue("the parked turn's title job is still running", "rig-fast#1" in rig.provider.cancelled)

        rig.provider.gate(MODEL_ID, 2).release()
        rig.awaitIdle(id)
        assertEquals(emptyList<Throwable>(), rig.uncaught.toList())
    }
}
