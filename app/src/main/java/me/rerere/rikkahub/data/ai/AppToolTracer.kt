package me.rerere.rikkahub.data.ai

import me.rerere.ai.agent.ports.ToolTraceEntry
import me.rerere.ai.agent.ports.ToolTracer
import me.rerere.ai.agent.ports.TurnTraceEntry
import me.rerere.rikkahub.data.ai.telemetry.ToolExecutionTraceStore

/**
 * The app-side binding for [ToolTracer]. The store, its
 * file and its rolling cap stay in `:app`.
 */
class AppToolTracer(
    private val store: ToolExecutionTraceStore,
) : ToolTracer {
    override suspend fun record(entry: ToolTraceEntry) = store.record(entry)

    override suspend fun recordTurn(entry: TurnTraceEntry) = store.recordTurn(entry)
}
