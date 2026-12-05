package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.AutoCompactionThresholdMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.fail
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
 * Scenario S6 (R2.5): the summary model fails in the middle of a task. Automatic compaction runs
 * after a tool when the context nears its limit; a failed summary used to end the whole turn,
 * after the tool had already run (a send, a write), with an error in place of the answer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatCompactionFailureScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `a failed mid-turn summary does not end the turn`() {
        val runs = mutableListOf<String>()
        val lookup = Tool(
            name = "lookup",
            description = "test tool",
            execute = {
                runs += "lookup"
                listOf(UIMessagePart.Text("x".repeat(8_000)))
            },
        )
        val compressModel = Model(modelId = "rig-compress", displayName = "Summaries")
        val rig = ChatEngineRig(listOf(lookup)) { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + compressModel) },
                compressModelId = compressModel.id,
                enableAutoCompaction = true,
                autoCompactionThresholdMode = AutoCompactionThresholdMode.TOKENS,
                autoCompactionThresholdTokensK = 1,
            )
        }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("c1", "lookup", "{}", usage = TokenUsage(promptTokens = 5_000, completionTokens = 10, totalTokens = 5_010)),
            reply("done"),
        )
        rig.provider.script("rig-compress", fail("summarizer is down"), fail("summarizer is down"))
        // Earlier exchanges for the summary to fold away.
        val history = (1..6).flatMap { i ->
            listOf(
                me.rerere.ai.ui.UIMessage.user("question $i " + "q".repeat(2_000)),
                me.rerere.ai.ui.UIMessage(
                    role = me.rerere.ai.core.MessageRole.ASSISTANT,
                    parts = listOf(UIMessagePart.Text("answer $i " + "a".repeat(2_000))),
                ),
            )
        }
        val id = rig.newChat(history)

        rig.send(id, "look it up")
        // An unknown tool asks first; approving it resumes the turn.
        rig.awaitState(id) { c -> c.currentMessages.flatMap { it.getTools() }.any { it.isPending } }
        rig.drive { rig.service.handleToolApproval(id, "c1", approved = true) }
        rig.awaitState(id, timeoutMs = 15_000) { it.currentMessages.lastOrNull()?.toText()?.endsWith("done") == true }
        rig.awaitIdle(id)

        assertTrue(
            "the summary was attempted; requests: ${rig.provider.requests.map { it.modelId }}",
            rig.provider.requests.any { it.modelId == "rig-compress" },
        )
        assertEquals(listOf("lookup"), runs)
        val last = rig.persisted(id)!!.currentMessages.last()
        assertTrue(last.toText(), last.toText().endsWith("done"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
