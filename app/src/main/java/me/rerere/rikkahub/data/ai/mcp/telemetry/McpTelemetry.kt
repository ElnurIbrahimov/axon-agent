package me.rerere.rikkahub.data.ai.mcp.telemetry

import kotlinx.serialization.Serializable

/**
 * Persistent, device-local telemetry for MCP servers: connection health counters, per-tool
 * usage, and a bounded audit ring of recent calls. This is a diagnostics surface, not an
 * analytics system - it deliberately keeps only ids, counters, durations, timestamps and a
 * redacted argument digest. Full bodies are never stored, and the whole store is excluded
 * from backups (same policy as the request-log ring).
 */
@Serializable
data class McpTelemetry(
    val version: Int = 1,
    val servers: Map<String, McpServerStats> = emptyMap(),
    /** Key: "<serverId>/<toolName>". */
    val tools: Map<String, McpToolStats> = emptyMap(),
    /** Newest first; capped at [McpTelemetryStore.RECENT_CALLS]. */
    val recentCalls: List<McpCallRecord> = emptyList(),
) {
    companion object {
        val EMPTY = McpTelemetry()
    }
}

@Serializable
data class McpServerStats(
    val serverId: String,
    val name: String = "",
    val connectCount: Int = 0,
    val errorCount: Int = 0,
    val reconnectCount: Int = 0,
    val callCount: Long = 0,
    val failCount: Long = 0,
    val callsToday: Int = 0,
    /** Local date (ISO yyyy-MM-dd) [callsToday] belongs to; a new day resets the counter. */
    val callsTodayDate: String = "",
    val lastConnectedAt: Long? = null,
    val lastErrorAt: Long? = null,
    val lastErrorMessage: String? = null,
    /** Rolling latency samples (ms), newest last; capped at [McpTelemetryStore.LATENCY_RING]. */
    val latencyRingMs: List<Long> = emptyList(),
) {
    val p50LatencyMs: Long? get() = percentile50(latencyRingMs)

    /** Uptime proxy: share of tracked transitions that ended connected. */
    val successRatio: Float?
        get() {
            val attempts = connectCount + errorCount
            return if (attempts == 0) null else connectCount.toFloat() / attempts
        }
}

@Serializable
data class McpToolStats(
    val serverId: String,
    val toolName: String,
    val callCount: Long = 0,
    val failCount: Long = 0,
    val totalMs: Long = 0,
    val lastCallAt: Long? = null,
    val lastOk: Boolean = true,
) {
    val avgMs: Long get() = if (callCount <= 0) 0L else totalMs / callCount
}

@Serializable
data class McpCallRecord(
    val ts: Long,
    val serverId: String,
    val serverName: String,
    val toolName: String,
    val ok: Boolean,
    val durationMs: Long,
    val error: String? = null,
    val conversationId: String? = null,
    val assistantId: String? = null,
    /** Redacted, length-capped preview of the call arguments; never the raw body. */
    val argsDigest: String? = null,
)

/** Median of the samples; null for an empty list. Defensive copy-free (sorted copy). */
fun percentile50(samples: List<Long>): Long? {
    if (samples.isEmpty()) return null
    val sorted = samples.sorted()
    return sorted[sorted.size / 2]
}
