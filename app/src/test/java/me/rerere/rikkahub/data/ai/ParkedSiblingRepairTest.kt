package me.rerere.rikkahub.data.ai

import android.app.Application
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.recordingTool
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.text
import me.rerere.rikkahub.service.closeOrphanedTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Found on the phone: a step that called search_web (runs unasked) beside web_extract (asks
 * every call) parked for the web_extract approval; tapping Allow resumed the turn, but the
 * pre-request repair stamped the never-run search_web "Previous generation interrupted"
 * first, so the search never ran and the model retried it - every Allow, every step.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ParkedSiblingRepairTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private fun List<UIMessage>.tools() = flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>()

    private fun step(vararg calls: Pair<String, String>) = UIMessage(
        role = me.rerere.ai.core.MessageRole.ASSISTANT,
        parts = calls.map { (id, name) -> UIMessagePart.Tool(toolCallId = id, toolName = name, input = "{}") },
    )

    /** What ChatService does on Allow: record the decision, then repair, then resume. */
    private fun List<UIMessage>.allowAndRepair(): List<UIMessage> {
        val approved = map { message ->
            message.copy(parts = message.parts.map { part ->
                if (part is UIMessagePart.Tool && part.isPending) part.copy(approvalState = ToolApprovalState.Approved) else part
            })
        }
        return approved.mapIndexed { index, message -> message.closeOrphanedTools(isLastMessage = index == approved.lastIndex) }
    }

    @Test
    fun `allowing the gated call also runs the unasked call beside it`() = runBlocking {
        val calls = mutableListOf<String>()
        val tools = listOf(
            recordingTool("search_web", calls = calls),
            recordingTool("web_extract", needsApproval = true, calls = calls),
        )
        val harness = GenerationLoopHarness(
            context,
            listOf(step("c1" to "search_web", "c2" to "web_extract"), text("here are the markets")),
        )

        val waiting = harness.run(listOf(UIMessage.user("markets today?")), tools)
        assertEquals(ToolApprovalState.Pending, waiting.tools().single { it.toolName == "web_extract" }.approvalState)
        assertTrue("nothing runs before the approval", calls.isEmpty())

        val resumed = harness.run(waiting.allowAndRepair(), tools)

        assertEquals("both calls ran", 2, calls.size)
        val search = resumed.tools().single { it.toolName == "search_web" }
        assertTrue(search.output.joinToString { (it as UIMessagePart.Text).text }, search.approvalState !is ToolApprovalState.Denied)
        assertEquals("here are the markets", (resumed.last().parts.last() as UIMessagePart.Text).text)
    }

    @Test
    fun `a never-run call with nothing to resume is still closed as interrupted`() {
        // A process killed mid-step leaves an Auto call no resume will ever pick up.
        val orphan = step("c1" to "search_web")
        val repaired = orphan.closeOrphanedTools(isLastMessage = true)
        assertTrue(repaired.getTools().single().approvalState is ToolApprovalState.Denied)
    }

    @Test
    fun `only the message the resume continues keeps its parked calls`() {
        val parked = step("c1" to "search_web", "c2" to "web_extract").let { message ->
            message.copy(parts = message.parts.map { part ->
                if (part is UIMessagePart.Tool && part.toolName == "web_extract") part.copy(approvalState = ToolApprovalState.Approved) else part
            })
        }
        assertSame(parked, parked.closeOrphanedTools(isLastMessage = true))
        val older = parked.closeOrphanedTools(isLastMessage = false)
        assertTrue(older.getTools().single { it.toolName == "search_web" }.approvalState is ToolApprovalState.Denied)
    }

    @Test
    fun `a call that started and never finished is closed even when resuming`() {
        val started = step("c1" to "search_web", "c2" to "web_extract").let { message ->
            message.copy(parts = message.parts.map { part ->
                when {
                    part !is UIMessagePart.Tool -> part
                    part.toolName == "web_extract" -> part.copy(approvalState = ToolApprovalState.Approved)
                    else -> part.copy(executionStartedAt = 1L)
                }
            })
        }
        val repaired = started.closeOrphanedTools(isLastMessage = true)
        assertTrue(repaired.getTools().single { it.toolName == "search_web" }.approvalState is ToolApprovalState.Denied)
        assertEquals(ToolApprovalState.Approved, repaired.getTools().single { it.toolName == "web_extract" }.approvalState)
    }
}
