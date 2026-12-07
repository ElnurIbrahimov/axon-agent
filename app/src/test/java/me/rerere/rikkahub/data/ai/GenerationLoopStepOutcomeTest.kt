package me.rerere.rikkahub.data.ai

import android.app.Application
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.recordingTool
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.text
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.toolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Whole turns through the ways a step hands back to the step loop: a reply still waiting for his
 * answer ends the loop before any request, the extra look before "done" starts one more step, and
 * a turn that used all its steps ends with a wrap-up reply that runs nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GenerationLoopStepOutcomeTest {

    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `a reply still waiting for his answer is not sent to the model again`() = runBlocking {
        val calls = mutableListOf<String>()
        val harness = GenerationLoopHarness(context, listOf(text("never sent")))
        val waiting = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("I will send it once you allow it."),
                UIMessagePart.Tool(
                    toolCallId = "w1",
                    toolName = "send_note",
                    input = """{"to":"Dana"}""",
                    approvalState = ToolApprovalState.Pending,
                ),
            ),
        )

        val chunks = harness.loop.generateText(
            settings = harness.settings,
            model = harness.model,
            messages = listOf(UIMessage.user("send Dana the shopping list"), waiting),
            assistant = harness.assistant,
            tools = listOf(recordingTool("send_note", needsApproval = true, calls = calls)),
        ).toList()

        assertTrue("no request while the card waits", harness.provider.requests.isEmpty())
        assertTrue("the waiting call does not run", calls.isEmpty())
        assertTrue("nothing is written over the waiting reply", chunks.none { it is GenerationChunk.Messages })
    }

    @Test
    fun `an answer that ends on an unseen tap gets one more look, and the look's answer ends the turn`() = runBlocking {
        val checks = mutableListOf<String>()
        val tap = Tool(
            name = "flip_switch",
            description = "",
            execute = { listOf(UIMessagePart.Text("""{"success":true,"after":{},"effect":"dispatched"}""")) },
        )
        val harness = GenerationLoopHarness(
            context,
            listOf(
                toolCall("t1", "flip_switch", "{}"),
                text("Done."),
                toolCall("l1", "check_switch", "{}"),
                text("Verified: the lamp is on."),
            ),
        )

        val result = harness.run(
            listOf(UIMessage.user("turn on the lamp in Sam's room")),
            listOf(tap, recordingTool("check_switch", calls = checks)),
            isToolAutoApproved = { true },
        )

        assertEquals("the tap, the answer, the look and its answer", 4, harness.provider.requests.size)
        assertEquals("the look asks for the check", VERIFY_BEFORE_DONE_PROMPT, harness.provider.requests[2].last().toText())
        assertEquals("the look ran its check once", 1, checks.size)
        val reply = result.last()
        assertEquals("Verified: the lamp is on.", reply.parts.filterIsInstance<UIMessagePart.Text>().last().text)
        assertNull("a turn the look closed ends on its own", reply.stopReason)
    }

    @Test
    fun `a turn that used all its steps gets a wrap-up reply, and nothing it calls runs`() = runBlocking {
        val calls = mutableListOf<String>()
        val wrapUp = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("Both searches ran; the bakery list for Leonie is next."),
                UIMessagePart.Tool(toolCallId = "c3", toolName = "search_web", input = """{"query":"bakery list"}"""),
            ),
        )
        val harness = GenerationLoopHarness(
            context,
            listOf(
                toolCall("c1", "search_web", """{"query":"bakery hours"}"""),
                toolCall("c2", "search_web", """{"query":"bakery address"}"""),
                wrapUp,
            ),
        )

        val result = harness.loop.generateText(
            settings = harness.settings,
            model = harness.model,
            messages = listOf(UIMessage.user("find a bakery for Leonie")),
            assistant = harness.assistant,
            tools = listOf(recordingTool("search_web", calls = calls)),
            maxSteps = 2,
        ).toList().filterIsInstance<GenerationChunk.Messages>().last().messages

        assertEquals("both steps ran their call, the wrap-up's never runs", 2, calls.size)
        assertEquals("two steps and the wrap-up", 3, harness.provider.requests.size)
        assertEquals(wrapUpPrompt("max_steps"), harness.provider.requests[2].last().toText())
        assertEquals("the wrap-up shows the last step's tools", harness.provider.toolNames[1], harness.provider.toolNames[2])
        val reply = result.last()
        assertEquals("max_steps", reply.stopReason)
        assertTrue("the wrap-up's call is dropped", reply.parts.filterIsInstance<UIMessagePart.Tool>().none { it.toolCallId == "c3" })
        assertEquals(
            "Both searches ran; the bakery list for Leonie is next.",
            reply.parts.filterIsInstance<UIMessagePart.Text>().last().text,
        )
    }
}
