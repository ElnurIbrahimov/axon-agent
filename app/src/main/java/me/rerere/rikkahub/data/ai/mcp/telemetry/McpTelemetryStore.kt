package me.rerere.rikkahub.data.ai.mcp.telemetry

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate
import kotlin.uuid.Uuid

/**
 * File-backed store for [McpTelemetry]. One JSON document under
 * `<filesDir>/mcp/telemetry.json`, written atomically (temp + replace) and guarded by a
 * single lock; state is exposed as a [StateFlow] for the UI.
 *
 * Failure policy: telemetry must never break tool calls or app startup. The load path falls
 * back to an empty snapshot on any parse error, and writes are best-effort failures surface
 * through [onError] (wired to Log.w in production, silent in tests) while the in-memory
 * snapshot stays authoritative for the session.
 */
class McpTelemetryStore(
    private val file: File,
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
    private val today: () -> String = { LocalDate.now().toString() },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val lock = Any()
    private val _state = MutableStateFlow(load())
    val state: StateFlow<McpTelemetry> = _state.asStateFlow()

    fun recordCall(
        serverId: Uuid,
        serverName: String,
        toolName: String,
        ok: Boolean,
        durationMs: Long,
        error: String? = null,
        conversationId: String? = null,
        assistantId: String? = null,
        argsDigest: String? = null,
    ) = update { current ->
        val id = serverId.toString()
        val day = today()
        val prior = current.servers[id]
        val sameDay = prior != null && prior.callsTodayDate == day
        val server = (prior ?: McpServerStats(serverId = id)).copy(
            name = serverName.ifBlank { prior?.name.orEmpty() },
            callCount = (prior?.callCount ?: 0L) + 1,
            failCount = (prior?.failCount ?: 0L) + if (ok) 0 else 1,
            callsToday = (if (sameDay) prior?.callsToday ?: 0 else 0) + 1,
            callsTodayDate = day,
            latencyRingMs = ((prior?.latencyRingMs ?: emptyList()) + durationMs).takeLast(LATENCY_RING),
        )
        val toolKey = "$id/$toolName"
        val priorTool = current.tools[toolKey]
        val tool = (priorTool ?: McpToolStats(serverId = id, toolName = toolName)).copy(
            callCount = (priorTool?.callCount ?: 0L) + 1,
            failCount = (priorTool?.failCount ?: 0L) + if (ok) 0 else 1,
            totalMs = (priorTool?.totalMs ?: 0L) + durationMs,
            lastCallAt = clock(),
            lastOk = ok,
        )
        val record = McpCallRecord(
            ts = clock(),
            serverId = id,
            serverName = serverName,
            toolName = toolName,
            ok = ok,
            durationMs = durationMs,
            error = error?.take(ERROR_MAX),
            conversationId = conversationId,
            assistantId = assistantId,
            argsDigest = argsDigest,
        )
        current.copy(
            servers = current.servers + (id to server),
            tools = current.tools + (toolKey to tool),
            recentCalls = (listOf(record) + current.recentCalls).take(RECENT_CALLS),
        )
    }

    fun recordConnected(serverId: Uuid, name: String) = update { current ->
        val id = serverId.toString()
        val prior = current.servers[id] ?: McpServerStats(serverId = id)
        current.copy(
            servers = current.servers + (id to prior.copy(
                name = name.ifBlank { prior.name },
                connectCount = prior.connectCount + 1,
                lastConnectedAt = clock(),
            )),
        )
    }

    fun recordError(serverId: Uuid, name: String, message: String) = update { current ->
        val id = serverId.toString()
        val prior = current.servers[id] ?: McpServerStats(serverId = id)
        current.copy(
            servers = current.servers + (id to prior.copy(
                name = name.ifBlank { prior.name },
                errorCount = prior.errorCount + 1,
                lastErrorAt = clock(),
                lastErrorMessage = message.take(ERROR_MAX),
            )),
        )
    }

    fun recordReconnecting(serverId: Uuid, name: String) = update { current ->
        val id = serverId.toString()
        val prior = current.servers[id] ?: McpServerStats(serverId = id)
        current.copy(
            servers = current.servers + (id to prior.copy(
                name = name.ifBlank { prior.name },
                reconnectCount = prior.reconnectCount + 1,
            )),
        )
    }

    fun clear() = update { McpTelemetry.EMPTY }

    private fun update(transform: (McpTelemetry) -> McpTelemetry) {
        synchronized(lock) {
            val next = transform(_state.value)
            _state.value = next
            persist(next)
        }
    }

    private fun load(): McpTelemetry = try {
        if (file.isFile) {
            json.decodeFromString(McpTelemetry.serializer(), file.readText())
        } else {
            McpTelemetry.EMPTY
        }
    } catch (e: Exception) {
        onError("load", e)
        McpTelemetry.EMPTY
    }

    private fun persist(snapshot: McpTelemetry) {
        try {
            file.parentFile?.mkdirs()
            val bytes = json.encodeToString(McpTelemetry.serializer(), snapshot)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(bytes)
            if (!tmp.renameTo(file)) {
                // Windows rename does not replace an existing target; fall back to a
                // direct write so the snapshot still lands.
                file.writeText(bytes)
                tmp.delete()
            }
        } catch (e: Exception) {
            onError("persist", e)
        }
    }

    companion object {
        internal const val LATENCY_RING = 100
        internal const val RECENT_CALLS = 200
        internal const val ERROR_MAX = 300
    }
}
