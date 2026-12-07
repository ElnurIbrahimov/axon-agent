package me.rerere.rikkahub.data.ai

import android.app.Application
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.recordingTool
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.text
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.toolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Whole turns through the step loop's less travelled paths: the hard token cap, a reply cut off
 * with a call in it, a batch of reads run side by side, a compaction in the middle of a turn and a
 * context-limit failure the caller retries.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GenerationLoopStepPathsTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private fun List<UIMessage>.tools() = flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>()

    private fun List<UIMessage>.finalText() = last().parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    private fun UIMessagePart.Tool.outputText() = output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    @Test
    fun `calls written into the reply replace only the parts with their ids`() {
        val asked = UIMessage.user("look both up")
        val reply = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("Looking."),
                UIMessagePart.Tool(toolCallId = "a", toolName = "search_web", input = "{}"),
                UIMessagePart.Tool(toolCallId = "b", toolName = "search_web", input = "{}"),
            ),
        )
        val ran = UIMessagePart.Tool(toolCallId = "b", toolName = "search_web", input = "{}", output = listOf(UIMessagePart.Text("found")))

        val written = listOf(asked, reply).withToolParts(listOf(ran))

        assertEquals("the earlier messages stay", asked, written.first())
        assertEquals(listOf(reply.parts[0], reply.parts[1], ran), written.last().parts)
        assertEquals("nothing to write leaves the reply as it was", reply.parts, listOf(asked, reply).withToolParts(emptyList()).last().parts)
    }

    @Test
    fun `a chat already past its hard token cap stops before any request, with the stop on a reply`() = runBlocking {
        val harness = GenerationLoopHarness(context, listOf(text("never sent")), tokenBudgetHardCap = 1_000)

        val result = harness.run(listOf(UIMessage.user("one more question, Leonie")), emptyList(), tokenBudgetBaseline = 5_000)

        assertTrue("no request was sent", harness.provider.requests.isEmpty())
        val tail = result.last()
        assertEquals(MessageRole.ASSISTANT, tail.role)
        assertEquals("token_budget", tail.stopReason)
    }

    @Test
    fun `the hard token cap ends a turn between steps once the turn's spend crosses it`() = runBlocking {
        val calls = mutableListOf<String>()
        val harness = GenerationLoopHarness(
            context,
            listOf(
                toolCall("c1", "search_web", """{"query":"bakery hours"}""")
                    .copy(usage = TokenUsage(promptTokens = 1_400, completionTokens = 100, totalTokens = 1_500)),
                text("never sent"),
            ),
            stream = true,
            tokenBudgetHardCap = 1_000,
        )

        val result = harness.run(listOf(UIMessage.user("when does the bakery open")), listOf(recordingTool("search_web", calls = calls)))

        assertEquals("the step that crossed the cap still ran its call", 1, calls.size)
        assertEquals("no second request", 1, harness.provider.requests.size)
        assertEquals("token_budget", result.last().stopReason)
    }

    @Test
    fun `a call in a reply cut off by the token limit is refused, not run`() = runBlocking {
        val calls = mutableListOf<String>()
        val harness = GenerationLoopHarness(
            context,
            listOf(toolCall("c1", "search_web", """{"query":"trains to"}""").copy(finishReason = "length")),
        )

        val result = harness.run(listOf(UIMessage.user("trains for Sam tomorrow")), listOf(recordingTool("search_web", calls = calls)))

        assertTrue("a cut-off call never runs", calls.isEmpty())
        assertEquals("one request, nothing after it", 1, harness.provider.requests.size)
        val call = result.tools().single()
        assertEquals(DenialSource.TRUNCATED, (call.approvalState as ToolApprovalState.Denied).source)
        assertEquals("truncated", result.last().stopReason)
    }

    @Test
    fun `two parallel-safe reads in one step run side by side and land in call order`() = runBlocking {
        val running = AtomicInteger()
        val bothRunning = CompletableDeferred<Unit>()
        // Each read waits for the other one to start: run one after the other, the first would
        // time out instead of answering.
        val lookup = Tool(
            name = "search_web",
            description = "",
            parallelSafe = true,
            execute = { input: JsonElement ->
                if (running.incrementAndGet() == 2) bothRunning.complete(Unit)
                withTimeout(10_000) { bothRunning.await() }
                listOf(UIMessagePart.Text("found $input"))
            },
        )
        val step = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(toolCallId = "p1", toolName = "search_web", input = """{"query":"flight for Dana"}"""),
                UIMessagePart.Tool(toolCallId = "p2", toolName = "search_web", input = """{"query":"hotel for Dana"}"""),
            ),
        )
        val harness = GenerationLoopHarness(context, listOf(step, text("done")))

        val result = harness.run(listOf(UIMessage.user("check the trip")), listOf(lookup))

        val calls = result.tools()
        assertEquals("both calls stay in the order they were made", listOf("p1", "p2"), calls.map { it.toolCallId })
        assertTrue(calls[0].outputText(), calls[0].outputText().contains("flight for Dana"))
        assertTrue(calls[1].outputText(), calls[1].outputText().contains("hotel for Dana"))
        assertNotNull(calls[0].executionStartedAt)
        assertEquals("one batch, one start time", calls[0].executionStartedAt, calls[1].executionStartedAt)
        assertEquals("done", result.finalText())
    }

    @Test
    fun `a mid-turn compaction replaces the history the next request is built from`() = runBlocking {
        val calls = mutableListOf<String>()
        val harness = GenerationLoopHarness(
            context,
            listOf(toolCall("c1", "search_web", """{"query":"garden centre hours"}"""), text("It opens at nine.")),
        )
        val history = listOf(
            UIMessage.user("Leonie asked about tomato seedlings"),
            UIMessage.assistant("An older answer about seedlings"),
            UIMessage.user("when does the garden centre open"),
        )

        val result = harness.run(
            history,
            listOf(recordingTool("search_web", calls = calls)),
            onAfterToolExecution = { now -> listOf(UIMessage.user("Summary: seedlings were discussed")) + now.takeLast(2) },
        )

        assertEquals(1, calls.size)
        assertEquals(2, harness.provider.requests.size)
        val next = harness.provider.requests[1].joinToString("\n") { it.toText() }
        assertTrue(next, next.contains("Summary: seedlings were discussed"))
        assertFalse(next, next.contains("An older answer about seedlings"))
        assertEquals("the turn goes on from the compacted history", "Summary: seedlings were discussed", result.first().toText())
        assertTrue("the call keeps its result", result.tools().single().isExecuted)
        assertEquals("It opens at nine.", result.finalText())
    }

    @Test
    fun `a context-limit failure leaves the loop at once, and the caller's retry carries on in the same reply`() = runBlocking {
        val calls = mutableListOf<String>()
        val tools = listOf(recordingTool("search_web", calls = calls))
        val attempt = GenerationLoopHarness(context, listOf(toolCall("c1", "search_web", """{"query":"Dana's soup recipe"}""")))
        attempt.provider.failures[2] = IllegalStateException("prompt is too long: 210000 tokens > 200000 maximum")

        val (left, failure) = attempt.runToFailure(listOf(UIMessage.user("find Dana's soup recipe")), tools)

        assertTrue("the caller gets the context-limit failure: $failure", failure?.isContextLimitError() == true)
        assertEquals("the loop does not retry it itself", 2, attempt.provider.requests.size)
        assertTrue("the call that ran keeps its result", left.tools().single().isExecuted)

        // The caller (ChatService) compacts and enters the loop again with what it left.
        val retry = GenerationLoopHarness(context, listOf(text("Here it is.")))
        val result = retry.run(left, tools)

        assertEquals("the call is not run again", 1, calls.size)
        assertEquals("one reply holds the call and the answer", 1, result.count { it.role == MessageRole.ASSISTANT })
        assertTrue(result.last().parts.any { it is UIMessagePart.Tool })
        assertEquals("Here it is.", result.last().parts.filterIsInstance<UIMessagePart.Text>().last().text)
    }
}
