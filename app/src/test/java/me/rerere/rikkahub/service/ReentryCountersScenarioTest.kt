package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.ProviderRetriesExhaustedException
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.dropMidway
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
 * A turn's retries (the failover to a fallback model, the resume after a dropped connection, the
 * reflection retry, the context-limit retry) each re-enter the turn. A re-entry that left out
 * another's state reset it: the resume went back to the first model of the chain, so A down -> B
 * -> B drops -> resume on A -> failover to B ... was bounded only by the turn's time limit, and the
 * failover dropped the reflection retry's short step limit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReentryCountersScenarioTest {

    private var rig: ChatEngineRig? = null
    private val stepsBefore = ToolRuntimeLimits.maxToolSteps

    @After
    fun tearDown() {
        ToolRuntimeLimits.maxToolSteps = stepsBefore
        rig?.close()
    }

    private val fallback = Model(modelId = "rig-fallback", displayName = "Fallback", abilities = listOf(ModelAbility.TOOL))
    private val down = ProviderRetriesExhaustedException("gave up", HttpException("unavailable", statusCode = 503))

    private fun withFallback(s: Settings): Settings = s.copy(
        providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + fallback) },
        assistants = s.assistants.map { it.copy(fallbackModelIds = listOf(fallback.id)) },
    )

    /** A read-only tool the approval policy runs unasked; [runs] records each call's input. */
    private fun timeLookup(runs: MutableList<String>) = Tool(
        name = "get_time_info",
        description = "time",
        parameters = { InputSchema.Obj(buildJsonObject {}) },
        execute = { input ->
            runs += input.toString()
            listOf(UIMessagePart.Text("""{"time":"12:00"}"""))
        },
    )

    private val question = UIMessage.user("question one")
    private val answer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("answer one")))
    private val ask = UIMessage.user("what time is it?")
    private val oldAnswer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("the old answer")))
    private val later = UIMessage.user("question three")
    private val laterAnswer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("answer three")))

    @Test
    fun `a resume after a failover stays on the fallback model`() {
        val rig = ChatEngineRig { s -> withFallback(s) }.also { rig = it }
        rig.provider.script(MODEL_ID, GatedScriptedProvider.Step.Fail(down))
        rig.provider.script(fallback.modelId, dropMidway("Hello world"), reply(" world"))
        val id = rig.newChat()

        rig.send(id, "hi")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(
            "down, then the fallback, then the fallback again for the resume",
            listOf(MODEL_ID, fallback.modelId, fallback.modelId),
            rig.provider.requests.map { it.modelId },
        )
        assertEquals("Hello world", rig.persisted(id)!!.currentMessages.last().toText())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a reflection retry that fails over keeps its short step limit`() {
        // One step for a first try, so the turn stops at once and reflects; the reflection retry
        // then gets its own 12 steps, which the backup model must keep.
        ToolRuntimeLimits.maxToolSteps = 1
        val runs = mutableListOf<String>()
        val rig = ChatEngineRig(listOf(timeLookup(runs))) { s -> withFallback(s) }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_time_info", "{}"),
            // The reflection (no fast model set, so the chat model) finds a way on.
            reply("GUIDANCE: check both offices, then answer."),
            // The reflection retry's first request: the model is down.
            GatedScriptedProvider.Step.Fail(down),
        )
        rig.provider.script(
            fallback.modelId,
            toolCall("call-2", "get_time_info", """{"office":"north"}"""),
            toolCall("call-3", "get_time_info", """{"office":"south"}"""),
            reply("It is 12:00 in both offices."),
        )
        val id = rig.newChat()

        rig.send(id, "what time is it at both offices?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(
            "two tool steps and the answer on the backup: the reflection retry's limit came along",
            3,
            rig.provider.requests.count { it.modelId == fallback.modelId },
        )
        assertEquals("every call ran once", 3, runs.size)
        val last = rig.persisted(id)!!.currentMessages.last()
        assertTrue("the reply ends with the answer: ${last.parts}", last.toText().endsWith("It is 12:00 in both offices."))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a too-long request is summarised once and retried once, then shows the error`() {
        val compressModel = Model(modelId = "rig-compress", displayName = "Summaries")
        val rig = ChatEngineRig { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + compressModel) },
                compressModelId = compressModel.id,
                enableAutoCompaction = true,
            )
        }.also { rig = it }
        val tooLong = IllegalStateException("This model's maximum context length is 8192 tokens")
        rig.provider.script(MODEL_ID, GatedScriptedProvider.Step.Fail(tooLong), GatedScriptedProvider.Step.Fail(tooLong))
        rig.provider.script(compressModel.modelId, reply("Sam and Dana planned a picnic."))
        val id = rig.newChat(listOf(question, answer, ask, oldAnswer))

        rig.send(id, "and the weather?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(
            "refused, one summary, one retry, and no second summary",
            listOf(MODEL_ID, compressModel.modelId, MODEL_ID),
            rig.provider.requests.map { it.modelId },
        )
        assertTrue(
            "the retry is sent from the summary",
            rig.provider.requests.last().messages.any { it.toText().contains("Sam and Dana planned a picnic.") },
        )
        val cards = rig.service.errors.value.filter { it.conversationId == id }
        assertTrue(
            "the second refusal shows its error: ${cards.map { it.error }}",
            cards.any { card ->
                generateSequence(card.error) { it.cause }.any { it.message.orEmpty().contains("maximum context length") }
            },
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a regenerate that fails over after a tool step carries on in the same new version`() {
        val runs = mutableListOf<String>()
        val rig = ChatEngineRig(listOf(timeLookup(runs))) { s -> withFallback(s) }.also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "get_time_info", "{}"), GatedScriptedProvider.Step.Fail(down))
        rig.provider.script(fallback.modelId, reply("It is 12:00."))
        val id = rig.newChat(listOf(question, answer, ask, oldAnswer, later, laterAnswer))
        // Held open as the chat screen holds it: an idle session is dropped from memory, and a
        // read after that would see a fresh, empty one.
        rig.service.getOrCreateSession(id).acquire()

        rig.service.regenerateAtMessage(id, oldAnswer)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText()?.endsWith("It is 12:00.") == true }
        val live = rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals(listOf(MODEL_ID, MODEL_ID, fallback.modelId), rig.provider.requests.map { it.modelId })
        assertTrue(
            "the backup's request holds the attempt's tool result",
            rig.provider.requests.last().messages.any { m ->
                m.parts.any { it is UIMessagePart.Tool && it.toolCallId == "call-1" }
            },
        )
        assertEquals("the tool ran once", 1, runs.size)
        assertEquals("the chat ends at the new reply", 4, live.messageNodes.size)
        assertEquals("one new version, not two", 2, live.messageNodes[3].messages.size)
        assertEquals("the old answer", live.messageNodes[3].messages.first().toText())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a stop while the backup writes a regenerate's new version marks it stopped`() {
        val runs = mutableListOf<String>()
        val rig = ChatEngineRig(listOf(timeLookup(runs))) { s -> withFallback(s) }.also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "get_time_info", "{}"), GatedScriptedProvider.Step.Fail(down))
        rig.provider.script(fallback.modelId, reply("It is 12:00.", pauseAfterChunk = 1))
        val id = rig.newChat(listOf(question, answer, ask, oldAnswer, later, laterAnswer))
        rig.service.getOrCreateSession(id).acquire()

        rig.service.regenerateAtMessage(id, oldAnswer)
        rig.awaitGate(rig.provider.gate(fallback.modelId, 1), timeoutMs = 20_000)
        rig.drive { rig.service.stopGeneration(id) }
        val live = rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals(
            "a stopped reply keeps its Continue chip",
            me.rerere.rikkahub.data.ai.STOP_REASON_CANCELLED,
            live.currentMessages.last().stopReason,
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a regenerate stopped at the step limit retries in the same new version`() {
        ToolRuntimeLimits.maxToolSteps = 1
        val runs = mutableListOf<String>()
        val rig = ChatEngineRig(listOf(timeLookup(runs))).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_time_info", "{}"),
            reply("GUIDANCE: answer from the time you have."),
            reply("It is 12:00."),
        )
        val id = rig.newChat(listOf(question, answer, ask, oldAnswer, later, laterAnswer))

        rig.service.regenerateAtMessage(id, oldAnswer)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText()?.endsWith("It is 12:00.") == true }
        val live = rig.awaitIdle(id, timeoutMs = 20_000)

        assertEquals(
            "the tool step, one reflection, the retry",
            listOf(true, false, true),
            rig.provider.requests.map { it.streamed },
        )
        assertTrue(
            "the retry carries on from the tool's result",
            rig.provider.requests.last().messages.any { m ->
                m.parts.any { it is UIMessagePart.Tool && it.toolCallId == "call-1" }
            },
        )
        assertEquals("the tool ran once", 1, runs.size)
        assertEquals("the chat ends at the new reply", 4, live.messageNodes.size)
        assertEquals("one new version, not two", 2, live.messageNodes[3].messages.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
