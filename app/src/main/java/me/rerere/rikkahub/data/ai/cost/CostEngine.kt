package me.rerere.rikkahub.data.ai.cost

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneOffset
import kotlin.math.round

/**
 * Aggregated token counts for one grouping (day + model + conversation). [providerReportedCostUsd]
 * carries the sum of provider-reported per-message costs (OpenRouter `usage.cost`) when the
 * providers supply them; it always wins over local computation because it is exact.
 */
data class CostTokens(
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    /** The one-hour part of [cacheWriteTokens]. */
    val cacheWrite1hTokens: Long = 0,
    val providerReportedCostUsd: Double = 0.0,
)

/**
 * [estimated] is true when any part needed a fallback: cached tokens priced at the full input
 * rate because no cache-read price is known for the model. Provider-reported costs and fully
 * priced local computations are exact.
 */
data class CostEstimate(
    val usd: Double,
    val estimated: Boolean,
)

/**
 * Pure cost math over aggregated tokens. Prices live on [Model] per token; models.dev
 * metadata (USD per million) is converted at apply time. Returns null when the inputs are
 * not priceable at all (no price for a non-zero component) - callers render "-" and exclude
 * the bucket from USD totals rather than inventing a number.
 */
object CostEngine {

    /** Anthropic's 5-minute cache write rate relative to input, used when no write price is known. */
    const val CACHE_WRITE_FALLBACK_MULTIPLIER = 1.25

    /** Anthropic's one-hour cache write rate relative to input. */
    const val CACHE_WRITE_1H_MULTIPLIER = 2.0

    fun estimate(tokens: CostTokens, model: Model?): CostEstimate? {
        if (tokens.providerReportedCostUsd > 0.0) {
            return CostEstimate(tokens.providerReportedCostUsd, estimated = false)
        }
        if (model == null) return null
        val prompt = tokens.promptTokens.coerceAtLeast(0)
        val cached = tokens.cachedTokens.coerceAtLeast(0).coerceAtMost(prompt)
        val nonCached = prompt - cached
        val completion = tokens.completionTokens.coerceAtLeast(0)
        if (nonCached == 0L && cached == 0L && completion == 0L) {
            return CostEstimate(0.0, estimated = false)
        }

        var estimated = false
        var usd = 0.0
        // Cache-write tokens are part of the prompt and billed above the input rate: 5-minute
        // writes at the model's write price when known, else 1.25x input flagged as an
        // estimate; one-hour writes at 2x input.
        val writes = tokens.cacheWriteTokens.coerceAtLeast(0).coerceAtMost(nonCached)
        val writes1h = tokens.cacheWrite1hTokens.coerceAtLeast(0).coerceAtMost(writes)
        val plain = nonCached - writes
        if (plain > 0L) {
            val price = model.pricePromptPerToken ?: return null
            usd += plain * price
        }
        if (writes > 0L) {
            val inputPrice = model.pricePromptPerToken ?: return null
            val writePrice = model.priceCacheWritePerToken
            if (writePrice == null && writes > writes1h) estimated = true
            usd += (writes - writes1h) * (writePrice ?: inputPrice * CACHE_WRITE_FALLBACK_MULTIPLIER)
            usd += writes1h * inputPrice * CACHE_WRITE_1H_MULTIPLIER
        }
        if (cached > 0L) {
            val cachedPrice = model.priceCachedPromptPerToken
            if (cachedPrice == null) estimated = true
            val price = cachedPrice ?: model.pricePromptPerToken ?: return null
            usd += cached * price
        }
        if (completion > 0L) {
            val price = model.priceCompletionPerToken ?: return null
            usd += completion * price
        }
        return CostEstimate(usd, estimated)
    }

    /**
     * Wire-up round - estimated cache savings for one bucket: what the cached prompt tokens
     * would have cost at the full input rate minus what they actually cost at the
     * cache-read rate. Null (never fabricated) when the model, either price, or the cached
     * count is missing; a negative delta (cached priced ABOVE input) clamps to zero.
     */
    fun cacheSavingsUsd(tokens: CostTokens, model: Model?): Double? {
        val cached = tokens.cachedTokens.coerceAtLeast(0)
        if (cached == 0L || model == null) return null
        val fullPrice = model.pricePromptPerToken ?: return null
        val cachePrice = model.priceCachedPromptPerToken ?: return null
        return cached * (fullPrice - cachePrice).coerceAtLeast(0.0)
    }

