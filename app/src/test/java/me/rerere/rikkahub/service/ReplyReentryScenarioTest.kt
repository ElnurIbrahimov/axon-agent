package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.ProviderRetriesExhaustedException
import me.rerere.rikkahub.costguards.BudgetAlertStateStore
import me.rerere.rikkahub.costguards.TokenBudgetTracker
import me.rerere.rikkahub.data.ai.STOP_REASON_CANCELLED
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
 * A turn that writes into a reply it already wrote: the approval resume, a failover, the resume
 * after a dropped connection (the reflection retry is in ForcedStopWrapUpScenarioTest). Each used
 * to hand the reply to a new run that replaced its usage with its own, so the cost of everything
 * before the re-entry vanished from the reply, the chat's cost and the spending caps; and after an
 * approval a Stop left no "cancelled" mark and a dropped connection was not picked up again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReplyReentryScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val before = TokenUsage(promptTokens = 100, completionTokens = 10, totalTokens = 110)
    private val after = TokenUsage(promptTokens = 200, completionTokens = 20, totalTokens = 220)

    /** A tool that asks first (not in the policy tables). */
    private fun note(runs: MutableList<String>) = Tool(
        name = "send_note",
        description = "test tool",
        needsApproval = { true },
        execute = { input ->
            runs += input.toString()
            listOf(UIMessagePart.Text("sent"))
        },
    )

    /** A read-only tool the approval policy runs unasked. */
    private fun timeLookup() = Tool(
        name = "get_time_info",
        description = "time",
        parameters = { InputSchema.Obj(buildJsonObject {}) },
        execute = { listOf(UIMessagePart.Text("""{"time":"12:00"}""")) },
    )

    private fun parkOnApproval(rig: ChatEngineRig): kotlin.uuid.Uuid {
        val id = rig.newChat()
        rig.send(id, "send it")
        rig.awaitState(id) { c -> c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending } }
        rig.awaitIdle(id)
        return id
    }

    @Test
    fun `an approved turn keeps the cost of the part before the approval`() {
        val runs = mutableListOf<String>()
        val rig = ChatEngineRig(listOf(note(runs))).also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", """{"to":"me"}""", usage = before), reply("done", usage = after))
        val id = parkOnApproval(rig)

        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText()?.contains("done") == true }
        rig.awaitIdle(id)

        val reply = rig.persisted(id)!!.currentMessages.last()
        assertEquals("both parts' cost: ${reply.usage}", 30, reply.usage?.completionTokens)
        assertEquals(300, reply.usage?.promptTokens)
        assertEquals("both parts' requests", listOf(10, 20), reply.stepUsages.map { it.completion })
        assertEquals(1, runs.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a stop after an approval marks the reply cancelled, in the chat and on disk`() {
        val runs = mutableListOf<String>()
        val rig = ChatEngineRig(listOf(note(runs))).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "send_note", """{"to":"me"}""", usage = before),
            reply("I sent the note and now", pauseAfterChunk = 1, usage = after),
        )
        val id = parkOnApproval(rig)

        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitGate(rig.provider.gate(MODEL_ID, 2), timeoutMs = 10_000)
        rig.drive { rig.service.stopGeneration(id) }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("in the chat", STOP_REASON_CANCELLED, live.currentMessages.last().stopReason)
        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals("on disk", STOP_REASON_CANCELLED, saved.stopReason)
        assertEquals("the part before the approval keeps its cost", 10, saved.usage?.completionTokens)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a connection dropped after an approval is picked up again`() {
        val runs = mutableListOf<String>()
        val rig = ChatEngineRig(listOf(note(runs))).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "send_note", """{"to":"me"}""", usage = before),
            dropMidway("I sent the note to"),
            reply(" you."),
        )
        val id = parkOnApproval(rig)

        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText()?.endsWith("you.") == true }
        rig.awaitIdle(id)

        assertEquals("the park, the dropped answer, its resume", 3, rig.provider.requests.count { it.modelId == MODEL_ID })
        val reply = rig.persisted(id)!!.currentMessages.last()
        assertEquals(null, reply.stopReason)
        assertTrue(rig.service.errors.value.none { it.conversationId == id })
        assertEquals(1, runs.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private val fallback = Model(modelId = "rig-fallback", displayName = "Fallback", abilities = listOf(ModelAbility.TOOL))
    private val down = ProviderRetriesExhaustedException("gave up", HttpException("unavailable", statusCode = 503))

    private fun withFallback(s: Settings): Settings = s.copy(
        providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + fallback) },
        assistants = s.assistants.map { it.copy(fallbackModelIds = listOf(fallback.id)) },
    )

    @Test
    fun `a failover after a tool round adds the backup's cost to the first model's`() {
        val rig = ChatEngineRig(listOf(timeLookup())) { s -> withFallback(s) }.also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "get_time_info", "{}", usage = before), GatedScriptedProvider.Step.Fail(down))
        rig.provider.script(fallback.modelId, reply("It is 12:00.", usage = after))
        val id = rig.newChat()

        rig.send(id, "what time is it?")
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(listOf(MODEL_ID, MODEL_ID, fallback.modelId), rig.provider.requests.map { it.modelId })
        val reply = rig.persisted(id)!!.currentMessages.last()
        assertTrue(reply.toText(), reply.toText().endsWith("It is 12:00."))
        assertEquals("the tool round's cost and the backup's: ${reply.usage}", 30, reply.usage?.completionTokens)
        assertEquals(listOf(10, 20), reply.stepUsages.map { it.completion })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a stop during the resume after a dropped connection keeps the cost before it`() {
        val rig = ChatEngineRig(listOf(timeLookup())).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "get_time_info", "{}", usage = before),
            dropMidway("It is twelve"),
            reply(" o'clock now", pauseAfterChunk = 1, usage = after),
        )
        val id = rig.newChat()

        rig.send(id, "what time is it?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 3), timeoutMs = 10_000)
        rig.drive { rig.service.stopGeneration(id) }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val reply = live.currentMessages.last()
        assertEquals(MessageRole.ASSISTANT, reply.role)
        assertEquals("in the chat: ${reply.usage}", 10, reply.usage?.completionTokens)
        assertEquals("on disk", 10, rig.persisted(id)!!.currentMessages.last().usage?.completionTokens)
        assertEquals(STOP_REASON_CANCELLED, reply.stopReason)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a failure after an approval marks the reply failed`() {
        val runs = mutableListOf<String>()
        val rig = ChatEngineRig(listOf(note(runs))).also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "send_note", """{"to":"me"}""", usage = before),
            GatedScriptedProvider.Step.Fail(IllegalStateException("the provider refused the request")),
        )
        val id = parkOnApproval(rig)

        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.getTools()?.singleOrNull()?.isExecuted == true }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        // Continue and Retry show under it, in the chat and on disk.
        assertEquals("in the chat", "failed", live.currentMessages.last().stopReason)
        assertEquals("on disk", "failed", rig.persisted(id)!!.currentMessages.last().stopReason)
        assertEquals("the part before the approval keeps its cost", 10, live.currentMessages.last().usage?.completionTokens)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `an approval on a call id the provider used before resumes the reply that waits`() {
        val runs = mutableListOf<String>()
        val rig = ChatEngineRig(listOf(note(runs))).also { rig = it }
        // A provider that numbers its calls per reply: the older reply's executed call has the same id.
        val older = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call-1",
                    toolName = "send_note",
                    input = """{"to":"you"}""",
                    output = listOf(UIMessagePart.Text("sent")),
                ),
                UIMessagePart.Text("Sent it."),
            ),
            usage = TokenUsage(promptTokens = 50, completionTokens = 5, totalTokens = 55),
            stopReason = "max_steps",
        )
        val waiting = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call-1",
                    toolName = "send_note",
                    input = """{"to":"me"}""",
                    approvalState = ToolApprovalState.Pending,
                ),
            ),
            usage = before,
        )
        val id = rig.newChat(listOf(UIMessage.user("send one"), older, UIMessage.user("send another"), waiting))
        rig.provider.script(MODEL_ID, reply("Sent the second and now", pauseAfterChunk = 1, usage = after))

        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        rig.drive { rig.service.stopGeneration(id) }
        val live = rig.awaitIdle(id, timeoutMs = 10_000)

        val messages = live.currentMessages
        assertEquals("the reply that waited is the one stopped", STOP_REASON_CANCELLED, messages.last().stopReason)
        assertEquals("and keeps its cost before the approval", 10, messages.last().usage?.completionTokens)
        assertEquals("the older reply keeps its own mark", "max_steps", messages[1].stopReason)
        assertEquals("and its own cost", 5, messages[1].usage?.completionTokens)
        assertEquals("the waiting call ran", listOf("""{"to":"me"}"""), runs.toList())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the budget alert counts what an approved reply cost before the approval`() {
        val runs = mutableListOf<String>()
        val rig = ChatEngineRig(listOf(note(runs))) { s ->
            s.copy(assistants = s.assistants.map { it.copy(tokenBudgetSoftCap = 250) })
        }.also { rig = it }
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "send_note", """{"to":"me"}""", usage = TokenUsage(promptTokens = 150, completionTokens = 50, totalTokens = 200)),
            reply("done", usage = TokenUsage(promptTokens = 70, completionTokens = 30, totalTokens = 100)),
        )
        val id = parkOnApproval(rig)
        assertEquals("200 of 250: no alert yet", null, BudgetAlertStateStore.lastAnnounced(id.toString()))

        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText()?.contains("done") == true }
        rig.awaitIdle(id)

        // 200 before the approval and 100 after: over the soft cap of 250.
        assertEquals(TokenBudgetTracker.BudgetStatus.WARN, BudgetAlertStateStore.lastAnnounced(id.toString()))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
