package me.rerere.rikkahub.data.ai.telemetry

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.db.dao.ProviderTelemetryDao
import me.rerere.rikkahub.data.db.entity.ProviderTelemetryEntity

/**
 * SOTA round - one provider-attempt sample: TTFT / total / outcome per chat-model call.
 * Local-only diagnostic data (never backed up, never leaves the device); pruned to
 * [RETENTION_MS] once per process and surfaced in Stats + Doctor.
 */
class ProviderTelemetryStore(
    private val dao: ProviderTelemetryDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        private const val TAG = "ProviderTelemetry"
        const val RETENTION_MS = 90L * 24 * 60 * 60 * 1000
    }

    init {
        // 90-day retention sweep, once per process. Cheap single DELETE; failures only log.
        scope.launch {
            runCatching { dao.deleteOlderThan(System.currentTimeMillis() - RETENTION_MS) }
                .onFailure { Log.w(TAG, "prune failed: ${it.message}", it) }
        }
    }

    /** The samples recorded since [sinceMs] (Doctor's provider health row). */
    suspend fun samplesSince(sinceMs: Long): List<ProviderTelemetryEntity> = dao.since(sinceMs)

    /** Fire-and-forget record of one streaming attempt of the main chat model. */
    /** Each model's record over the last [windowMs], keyed by model id. */
    suspend fun recentHealthByModel(windowMs: Long = 24L * 60 * 60 * 1000): Map<String, ProviderHealthRow> =
        // A turn the owner stopped is not a failure of the model.
        computeProviderHealth(dao.since(System.currentTimeMillis() - windowMs).filter { it.outcome != "cancelled" })
            .groupBy { it.model }
            .mapValues { (_, rows) ->
                // One model id can sit on two providers: add their records up.
                rows.reduce { a, b ->
                    a.copy(samples = a.samples + b.samples, okSamples = a.okSamples + b.okSamples)
                }
            }

    /** Each (provider, model) pair's record over the last [windowMs], keyed by [providerModelKey]. */
    suspend fun recentHealthByProviderModel(windowMs: Long = 24L * 60 * 60 * 1000): Map<String, ProviderHealthRow> =
        computeProviderHealth(dao.since(System.currentTimeMillis() - windowMs).filter { it.outcome != "cancelled" })
            .groupBy { providerModelKey(it.provider, it.model) }
            .mapValues { (_, rows) ->
                rows.reduce { a, b -> a.copy(samples = a.samples + b.samples, okSamples = a.okSamples + b.okSamples) }
            }

    fun recordStreamAttempt(
        provider: ProviderSetting,
        model: Model,
        startedAt: Long,
        firstChunkAt: Long?,
        outcome: String,
        errorKind: String?,
    ) {
        val endedAt = System.currentTimeMillis()
        val row = ProviderTelemetryEntity(
            ts = endedAt,
            provider = providerLabel(provider),
            model = model.modelId,
            ttftMs = firstChunkAt?.let { (it - startedAt).coerceAtLeast(0L) },
            totalMs = (endedAt - startedAt).coerceAtLeast(0L),
            outcome = outcome,
            errorKind = errorKind,
            source = "chat",
        )
        scope.launch {
            runCatching { dao.insert(row) }
                .onFailure { Log.w(TAG, "insert failed: ${it.message}", it) }
        }
    }
}

/**
 * Provider label for grouping: the owner's own name for it (no secrets). It used to be the class
 * name, so every OpenAI-compatible host was "OpenAI" and one host's outage marked the same model
 * on another host as failing, during exactly the outage that fallback exists for.
 */
internal fun providerLabel(provider: ProviderSetting): String =
    provider.name.trim().ifBlank { provider::class.simpleName ?: "Provider" }

/** Key of one (provider, model) pair in [ProviderTelemetryStore.recentHealthByProviderModel]. */
internal fun providerModelKey(providerLabel: String, modelId: String): String = "$providerLabel|$modelId"

/** Coarse failure class for the health grouping (no message content). */
internal fun classifyStreamError(error: Throwable): String = when (error) {
    is kotlinx.coroutines.TimeoutCancellationException -> "timeout"
    // Full-protocol round - must precede the IOException branch: PromptBlockedException
    // IS an IOException, so "blocked" was unreachable and blocks showed as network rows.
    is me.rerere.ai.provider.stream.PromptBlockedException -> "blocked"
    is java.io.IOException -> "network"
    else -> error::class.java.simpleName.ifBlank { "unknown" }
}

/** One aggregated health row (provider x model) over the queried window. */
data class ProviderHealthRow(
    val provider: String,
    val model: String,
    val samples: Int,
    val okSamples: Int,
    val p50TtftMs: Long?,
    val p95TtftMs: Long?,
    val avgTotalMs: Long?,
) {
    val successRate: Double get() = if (samples == 0) 0.0 else okSamples.toDouble() / samples
}

/** Nearest-rank percentile of an ascending-sorted list; null when empty. */
internal fun percentile(sorted: List<Long>, q: Double): Long? {
    if (sorted.isEmpty()) return null
    val rank = kotlin.math.ceil(q * sorted.size).toInt().coerceIn(1, sorted.size)
    return sorted[rank - 1]
}

/**
 * Aggregate raw samples into per-provider·model health rows, most-sampled first.
 * Pure so it is unit-testable without SQLite.
 */
internal fun computeProviderHealth(rows: List<ProviderTelemetryEntity>): List<ProviderHealthRow> =
    rows.groupBy { it.provider to it.model }
        .map { (key, group) ->
            val ttfts = group.mapNotNull { it.ttftMs }.sorted()
            val totals = group.mapNotNull { it.totalMs }
            ProviderHealthRow(
                provider = key.first,
                model = key.second,
                samples = group.size,
                okSamples = group.count { it.outcome == "ok" },
                p50TtftMs = percentile(ttfts, 0.50),
                p95TtftMs = percentile(ttfts, 0.95),
                avgTotalMs = totals.takeIf { it.isNotEmpty() }?.average()?.toLong(),
            )
        }
        .sortedByDescending { it.samples }
