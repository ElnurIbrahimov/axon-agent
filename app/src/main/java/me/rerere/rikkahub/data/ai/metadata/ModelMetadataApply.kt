package me.rerere.rikkahub.data.ai.metadata

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.isOnDevice
import me.rerere.rikkahub.data.datastore.Settings

/** models.dev publishes USD per MILLION tokens; Model fields are per-token. */
internal const val TOKENS_PER_MILLION = 1_000_000.0

/**
 * Enrichment that FILLS gaps and never overrides: a context length or price already present
 * (registry, OpenRouter fetch, user edit) wins; only null fields take the metadata value.
 * Returns the receiver unchanged when nothing is known, so callers can apply it blindly.
 */
fun Model.withMetadata(metadata: ModelMetadata?): Model {
    if (metadata == null) return this
    // Fill-never-override also covers capabilities: models.dev tool_call /
    // reasoning / attachment fields were projected away and models the registry does not
    // know ended up with abilities = [] even though models.dev had the answers.
    val filledAbilities = if (abilities.isEmpty()) {
        buildList {
            if (metadata.supportsTools == true) add(me.rerere.ai.provider.ModelAbility.TOOL)
            if (metadata.supportsReasoning == true) add(me.rerere.ai.provider.ModelAbility.REASONING)
        }
    } else {
        abilities
    }
    // A bare model defaults to TEXT-only; that counts as "no modality info" for filling
    // (attachment = the model accepts images alongside text).
    val textOnly = inputModalities.all { it == me.rerere.ai.provider.Modality.TEXT }
    val filledInputs = if (textOnly && metadata.supportsAttachment == true) {
        (inputModalities + me.rerere.ai.provider.Modality.IMAGE).distinct()
    } else {
        inputModalities
    }
    return copy(
        contextLength = contextLength ?: metadata.contextLength,
        pricePromptPerToken = pricePromptPerToken ?: metadata.inputPricePerMTok?.div(TOKENS_PER_MILLION),
        priceCompletionPerToken = priceCompletionPerToken ?: metadata.outputPricePerMTok?.div(TOKENS_PER_MILLION),
        priceCachedPromptPerToken = priceCachedPromptPerToken ?: metadata.cachedReadPricePerMTok?.div(TOKENS_PER_MILLION),
        priceCacheWritePerToken = priceCacheWritePerToken ?: metadata.cacheWritePricePerMTok?.div(TOKENS_PER_MILLION),
        abilities = filledAbilities,
        inputModalities = filledInputs,
    )
}

/** Provider-scoped lookup for one model being imported/edited under [provider]. */
fun Model.withMetadataFor(provider: ProviderSetting): Model = withMetadata(
    ModelMetadataMatcher.find(
        entries = ModelMetadataRuntime.cache.entries,
        providerKeys = ModelsDevProviderMap.keysFor(provider.name),
        modelId = modelId,
    ),
)

/**
 * After a models.dev refresh. Prices used to be copied only when a model was added, so a model
 * added before models.dev knew it stayed unpriced (no cost, budget caps never fired) and a price
 * change never arrived. Now a missing price, or one equal to what the [previous] snapshot said
 * (so it came from models.dev), takes the [latest] value. A price from anywhere else (the
 * provider's own model list, a hand edit, a restored backup) is left alone.
 */
fun Model.withRefreshedPrices(previous: ModelMetadata?, latest: ModelMetadata?): Model {
    if (latest == null) return this
    fun refreshed(stored: Double?, oldPerM: Double?, newPerM: Double?): Double? {
        val new = newPerM?.div(TOKENS_PER_MILLION) ?: return stored
        if (stored == null) return new
        val old = oldPerM?.div(TOKENS_PER_MILLION) ?: return stored
        return if (samePrice(stored, old)) new else stored
    }
    return copy(
        pricePromptPerToken = refreshed(pricePromptPerToken, previous?.inputPricePerMTok, latest.inputPricePerMTok),
        priceCompletionPerToken = refreshed(priceCompletionPerToken, previous?.outputPricePerMTok, latest.outputPricePerMTok),
        priceCachedPromptPerToken = refreshed(
            priceCachedPromptPerToken,
            previous?.cachedReadPricePerMTok,
            latest.cachedReadPricePerMTok,
        ),
        priceCacheWritePerToken = refreshed(
            priceCacheWritePerToken,
            previous?.cacheWritePricePerMTok,
            latest.cacheWritePricePerMTok,
        ),
    )
}