    /** DeepSeek's peak rate relative to its off-peak rate (the one models.dev lists). */
    const val DEEPSEEK_PEAK_MULTIPLIER = 2.0

    /**
     * DeepSeek's own API bills peak hours at twice the off-peak rate (its pricing page, checked
     * 2026-11-22): 01:00-04:00 and 06:00-10:00 UTC, Monday to Friday. Chinese public holidays are
     * off-peak there; the app does not know them, so a holiday weekday counts as peak.
     */
    fun deepSeekPeakMultiplier(at: Instant): Double {
        val utc = at.atZone(ZoneOffset.UTC)
        if (utc.dayOfWeek == DayOfWeek.SATURDAY || utc.dayOfWeek == DayOfWeek.SUNDAY) return 1.0
        val hour = utc.hour
        return if (hour in 1..3 || hour in 6..9) DEEPSEEK_PEAK_MULTIPLIER else 1.0
    }

    /**
     * [usage] of one request to DeepSeek's own API, with its cost at the hour it ran written into
     * [TokenUsage.cost], where it wins like a provider-reported cost ([estimate]) for the chat
     * total, the budget caps and the cost page. The model's prices are the off-peak ones
     * models.dev lists. Any other provider, a usage that already has a cost, an unpriced model or
     * an estimate (no cache price) is returned unchanged.
     */
    fun withDeepSeekHourCost(
        provider: ProviderSetting,
        model: Model,
        usage: TokenUsage?,
        at: Instant = Instant.now(),
    ): TokenUsage? {
        if (usage == null || usage.cost != null || !isDeepSeekOwnApi(provider)) return usage
        val offPeak = estimate(
            CostTokens(
                promptTokens = usage.promptTokens.toLong(),
                completionTokens = usage.completionTokens.toLong(),
                cachedTokens = usage.cachedTokens.toLong(),
                cacheWriteTokens = usage.cacheWriteTokens.toLong(),
                cacheWrite1hTokens = usage.cacheWrite1hTokens.toLong(),
            ),
            model,
        ) ?: return usage
        if (offPeak.estimated) return usage
        return usage.copy(cost = offPeak.usd * deepSeekPeakMultiplier(at))
    }

    private fun isDeepSeekOwnApi(provider: ProviderSetting): Boolean =
        provider is ProviderSetting.OpenAI &&
            provider.baseUrl.toHttpUrlOrNull()?.host?.lowercase()?.endsWith("api.deepseek.com") == true

    /** Compact USD label: "$0.031", "<$0.01", "$4", "$123" - never more than 2 decimals. */
    fun formatUsd(usd: Double): String = when {
        usd <= 0.0 -> "$0"
        usd < 0.01 -> "<$0.01"
        usd < 100.0 -> {
            val rounded = round(usd * 100) / 100
            if (rounded % 1.0 == 0.0) "$" + rounded.toLong() else "$" + rounded.toString()
        }
        else -> "$" + round(usd).toLong().toString()
    }
}

/**
 * What a conversation has cost so far: each message's usage priced with the model that wrote
 * it (the provider's own figure when it gave one). Null when nothing in it could be priced.
 * [CostEstimate.estimated] is true when any part needed a fallback price.
 */
fun conversationCost(
    messages: List<me.rerere.ai.ui.UIMessage>,
    modelFor: (kotlin.uuid.Uuid?) -> Model?,
): CostEstimate? {
    var usd = 0.0
    var priced = false
    var estimated = false
    for (message in messages) {
        val usage = message.usage ?: continue
        val estimate = usageCost(usage, modelFor(message.modelId))
        if (estimate == null) {
            // Paid for, but its model has no price now: the total is a floor.
            estimated = true
            continue
        }
        usd += estimate.usd
        priced = true
        estimated = estimated || estimate.estimated
    }
    return if (priced) CostEstimate(usd, estimated) else null
}

/** One message's usage priced with [model] (the provider's own figure when it gave one); null when it has no price. */
fun usageCost(usage: TokenUsage, model: Model?): CostEstimate? = CostEngine.estimate(
    CostTokens(
        promptTokens = usage.promptTokens.toLong(),
        completionTokens = usage.completionTokens.toLong(),
        cachedTokens = usage.cachedTokens.toLong(),
        cacheWriteTokens = usage.cacheWriteTokens.toLong(),
        cacheWrite1hTokens = usage.cacheWrite1hTokens.toLong(),
        providerReportedCostUsd = usage.cost ?: 0.0,
    ),
    model,
)
