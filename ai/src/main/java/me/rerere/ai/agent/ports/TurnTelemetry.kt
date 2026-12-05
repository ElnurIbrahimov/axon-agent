package me.rerere.ai.agent.ports

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting

/**
 * The generation loop's telemetry sink.
 *
 * The loop reports one row per streaming attempt (TTFT, total, outcome, coarse error kind).
 * Both [ProviderSetting] and [Model] already live in `:ai`, so the port is dependency-free;
 * `:app` adapts it onto `ProviderTelemetryStore` and its error classifier.
 */
interface TurnTelemetry {
    /**
     * Record one finished attempt. [error] is the failure that ended it, or null for ok /
     * cancelled; the adapter classifies it into a coarse, non-secret error kind.
     */
    fun recordAttempt(
        provider: ProviderSetting,
        model: Model,
        startedAt: Long,
        firstChunkAt: Long?,
        outcome: String,
        error: Throwable? = null,
    )
}
