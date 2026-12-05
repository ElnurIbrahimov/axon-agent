package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Live Updates round - pins the pure stage mapping behind the generation notification's
 * ProgressStyle segments. Precedence must mirror the chip-text path: unexecuted tool >
 * unfinished reasoning > text.
 */
class LiveUpdateStagesTest {

    @Test
    fun `unexecuted tool is the tool stage`() {
        val parts = listOf(
            UIMessagePart.Text("older text"),
            UIMessagePart.Tool(toolCallId = "a", toolName = "search_web", input = "{}"),
        )
        assertEquals(1, liveUpdateStageIndex(parts))
    }

    @Test
    fun `finished tool falls through to text stage`() {
        val parts = listOf(
            UIMessagePart.Tool(
                toolCallId = "a",
                toolName = "search_web",
                input = "{}",
                output = listOf(UIMessagePart.Text("result")),
            ),
            UIMessagePart.Text("answer"),
        )
        assertEquals(2, liveUpdateStageIndex(parts))
    }

    @Test
    fun `unfinished reasoning is the thinking stage`() {
        val parts = listOf(
            UIMessagePart.Reasoning(reasoning = "hmm", finishedAt = null),
        )
        assertEquals(0, liveUpdateStageIndex(parts))
    }

    @Test
    fun `finished reasoning with text falls through to writing`() {
        val parts = listOf(
            UIMessagePart.Reasoning(reasoning = "done thinking"),
            UIMessagePart.Text("answer"),
        )
        assertEquals(2, liveUpdateStageIndex(parts))
    }

    @Test
    fun `empty parts default to writing like the chip path`() {
        assertEquals(2, liveUpdateStageIndex(emptyList()))
    }

    @Test
    fun `segment colors mark reached stages with accent and the rest pending`() {
        val colors = liveUpdateSegmentColors(stageIndex = 1)
        assertEquals(
            listOf(LIVE_STAGE_ACCENT_COLOR, LIVE_STAGE_ACCENT_COLOR, LIVE_STAGE_PENDING_COLOR),
            colors,
        )
        assertEquals(
            listOf(LIVE_STAGE_PENDING_COLOR, LIVE_STAGE_PENDING_COLOR, LIVE_STAGE_PENDING_COLOR).size,
            liveUpdateSegmentColors(stageIndex = -1).size,
        )
    }
}
