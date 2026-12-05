package me.rerere.rikkahub.data.ai

import android.app.Application
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.recordingTool
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.text
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.toolCall
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Long-task rounds all write into the same reply, so "this turn" for the loop guard spanned the
 * whole task: a status check made in three earlier rounds was refused in the fourth. A Continue
 * starts a fresh window; an ordinary turn still counts everything since the user's message.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LoopGuardRoundWindowTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val input = "{\"query\":\"build status\"}"

    /** The reply after three earlier rounds, each of which checked the same thing once. */
    private val reply = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = (1..3).map { round ->
            UIMessagePart.Tool(
                toolCallId = "round$round",
                toolName = "search_web",
                input = input,
                output = listOf(UIMessagePart.Text("ran search_web")),
            )
        } + UIMessagePart.Text("Stopped at the step limit."),
    )

    private fun runTurn(calls: MutableList<String>, continueTask: Boolean): List<UIMessage> = runBlocking {
        val harness = GenerationLoopHarness(context, listOf(toolCall("next", "search_web", input), text("done")))
        harness.loop.generateText(
            settings = harness.settings,
            model = harness.model,
            messages = listOf(UIMessage.user("keep an eye on the build"), reply),
            assistant = harness.assistant,
            tools = listOf(recordingTool("search_web", calls = calls)),
            isToolAutoApproved = { _, _, _ -> true },
            isHeadlessPerCallConsentBlock = { _, _ -> false },
            continueTask = continueTask,
        ).toList().filterIsInstance<GenerationChunk.Messages>().last().messages
    }

    @Test
    fun `a long-task round may repeat a check the earlier rounds made`() {
        val calls = mutableListOf<String>()
        runTurn(calls, continueTask = true)
        assertEquals("the 4th check across rounds must run", 1, calls.size)
    }

    @Test
    fun `within one turn the fourth identical check is still refused`() {
        val calls = mutableListOf<String>()
        runTurn(calls, continueTask = false)
        assertEquals(0, calls.size)
    }
}
