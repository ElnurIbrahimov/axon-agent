package me.rerere.rikkahub.data.ai.local

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.llamacpp.LlamaCppRuntime
import me.rerere.locallm.LocalRuntime
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.litert.LiteRtRuntime
import kotlin.uuid.Uuid

private const val TAG = "OnDeviceFacts"

/** The processor a model on the phone will run on, and its measured reading speed there (null: none yet). */
internal data class LocalSpeed(val sample: PromptSpeed?, val onGpu: Boolean)

/**
 * What the app asks an on-device engine before a turn: the context the request really gets (the
 * engine's own size, [Provider.contextTokens], not the size stored with the model, which is only
 * shown) and how fast the model reads a prompt on the processor it will run on. The context each
 * model's last request got is kept here for the context meter and the budgets that read
 * [me.rerere.rikkahub.data.ai.metadata.resolveContextLength]. The lookups are variables so a test can
 * stand in for the engines.
 */
internal object OnDeviceFacts {
    @Volatile
    var contextTokens: suspend (Provider<ProviderSetting>, ProviderSetting, Model) -> Int? = ::engineContextTokens

    @Volatile
    var speed: suspend (ProviderSetting, Model) -> LocalSpeed = ::measuredSpeed

    private val known = MutableStateFlow<Map<Uuid, Int>>(emptyMap())

    /** The context each on-device model's last request got, by model id. */
    val contextSizes: StateFlow<Map<Uuid, Int>> = known.asStateFlow()

    fun recordContext(modelId: Uuid, tokens: Int) {
        if (tokens > 0) known.update { it + (modelId to tokens) }
    }

    fun contextOf(modelId: Uuid): Int? = known.value[modelId]

    /** Forgets every recorded size (a test's clean start). */
    fun clearContexts() {
        known.value = emptyMap()
    }
}

private suspend fun engineContextTokens(provider: Provider<ProviderSetting>, setting: ProviderSetting, model: Model): Int? =
    try {
        provider.contextTokens(setting, model)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "the engine could not say its context size for ${model.modelId}", e)
        null
    }

/**
 * The speed sample for the processor [model] will run on, under the same key its runtime records
 * it with: llama.cpp on the CPU with the threads its context computes with, placed as the owner's
 * switch says (a change reloads the model at its next turn), LiteRT on the accelerator it is about
 * to load on (its own threads, kept under one count).
 */
internal suspend fun measuredSpeed(setting: ProviderSetting, model: Model): LocalSpeed {
    val unknown = LocalSpeed(sample = null, onGpu = setting is ProviderSetting.LiteRtLocal)
    val koin = org.koin.core.context.GlobalContext.getOrNull() ?: return unknown
    val prefs = koin.getOrNull<LocalRuntimePreferences>() ?: return unknown
    return try {
        when (setting) {
            // llama.cpp reads on the CPU (its GPU path is slower than the CPU on these phones).
            is ProviderSetting.LlamaCppLocal -> {
                val runtime = koin.getOrNull<LlamaCppRuntime>()
                val threads = runtime?.loadedThreads ?: LlamaCppRuntime.defaultThreads()
                val accelerator = runtime?.acceleratorFor(
                    me.rerere.llamacpp.LlamaCppLoadSettings(pinToFastCores = prefs.pinThreads(LocalRuntime.LlamaCpp)),
                ) ?: LlamaCppRuntime.ACCELERATOR
                LocalSpeed(
                    sample = prefs.speedSample(LocalRuntime.LlamaCpp, model.modelId, accelerator, threads)
                        ?.let { PromptSpeed(it.prefillTokensPerSecond, it.fixedCostMs) },
                    onGpu = false,
                )
            }
            is ProviderSetting.LiteRtLocal -> {
                val forceCpu = prefs.forceCpu(LocalRuntime.LiteRT)
                val path = prefs.installedModels(LocalRuntime.LiteRT)[model.modelId]
                val accelerator = path?.let { koin.getOrNull<LiteRtRuntime>()?.acceleratorFor(it, forceCpu) }
                    ?: if (forceCpu) "CPU" else "GPU"
                LocalSpeed(
                    sample = prefs.speedSample(LocalRuntime.LiteRT, model.modelId, accelerator, LiteRtRuntime.SPEED_SAMPLE_THREADS)
                        ?.let { PromptSpeed(it.prefillTokensPerSecond, it.fixedCostMs) },
                    onGpu = accelerator != "CPU",
                )
            }
            else -> LocalSpeed(sample = null, onGpu = false)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "no speed sample for ${model.modelId}; the default speed is assumed", e)
        unknown
    }
}
