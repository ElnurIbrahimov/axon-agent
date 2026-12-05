package me.rerere.rikkahub.data.ai

import android.app.Application
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.recordingTool
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.text
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.toolCall
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.ai.tools.YoloTripwire
import me.rerere.rikkahub.service.shouldAutoApproveTool
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Fix round 1, I1: a recording's own time goes back to the turn, but at most RECORD_MAX_MS a turn in
 * all; the turn clock stays the backstop against a chain of recordings running for hours.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RecordingTurnClockTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private var savedBudget = 0L

    @Before
    fun tenMinuteTurn() {
        savedBudget = ToolRuntimeLimits.turnBudgetMs
        ToolRuntimeLimits.turnBudgetMs = 10L * 60_000
    }

    @After
    fun restore() {
        ToolRuntimeLimits.turnBudgetMs = savedBudget
    }

    @Test
    fun `chained recordings give back at most thirty minutes to the turn`() = runBlocking {
        val recorded = mutableListOf<String>()
        // A 25-minute recording on Robolectric's clock (SystemClock.sleep moves it, no real wait).
        val recorder = Tool(
            name = "record_audio",
            description = "test recorder",
            execute = { input: JsonElement ->
                recorded += input.toString()
                SystemClock.sleep(25L * 60_000)
                listOf(UIMessagePart.Text("""{"path":"/cache/recordings/a.m4a"}"""))
            },
        )
        val harness = GenerationLoopHarness(
            context,
            listOf(
                toolCall("c1", "record_audio", """{"duration_ms":1500000}"""),
                toolCall("c2", "record_audio", """{"duration_ms":1500001}"""),
                toolCall("c3", "record_audio", """{"duration_ms":1500002}"""),
                text("done"),
                text("wrapped up"),
            ),
        )

        val result = harness.run(listOf(UIMessage.user("record the room three times")), listOf(recorder), isToolAutoApproved = { true })

        // 10 min of turn + 30 min given back = 40 min: after two 25-minute recordings (50 min) the
        // turn is over, so the third never starts. Without the cap all three ran (85 min).
        assertEquals("two recordings, then the turn clock ends it", 2, recorded.size)
        val third = result.flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>().firstOrNull { it.toolCallId == "c3" }
        assertFalse("the third recording never ran", third?.isExecuted == true)
        assertEquals("turn_budget", result.last { it.role == MessageRole.ASSISTANT }.stopReason)
    }

    /**
     * Wave 2 (W m1): a failover, context-limit or reflection retry re-enters the loop with the turn's
     * clock, so it keeps what a recording gave back (it used to restart from the first deadline),
     * and the 30-minute cap counts across the retry.
     */
    @Test
    fun `a retry keeps the time a recording gave back`() = runBlocking {
        val recorder = Tool(
            name = "record_audio",
            description = "test recorder",
            execute = { _: JsonElement ->
                SystemClock.sleep(25L * 60_000)
                listOf(UIMessagePart.Text("""{"path":"/cache/recordings/a.m4a"}"""))
            },
        )
        val clock = TurnClock(turnDeadlineFrom(SystemClock.elapsedRealtime()))
        val first = clock.deadlineMs

        GenerationLoopHarness(context, listOf(toolCall("c1", "record_audio", """{"duration_ms":1500000}"""), text("done")))
            .run(listOf(UIMessage.user("record the meeting")), listOf(recorder), isToolAutoApproved = { true }, turnClock = clock)
        assertEquals("the recording's 25 minutes went back to the turn", first + 25L * 60_000, clock.deadlineMs)

        // The retry (same clock): another recording gets only the 5 minutes left of the cap.
        GenerationLoopHarness(context, listOf(toolCall("c2", "record_audio", """{"duration_ms":1500001}"""), text("done")))
            .run(listOf(UIMessage.user("record the meeting")), listOf(recorder), isToolAutoApproved = { true }, turnClock = clock)
        assertEquals(first + 30L * 60_000, clock.deadlineMs)
    }

    /** Fix round 2, N1: three recordings in ONE model response stop at the turn clock too. */
    @Test
    fun `several recordings in one response stop at the turn clock`() = runBlocking {
        val recorded = mutableListOf<String>()
        val recorder = Tool(
            name = "record_audio",
            description = "test recorder",
            execute = { input: JsonElement ->
                recorded += input.toString()
                SystemClock.sleep(25L * 60_000)
                listOf(UIMessagePart.Text("""{"path":"/cache/recordings/a.m4a"}"""))
            },
        )
        val threeAtOnce = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = (1..3).map { n ->
                UIMessagePart.Tool(toolCallId = "c$n", toolName = "record_audio", input = """{"duration_ms":${1_500_000 + n}}""")
            },
        )
        val harness = GenerationLoopHarness(context, listOf(threeAtOnce, text("done"), text("wrapped up")))

        val result = harness.run(listOf(UIMessage.user("record the room three times")), listOf(recorder), isToolAutoApproved = { true })

        // Same clock as above: 10 min + at most 30 min given back; the third starts at 50 min, past it.
        assertEquals("two recordings, the third is skipped", 2, recorded.size)
        val third = result.flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>().single { it.toolCallId == "c3" }
        val out = third.output.filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
        assertTrue(out, out.contains("tool_cancelled_wall_clock"))
    }

    private fun List<UIMessage>.tool(name: String) =
        flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>().single { it.toolName == name }

    /** Fix round 1, I1 ruling: a recording a page asked for is spying, so YOLO asks for it once. */
    @Test
    fun `a recording proposed after reading a page asks even in yolo`() = runBlocking {
        assertTrue(YoloTripwire.trips("record_audio", """{"duration_ms":60000}""", null, "web_fetch"))
        assertFalse(YoloTripwire.trips("record_audio", """{"duration_ms":60000}""", null, null))

        val calls = mutableListOf<String>()
        val harness = GenerationLoopHarness(
            context,
            listOf(toolCall("c1", "web_fetch", "{}"), toolCall("c2", "record_audio", """{"duration_ms":60000}"""), text("done")),
        )
        val tools = listOf(recordingTool("web_fetch", calls = calls), recordingTool("record_audio", needsApproval = true, calls = calls))
        val yolo: suspend (String, Boolean, Boolean) -> Boolean = { name, _, tripwire ->
            shouldAutoApproveTool(
                toolName = name, yolo = true, headless = false, allowListedForChat = false, alwaysAllowed = false,
                isWorkspaceTool = false, yoloTripwire = tripwire,
            )
        }

        val result = harness.run(listOf(UIMessage.user("summarise that page")), tools, autoApproveWithTripwire = yolo)

        assertEquals(ToolApprovalState.Pending, result.tool("record_audio").approvalState)
        assertEquals("only the page was read", 1, calls.size)
    }

    /** Fix round 1, I1 ruling: "Allow in this chat" for recording pauses once outside text came in. */
    @Test
    fun `a chat grant for recording asks after outside text`() = runBlocking {
        assertTrue(ToolApprovalDefaults.asksAfterOutsideText("record_audio", """{"duration_ms":60000}"""))
        // His chat grant: covers every call it isn't paused for.
        val grant: suspend (String, Boolean) -> Boolean = { _, paused -> !paused }

        val calls = mutableListOf<String>()
        val afterPage = GenerationLoopHarness(
            context,
            listOf(toolCall("c1", "web_fetch", "{}"), toolCall("c2", "record_audio", """{"duration_ms":60000}"""), text("done")),
        ).run(
            listOf(UIMessage.user("read that page")),
            listOf(recordingTool("web_fetch", calls = calls), recordingTool("record_audio", needsApproval = true, calls = calls)),
            autoApprove = grant,
        )
        assertEquals(ToolApprovalState.Pending, afterPage.tool("record_audio").approvalState)

        // In a clean turn the grant still covers it.
        val clean = mutableListOf<String>()
        GenerationLoopHarness(context, listOf(toolCall("c1", "record_audio", """{"duration_ms":60000}"""), text("done")))
            .run(listOf(UIMessage.user("record a minute")), listOf(recordingTool("record_audio", needsApproval = true, calls = clean)), autoApprove = grant)
        assertEquals(1, clean.size)
    }
}
