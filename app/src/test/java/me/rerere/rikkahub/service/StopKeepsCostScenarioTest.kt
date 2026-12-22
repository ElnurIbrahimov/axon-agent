package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.ai.STOP_REASON_CANCELLED
import me.rerere.rikkahub.data.ai.cost.CostEngine
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import me.rerere.rikkahub.data.datastore.AutoCompactionThresholdMode
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.RoomKind
import me.rerere.rikkahub.room.RoomMode
import me.rerere.rikkahub.subagent.SubAgentBudget
import me.rerere.rikkahub.subagent.SubAgentEngine
import me.rerere.rikkahub.subagent.SubAgentRequest
import me.rerere.rikkahub.subagent.SubAgentStatus
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid

/**
 * What a turn cost stays on its reply however the turn ends. The loop clears the reply's usage
 * before each request, and the running total reached the chat only at the turn's end: a Stop (or a
 * kill) in step 20 saved step 20's cost and forgot the nineteen before it. Every step is also
 * counted once, never twice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StopKeepsCostScenarioTest {

    private var rig: ChatEngineRig? = null
    private val stepsBefore = ToolRuntimeLimits.maxToolSteps

    @After
    fun tearDown() {
        ToolRuntimeLimits.maxToolSteps = stepsBefore
        rig?.close()
    }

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

    /** A tool that asks first (not in the policy tables). */
    private val note = Tool(
        name = "send_note",
        description = "test tool",
        needsApproval = { true },
        execute = { listOf(UIMessagePart.Text("sent")) },
    )

    private fun usage(prompt: Int, out: Int) = TokenUsage(promptTokens = prompt, completionTokens = out, totalTokens = prompt + out)

    private fun step(callId: String, prompt: Int, out: Int) = GatedScriptedProvider.Step.Reply(
        UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = callId, toolName = "get_time_info", input = "{}")),
            usage = usage(prompt, out),
        ),
    )

    /** [text] whose stream breaks right after it reported [usage]. */
    private fun failsAfterUsage(text: String, usage: TokenUsage) = GatedScriptedProvider.Step.Reply(
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)), usage = usage),
        failAfterChunk = USAGE_CHUNK,
    )

    private fun newRig(tools: List<Tool> = listOf(timeLookup(mutableListOf())), configure: (Settings) -> Settings = { it }) =
        ChatEngineRig(tools) { configure(it) }.also { rig = it }

    private fun stopInReply(rig: ChatEngineRig, id: Uuid, replyNo: Int) {
        rig.awaitGate(rig.provider.gate(MODEL_ID, replyNo), timeoutMs = 10_000)
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.last().toText().isNotEmpty() }
        rig.drive { rig.service.stopGeneration(id) }
        rig.awaitIdle(id, timeoutMs = 10_000)
    }

    /** Stops reply [replyNo] once its usage (1,000 prompt tokens, more than the steps before it) is in the chat. */
    private fun stopAfterUsage(rig: ChatEngineRig, id: Uuid, replyNo: Int) {
        rig.awaitGate(rig.provider.gate(MODEL_ID, replyNo), timeoutMs = 10_000)
        rig.awaitState(id, timeoutMs = 10_000) { (it.currentMessages.last().usage?.promptTokens ?: 0) >= 1_000 }
        rig.drive { rig.service.stopGeneration(id) }
        rig.awaitIdle(id, timeoutMs = 10_000)
    }

    private fun saved(rig: ChatEngineRig, id: Uuid): UIMessage = rig.persisted(id)!!.currentMessages.last()

    @Test
    fun `a stop in the third step keeps the cost of the first two`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, step("call-1", 100, 10), step("call-2", 200, 20), reply("It is noon", pauseAfterChunk = 1))
        val id = rig.newChat()
        rig.send(id, "what time is it?")
        stopInReply(rig, id, replyNo = 3)

        val saved = saved(rig, id)
        assertEquals("cancelled", saved.stopReason)
        assertEquals(330, saved.usage?.totalTokens)
        assertEquals(2, saved.stepUsages.size)
        assertEquals("the context meter still reads the last request", 200, saved.usage?.lastRequestPromptTokens)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a stop after the third request reported its usage counts all three once`() {
        val rig = newRig()
        rig.provider.script(
            MODEL_ID,
            step("call-1", 100, 10),
            step("call-2", 200, 20),
            reply("It is noon", pauseAfterChunk = USAGE_CHUNK, usage = usage(1_000, 100)),
        )
        val id = rig.newChat()
        rig.send(id, "what time is it?")
        stopAfterUsage(rig, id, replyNo = 3)

        val saved = saved(rig, id)
        assertEquals(usage(1_300, 130).copy(lastRequestPromptTokens = 1_000), saved.usage)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the cost so far is on disk while the turn still runs`() {
        // What a phone that kills the app mid-turn leaves: the last save made while the reply streamed.
        val rig = newRig()
        rig.provider.script(MODEL_ID, step("call-1", 100, 10), step("call-2", 200, 20), reply("It is noon", pauseAfterChunk = 1))
        val id = rig.newChat()
        rig.send(id, "what time is it?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 3), timeoutMs = 10_000)

        val onDisk = rig.awaitValue(what = { "the streamed text was never saved" }) {
            rig.persisted(id)?.currentMessages?.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT && it.toText().isNotEmpty() }
        }
        assertEquals(330, onDisk.usage?.totalTokens)
        assertEquals(2, onDisk.stepUsages.size)

        rig.provider.gate(MODEL_ID, 3).release()
        rig.awaitIdle(id, timeoutMs = 10_000)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a finished turn counts each step once, and the figure only grows while it runs`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, step("call-1", 100, 10), step("call-2", 200, 20), reply("It is noon", usage = usage(300, 30)))
        val id = rig.newChat()
        val seen = CopyOnWriteArrayList<Int>()
        val watch = rig.scope.launch {
            rig.service.getConversationFlow(id).collect { chat ->
                chat.currentMessages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.usage?.let { seen += it.totalTokens }
            }
        }
        rig.send(id, "what time is it?")
        rig.awaitIdle(id, timeoutMs = 10_000)
        watch.cancel()

        val saved = saved(rig, id)
        assertEquals(usage(600, 60).copy(lastRequestPromptTokens = 300), saved.usage)
        assertEquals(listOf(10, 20, 30), saved.stepUsages.map { it.completion })
        assertEquals("never one step alone, never a step twice: $seen", emptyList<Int>(), seen.filterNot { it in listOf(110, 330, 660) })
        assertEquals("only growing: $seen", seen.sorted(), seen.toList())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a turn that fails in the third step keeps steps one and two, and what the third was billed`() {
        val rig = newRig()
        rig.provider.script(MODEL_ID, step("call-1", 100, 10), step("call-2", 200, 20), GatedScriptedProvider.fail("the provider refused the request"))
        val refused = rig.newChat()
        rig.send(refused, "what time is it?")
        rig.awaitIdle(refused, timeoutMs = 10_000)
        assertEquals(330, saved(rig, refused).usage?.totalTokens)
        assertEquals("failed", saved(rig, refused).stopReason)

        rig.provider.script(MODEL_ID, step("call-3", 100, 10), step("call-4", 200, 20), failsAfterUsage("It is noon", usage(300, 30)))
        val broken = rig.newChat()
        rig.send(broken, "what time is it?")
        rig.awaitIdle(broken, timeoutMs = 10_000)
        assertEquals("the failed request once, not twice", 660, saved(rig, broken).usage?.totalTokens)
        assertEquals(2, saved(rig, broken).stepUsages.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the closing summary after a step limit - stopped, finished or failed - never loses or doubles a cost`() {
        ToolRuntimeLimits.maxToolSteps = 2
        // No reflection pass: the forced stop goes straight to its closing words.
        val rig = newRig { s -> s.copy(enableReflectionRetry = false) }

        rig.provider.script(MODEL_ID, step("call-1", 100, 10), step("call-2", 200, 20), reply("Read the time twice", pauseAfterChunk = 1))
        val stopped = rig.newChat()
        rig.send(stopped, "what time is it?")
        stopInReply(rig, stopped, replyNo = 3)
        assertEquals("stopped in it", 330, saved(rig, stopped).usage?.totalTokens)
        assertEquals("max_steps", saved(rig, stopped).stopReason)

        rig.provider.script(MODEL_ID, step("call-3", 100, 10), step("call-4", 200, 20), reply("Read the time twice", usage = usage(300, 30)))
        val finished = rig.newChat()
        rig.send(finished, "what time is it?")
        rig.awaitIdle(finished, timeoutMs = 10_000)
        assertEquals("finished", 660, saved(rig, finished).usage?.totalTokens)
        assertEquals("max_steps", saved(rig, finished).stopReason)

        rig.provider.script(MODEL_ID, step("call-5", 100, 10), step("call-6", 200, 20), failsAfterUsage("Read the time twice", usage(300, 30)))
        val failed = rig.newChat()
        rig.send(failed, "what time is it?")
        rig.awaitIdle(failed, timeoutMs = 10_000)
        assertEquals("failed after it was billed", 660, saved(rig, failed).usage?.totalTokens)
        assertEquals("max_steps", saved(rig, failed).stopReason)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a look before done that fails is counted once, and the answer stands`() {
        // The answer ends on a tap nobody saw land, so the loop asks for one more look; the look checks
        // the time, and its next request fails after it was billed.
        val tap = Tool(
            name = "flip_switch",
            description = "test tool",
            execute = { listOf(UIMessagePart.Text("""{"success":true,"after":{},"effect":"dispatched"}""")) },
        )
        val rig = newRig(tools = listOf(tap, timeLookup(mutableListOf())))
        rig.provider.script(
            MODEL_ID,
            toolCall("tap-1", "flip_switch", "{}", usage = usage(100, 10)),
            reply("The lamp is on.", usage = usage(200, 20)),
            step("look-1", 300, 30),
            failsAfterUsage("Let me see", usage(400, 40)),
        )
        val id = rig.newChat()
        // No policy row knows the tool, so it would ask; he allowed it in this chat.
        ToolApprovalAllowList.grantForChat(id, "flip_switch")
        try {
            rig.send(id, "turn the lamp on")
            rig.awaitIdle(id, timeoutMs = 10_000)
        } finally {
            ToolApprovalAllowList.clearChat(id)
        }

        assertEquals("the look ran and failed", 4, rig.provider.requests.size)
        val saved = saved(rig, id)
        assertEquals("The lamp is on.", saved.toText().trim())
        assertEquals(usage(1_000, 100).copy(lastRequestPromptTokens = 400), saved.usage)
        assertEquals("the three requests that finished", listOf(10, 20, 30), saved.stepUsages.map { it.completion })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a stop after a compaction in mid-turn keeps the cost of the steps before it, once`() {
        val summaries = Model(modelId = "rig-compress", displayName = "Summaries")
        // Long results over a trigger of 1K tokens: the turn is compacted after its steps.
        val lookup = timeLookup(mutableListOf()).copy(execute = { listOf(UIMessagePart.Text("noon " + "r".repeat(3_000))) })
        val rig = newRig(tools = listOf(lookup)) { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + summaries) },
                compressModelId = summaries.id,
                enableAutoCompaction = true,
                autoCompactionThresholdMode = AutoCompactionThresholdMode.TOKENS,
                autoCompactionThresholdTokensK = 1,
            )
        }
        rig.provider.script(MODEL_ID, step("call-1", 5_000, 10), step("call-2", 6_000, 20), reply("It is noon", pauseAfterChunk = 1))
        rig.provider.script(summaries.modelId, *Array(200) { reply("Sam asked about the time.") })
        val history = (1..6).flatMap { i -> listOf(UIMessage.user("question $i " + "q".repeat(2_000)), UIMessage.assistant("answer $i " + "a".repeat(2_000))) }
        val id = rig.newChat(history)
        rig.send(id, "what time is it?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 3), timeoutMs = 30_000)
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.last().toText().isNotEmpty() }
        rig.drive { rig.service.stopGeneration(id) }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertTrue("the turn was compacted on the way", rig.provider.requests.any { it.modelId == summaries.modelId })
        val saved = saved(rig, id)
        assertEquals(usage(11_000, 30).copy(lastRequestPromptTokens = 6_000), saved.usage)
        assertEquals(listOf(10, 20), saved.stepUsages.map { it.completion })
        assertEquals(STOP_REASON_CANCELLED, saved.stopReason)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a stop later in a turn he approved keeps every step, before and after the approval`() {
        val rig = newRig(tools = listOf(note, timeLookup(mutableListOf())))
        rig.provider.script(
            MODEL_ID,
            toolCall("call-1", "send_note", """{"to":"me"}""", usage = usage(100, 10)),
            step("call-2", 200, 20),
            reply("I sent it and", pauseAfterChunk = 1),
        )
        val id = rig.newChat()
        rig.send(id, "send it, then tell me the time")
        rig.awaitState(id) { c -> c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending } }
        rig.awaitIdle(id)
        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        stopInReply(rig, id, replyNo = 3)

        val saved = saved(rig, id)
        assertEquals(330, saved.usage?.totalTokens)
        assertEquals(listOf(10, 20), saved.stepUsages.map { it.completion })
        assertEquals(STOP_REASON_CANCELLED, saved.stopReason)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `DeepSeek's price for the hour goes with each step, also when the turn is stopped or fails`() {
        val promptPrice = 2e-7
        val outPrice = 4e-7
        val rig = newRig { s ->
            s.copy(
                providers = s.providers.map { p ->
                    (p as ProviderSetting.OpenAI).copy(
                        baseUrl = "https://api.deepseek.com/v1",
                        models = p.models.map {
                            it.copy(pricePromptPerToken = promptPrice, priceCompletionPerToken = outPrice, priceCachedPromptPerToken = 2e-8)
                        },
                    )
                },
            )
        }
        fun offPeak(prompt: Int, out: Int) = prompt * promptPrice + out * outPrice

        fun assertCost(what: String, offPeakUsd: Double, multipliers: List<Double>, usage: TokenUsage?) {
            val cost = usage?.cost ?: error("$what: no cost on ${usage}")
            // The hour can turn between two steps; every step is priced at one of the two rates.
            assertTrue("$what: $cost, off-peak $offPeakUsd at $multipliers", cost >= offPeakUsd * multipliers.min() - 1e-12)
            assertTrue("$what: $cost, off-peak $offPeakUsd at $multipliers", cost <= offPeakUsd * multipliers.max() + 1e-12)
        }

        val before = CostEngine.deepSeekPeakMultiplier(Instant.now())
        rig.provider.script(
            MODEL_ID,
            step("call-1", 100, 10),
            step("call-2", 200, 20),
            reply("It is noon", pauseAfterChunk = USAGE_CHUNK, usage = usage(1_000, 100)),
        )
        val stopped = rig.newChat()
        rig.send(stopped, "what time is it?")
        stopAfterUsage(rig, stopped, replyNo = 3)

        rig.provider.script(MODEL_ID, step("call-3", 100, 10), step("call-4", 200, 20), failsAfterUsage("It is noon", usage(300, 30)))
        val failed = rig.newChat()
        rig.send(failed, "what time is it?")
        rig.awaitIdle(failed, timeoutMs = 10_000)
        val rates = listOf(before, CostEngine.deepSeekPeakMultiplier(Instant.now()))

        assertCost("stopped", offPeak(1_300, 130), rates, saved(rig, stopped).usage)
        assertCost("failed", offPeak(600, 60), rates, saved(rig, failed).usage)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a sub-agent stopped mid-run books its finished steps on the run and in the ledger`() {
        val rig = newRig()
        // One step, then a reply that hangs past the run's time limit before it reports any usage.
        rig.provider.script(MODEL_ID, step("call-1", 100, 50), reply("Still looking", pauseAfterChunk = 1), *Array(6) { reply("[]") })
        val chat = rig.newChat(listOf(UIMessage.user("Plan the trip"), UIMessage.assistant("On it.")))
        val lead = rig.service.getConversationFlow(chat).value.assistantId

        val outcome = rig.drive(timeoutMs = 30_000) {
            rig.koin.get<SubAgentEngine>().dispatch(
                parentAssistantId = lead.toString(),
                parentChatId = chat.toString(),
                request = SubAgentRequest(task = "Find out the time there", timeoutSeconds = 3),
            )
        }

        val run = (outcome as SubAgentEngine.DispatchResult.Ok).run
        assertEquals(SubAgentStatus.TIMED_OUT, run.status)
        assertEquals("the run carries its tokens", 100L to 50L, run.tokensIn to run.tokensOut)
        assertEquals(
            "and its ledger row, which today's helper budget is read from",
            150L,
            rig.drive { SubAgentBudget.usedToday(rig.koin.get<AgentRunRepository>()) }!!.tokens,
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a room member stopped in its third step keeps its own cost, and the reply before it keeps its own`() {
        val leonie = Assistant(name = "Leonie")
        val rig = newRig { s -> s.copy(assistants = s.assistants + leonie) }
        rig.provider.script(
            MODEL_ID,
            step("call-1", 100, 10),
            step("call-2", 200, 20),
            reply("It is noon there", pauseAfterChunk = 1),
            *Array(10) { reply("[]") },
        )
        val id = rig.newChat(listOf(UIMessage.user("Plan the trip"), UIMessage.assistant("On it.").copy(usage = usage(50, 5))))
        rig.drive {
            rig.service.updateConversationState(id) { c ->
                c.copy(
                    roomMode = RoomMode.OPEN_FLOOR,
                    roomHostId = c.assistantId,
                    participants = listOf(leonie.id),
                    roomConfig = c.roomConfig.copy(purpose = "plan the trip", kind = RoomKind.WORK),
                )
            }
            rig.service.persistLiveState(id)
        }

        // Held open as the chat screen holds it: an idle session is dropped from memory.
        rig.service.getOrCreateSession(id).acquire()

        rig.send(id, "@Leonie what time is it there?")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 3), timeoutMs = 10_000)
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.any { it.speakerId == leonie.id && it.toText().isNotEmpty() } }
        rig.drive { rig.service.stopGeneration(id) }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val messages = rig.persisted(id)!!.currentMessages
        val hers = messages.last { it.speakerId == leonie.id }
        assertEquals(330, hers.usage?.totalTokens)
        assertEquals(2, hers.stepUsages.size)
        assertEquals("the host's earlier reply", 55, messages[1].usage?.totalTokens)
        // Today's spend is written as the member's turn ends, right after the stop.
        rig.awaitState(id) { it.roomConfig.spentToday(LocalDate.now().toString()).tokens == 330L }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    private companion object {
        /** A streamed text's chunks: start, two deltas, end, then the usage (4) and the finish. */
        const val USAGE_CHUNK = 4
    }
}
