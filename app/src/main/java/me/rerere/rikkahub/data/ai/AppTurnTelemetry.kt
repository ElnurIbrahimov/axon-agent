package me.rerere.rikkahub.data.ai

import me.rerere.ai.agent.ports.TurnTelemetry
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.telemetry.ProviderTelemetryStore
import me.rerere.rikkahub.data.ai.telemetry.classifyStreamError

/**
 * The app-side binding for [TurnTelemetry]. The store and
 * its error classifier stay in `:app`; `GenerationLoop` only sees the port.
 */
class AppTurnTelemetry(
    private val store: ProviderTelemetryStore,
) : TurnTelemetry {
    override fun recordAttempt(
        provider: ProviderSetting,
        model: Model,
        startedAt: Long,
        firstChunkAt: Long?,
        outcome: String,
        error: Throwable?,
    ) {
        store.recordStreamAttempt(
            provider = provider,
            model = model,
            startedAt = startedAt,
            firstChunkAt = firstChunkAt,
            outcome = outcome,
            errorKind = error?.let(::classifyStreamError),
        )
    }
}
