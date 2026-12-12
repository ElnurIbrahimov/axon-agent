package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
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

/**
 * Regenerate (or Retry) in a long chat whose request the model refuses as too long. A normal
 * message summarises the older part and tries again; a regenerate used to end in the error card
 * instead. Its summary must stop before the reply being replaced, and the retry must still
 * replace that reply rather than add a second answer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RegenerateContextRetryScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val compressModel = Model(modelId = "rig-compress", displayName = "Summaries")
    private val tooLong = IllegalStateException("This model's maximum context length is 8192 tokens")
    private val summary = "Sam asked Dana about the picnic."

    private val question = UIMessage.user("question one")
    private val answer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("answer one")))
    private val ask = UIMessage.user("what time is it?")
    private val oldAnswer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("the old answer")))
    private val later = UIMessage.user("question three")
    private val laterAnswer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("answer three")))

    private fun summarisingRig(tools: List<Tool> = emptyList()) = ChatEngineRig(tools) { s ->
        s.copy(
            providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + compressModel) },
            compressModelId = compressModel.id,
            enableAutoCompaction = true,
        )
    }.also { rig = it }

    @Test
    fun `a regenerate refused as too long is summarised up to the reply it replaces and retried`() {
        val rig = summarisingRig()
        rig.provider.script(MODEL_ID, GatedScriptedProvider.Step.Fail(tooLong), reply("a fresh answer"))
        rig.provider.script(compressModel.modelId, reply(summary))
        val id = rig.newChat(listOf(question, answer, ask, oldAnswer, later, laterAnswer))

        rig.service.regenerateAtMessage(id, oldAnswer)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText() == "a fresh answer" }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(
            "refused, one summary, one retry",
            listOf(MODEL_ID, compressModel.modelId, MODEL_ID),
            rig.provider.requests.map { it.modelId },
        )
        val summarised = rig.provider.requests.single { it.modelId == compressModel.modelId }
            .messages.joinToString("\n") { it.toText() }
        assertTrue("the summary covers the older part: $summarised", summarised.contains("answer one"))
        assertFalse("the reply being replaced is not summarised", summarised.contains("the old answer"))
        assertFalse("nor what came after it", summarised.contains("question three"))
        val retried = rig.provider.requests.last().messages.joinToString("\n") { it.toText() }
        assertTrue("the retry is sent from the summary: $retried", retried.contains(summary))
        assertFalse("without the reply it replaces", retried.contains("the old answer"))
        assertEquals(
            "the new answer replaced the old one in place",
            listOf("question one", "answer one", "what time is it?", "a fresh answer"),
            live.currentMessages.map { it.toText().trim() },
        )
        assertEquals(
            "one new version, the old one kept",
            listOf("the old answer", "a fresh answer"),
            live.messageNodes[3].messages.map { it.toText() },
        )
        assertTrue(rig.service.errors.value.none { it.conversationId == id })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a regenerate refused as too long after a tool step is summarised and carries on in the same reply`() {
        val runs = mutableListOf<String>()
        val lookup = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = {
                runs += "get_time_info"
                listOf(UIMessagePart.Text("""{"time":"12:00"}"""))
            },
        )
        val rig = summarisingRig(listOf(lookup))
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_time_info", "{}"),
            GatedScriptedProvider.Step.Fail(tooLong),
            reply("It is 12:00."),
        )
        rig.provider.script(compressModel.modelId, reply(summary))
        val id = rig.newChat(listOf(question, answer, ask, oldAnswer, later, laterAnswer))

        rig.service.regenerateAtMessage(id, oldAnswer)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText()?.endsWith("It is 12:00.") == true }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(
            "the tool step, the refused step, one summary, one retry",
            listOf(MODEL_ID, MODEL_ID, compressModel.modelId, MODEL_ID),
            rig.provider.requests.map { it.modelId },
        )
        assertTrue(
            "the retry carries on from the tool's result",
            rig.provider.requests.last().messages.any { m ->
                m.parts.any { it is UIMessagePart.Tool && it.toolCallId == "call-1" }
            },
        )
        assertEquals("the tool ran once", listOf("get_time_info"), runs)
        assertEquals("the chat ends at the new reply", 4, live.messageNodes.size)
        assertEquals("one new version, the old one kept", 2, live.messageNodes[3].messages.size)
        assertEquals("the old answer", live.messageNodes[3].messages.first().toText())
        assertTrue(rig.service.errors.value.none { it.conversationId == id })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
