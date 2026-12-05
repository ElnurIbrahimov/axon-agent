package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessagePart

/**
 * Live Updates round (New Rika Research A2) - pure stage mappings for the Android 16
 * ProgressStyle segments on the generation live notification: thinking -> tool -> writing.
 * Kept as plain functions so the notification builder stays a thin shell and the mapping
 * is unit-testable without an Android Context.
 */

/** Segment fill for reached stages - matches the app accent (teal-500). */
internal const val LIVE_STAGE_ACCENT_COLOR: Int = 0xFF14B8A6.toInt()

/** Segment fill for stages not yet reached. */
internal const val LIVE_STAGE_PENDING_COLOR: Int = 0xFF9E9E9E.toInt()

/**
 * Stage index for the current generation state, mirroring the chip-text precedence in
 * [ChatService.determineNotificationContent]: an unexecuted tool (1) beats unfinished
 * reasoning (0) beats written text (2). Defaults to "writing" like the chip path.
 */
internal fun liveUpdateStageIndex(parts: List<UIMessagePart>): Int {
    val lastReasoning = parts.filterIsInstance<UIMessagePart.Reasoning>().lastOrNull()
    val lastTool = parts.filterIsInstance<UIMessagePart.Tool>().lastOrNull()
    val lastText = parts.filterIsInstance<UIMessagePart.Text>().lastOrNull()
    return when {
        lastTool != null && !lastTool.isExecuted -> 1
        lastReasoning != null && lastReasoning.finishedAt == null -> 0
        lastText != null -> 2
        else -> 2
    }
}

/** One color per segment (3 stages); stages up to and including [stageIndex] are accent. */
internal fun liveUpdateSegmentColors(stageIndex: Int): List<Int> =
    List(3) { index -> if (index <= stageIndex) LIVE_STAGE_ACCENT_COLOR else LIVE_STAGE_PENDING_COLOR }
