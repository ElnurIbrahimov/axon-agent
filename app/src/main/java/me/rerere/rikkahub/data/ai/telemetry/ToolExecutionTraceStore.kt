package me.rerere.rikkahub.data.ai.telemetry

import android.content.Context
import android.util.Log
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.ports.ToolTraceEntry
import me.rerere.ai.agent.ports.TurnTraceEntry
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Durable tool-execution trace: one JSONL row per executed tool (name, args
 * digest, duration, outcome, output size, batch mode, ids, step) plus one per-turn row
 * (stop reason, loop-guard trips, tool call/error counts). Previously the only trace was
 * redacted DEBUG logcat; answering "why did the agent do X at 14:03" required logcat
 * archaeology. Derived diagnostics data: bounded by a rolling cap, never backed up.
 *
 * The DTOs live in `:ai` (`ToolTraceEntry` / `TurnTraceEntry`) since the audit
 * 2026-10-18 P2.1.1 stage 1b port; this store is the app-side file implementation.
 */
class ToolExecutionTraceStore(
    context: Context,
) {
    private val json = Json { encodeDefaults = true }
    private val mutex = Mutex()
    private val file = File(context.filesDir, "tool_trace/executions.jsonl")

    suspend fun record(entry: ToolTraceEntry) {
        append(json.encodeToString(entry))
    }

    suspend fun recordTurn(entry: TurnTraceEntry) {
        append(json.encodeToString(entry))
    }

    private suspend fun append(line: String) {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                runCatching {
                    file.parentFile?.mkdirs()
                    file.appendText(line + "\n")
                    // Rolling cap - compact to the newest half when the file crosses 1 MiB.
                    if (file.length() > 1_048_576L) {
                        val kept = file.readLines().takeLast(1_000)
                        file.writeText(kept.joinToString("\n", postfix = "\n"))
                    }
                }.onFailure { Log.w(TAG, "tool trace append failed", it) }
            }
        }
    }

    /** Doctor surface: current row count. */
    suspend fun entryCount(): Int = withContext(Dispatchers.IO) {
        runCatching { if (file.exists()) file.readLines().size else 0 }.getOrDefault(0)
    }

    private companion object {
        const val TAG = "ToolExecutionTrace"
    }
}