private fun samePrice(a: Double, b: Double): Boolean =
    kotlin.math.abs(a - b) <= 1e-9 * maxOf(kotlin.math.abs(a), kotlin.math.abs(b))

/** [withRefreshedPrices] for every model of every provider, matched the way an import matches. */
fun Settings.withRefreshedModelPrices(previous: ModelMetadataCache, latest: ModelMetadataCache): Settings = copy(
    providers = providers.map { provider ->
        val keys = ModelsDevProviderMap.keysFor(provider.name)
        provider.models.fold(provider) { current, model ->
            val repriced = model.withRefreshedPrices(
                previous = ModelMetadataMatcher.find(previous.entries, keys, model.modelId),
                latest = ModelMetadataMatcher.find(latest.entries, keys, model.modelId),
            )
            if (repriced == model) current else current.editModel(repriced)
        }
    },
)

/** Candidate models.dev section keys for the provider that owns [model] (empty when unknown). */
fun Settings.providerKeysForModel(model: Model): List<String> {
    val provider = providers.firstOrNull { candidate ->
        candidate.models.any { it.id == model.id }
    } ?: return emptyList()
    return ModelsDevProviderMap.keysFor(provider.name)
}

/**
 * Read-time lookup used by consumers (compaction budgets, cost math) that hold a [Settings]
 * but not a provider reference. Defaults to the process-wide runtime cache.
 *
 * [allowGlobalFallback] exists because the global exact-id match is a
 * convenience for PRICING (a model id is usually unique enough) but a lie for a CONTEXT WINDOW:
 * a local 8K server that happens to be named `gpt-4o-mini` inherited the cloud entry's ~128K
 * window, so compaction fired at 90% of 128K, the usage meter read ~6%, and the request was
 * rejected long before either noticed. Budget decisions pass false.
 */
fun Settings.metadataFor(
    model: Model,
    cache: ModelMetadataCache = ModelMetadataRuntime.cache,
    allowGlobalFallback: Boolean = true,
): ModelMetadata? = ModelMetadataMatcher.find(
    entries = cache.entries,
    providerKeys = providerKeysForModel(model),
    modelId = model.modelId,
    allowGlobalFallback = allowGlobalFallback,
)


/**
 * Context window for [model] used by budgeting: the explicit value first, then live metadata
 * scoped to this model's provider; null when neither knows - callers keep their existing
 * defaults.
 *
 * Provider-scoped only. The global exact-id match is fine for price, but
 * handing a cloud entry's window to a same-named local server broke every budget that reads this.
 *
 * A model on the phone answers with the context its last request really got from the engine
 * (the loaded or planned size, recorded at request time); null until it made one. The size stored
 * with such a model is only shown on screen.
 */
fun Settings.resolveContextLength(
    model: Model,
    cache: ModelMetadataCache = ModelMetadataRuntime.cache,
): Int? {
    if (model.isOnDevice(this)) return me.rerere.rikkahub.data.ai.local.OnDeviceFacts.contextOf(model.id)
    return model.contextLength ?: metadataFor(model, cache, allowGlobalFallback = false)?.contextLength
}

/**
 * Compact label for pickers and result rows: "1M ctx  ·  $0.15/M in  ·  $0.6/M out".
 * Null when nothing is known (callers render no badge). Pure; USD per million tokens.
 */
fun formatModelMetadataBadge(model: Model): String? {
    val parts = buildList {
        model.contextLength?.let { add(if (it >= 1_000_000) "${it / 1_000_000}M ctx" else "${it / 1_000}K ctx") }
        model.pricePromptPerToken?.let { add("$" + trimPrice(it * TOKENS_PER_MILLION) + "/M in") }
        model.priceCompletionPerToken?.let { add("$" + trimPrice(it * TOKENS_PER_MILLION) + "/M out") }
    }
    return if (parts.isEmpty()) null else parts.joinToString("  \u00b7  ")
}

/** Two decimals max, trailing ".0" trimmed; millis rounded away. */
private fun trimPrice(value: Double): String {
    val rounded = kotlin.math.round(value * 100) / 100
    return if (rounded % 1.0 == 0.0) rounded.toLong().toString() else rounded.toString()
}
