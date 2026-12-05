package me.rerere.ai.agent.ports

import kotlinx.serialization.Serializable

/**
 * The generation loop's durable trace sink.
 *
 * The loop emitted one JSONL row per executed tool call and one per turn. Both DTOs are pure
 * data and move here so the loop never names the app store; `:app` owns the file, the rolling
 * cap and the appender behind [ToolTracer].
 */
@Serializable
data class ToolTraceEntry(
    val atMs: Long,
    val conversationId: String?,
    val toolCallId: String,
    val tool: String,
    val argsDigest: String,
    val durationMs: Long,
    val outcome: String,
    val outputChars: Int,
    val batchMode: String,
    val step: Int,
)

@Serializable
data class TurnTraceEntry(
    val atMs: Long,
    val conversationId: String?,
    val stopReason: String?,
    val loopGuardTrips: Int,
    val toolCalls: Int,
    val toolErrors: Int,
)

interface ToolTracer {
    suspend fun record(entry: ToolTraceEntry)

    suspend fun recordTurn(entry: TurnTraceEntry)
}
