package me.rerere.rikkahub.service.chat

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.effectiveSource
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/** The log tag the phone course reads (docs/references/phone-course.md). */
const val TURN_STATS_TAG = "AxonTurnStats"

/**
 * W0.4 - one line with a reply's numbers when its generation ends: steps, tokens in / cached /
 * out, seconds, approvals asked, calls still waiting (pending=0 marks the end of the turn), how it
 * stopped and which tools it used. Written at warn level so release builds keep it (R8 strips
 * Log.i); it carries no text from the chat.
 */
internal fun turnStatsLine(
    conversationId: Uuid,
    message: UIMessage,
    nowMs: Long = System.currentTimeMillis(),
    zone: TimeZone = TimeZone.currentSystemDefault(),
): String {
    val tools = message.parts.filterIsInstance<UIMessagePart.Tool>()
    val asked = tools.count { tool ->
        when (val state = tool.approvalState) {
            ToolApprovalState.Pending, ToolApprovalState.Approved -> true
            is ToolApprovalState.Denied -> state.effectiveSource == DenialSource.USER
            else -> false
        }
    }
    val usage = message.usage
    val startMs = message.createdAt.toInstant(zone).toEpochMilliseconds()
    val endMs = message.finishedAt?.toInstant(zone)?.toEpochMilliseconds() ?: nowMs
    return buildString {
        append("conv=").append(conversationId.toString().take(8))
        append(" steps=").append(message.stepUsages.size.coerceAtLeast(1))
        append(" in=").append(usage?.promptTokens ?: 0)
        append(" cached=").append(usage?.cachedTokens ?: 0)
        append(" out=").append(usage?.completionTokens ?: 0)
        append(" secs=").append(((endMs - startMs) / 1000).coerceAtLeast(0))
        append(" asked=").append(asked)
        append(" pending=").append(tools.count { it.isPending })
        append(" stop=").append(message.stopReason?.replace(' ', '_') ?: "done")
        append(" tools=").append(tools.map { it.toolName }.distinct().take(MAX_TOOL_NAMES).joinToString(",").ifEmpty { "-" })
    }
}

private const val MAX_TOOL_NAMES = 8
