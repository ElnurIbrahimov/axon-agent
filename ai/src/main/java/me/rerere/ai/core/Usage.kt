package me.rerere.ai.core

import kotlinx.serialization.Serializable

@Serializable
data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val totalTokens: Int = 0,
    // Prompt-cache WRITE tokens (Anthropic cache_creation_input_tokens;
    // billed above the plain input rate). Defaulted so older persisted messages decode.
    val cacheWriteTokens: Int = 0,
    // Provider-reported generation cost in USD (OpenRouter `usage.cost`). Null when the
    // provider doesn't report it. Nullable + defaulted so older persisted messages decode fine.
    val cost: Double? = null,
    // The prompt of the LAST model request behind this usage: the context the conversation
    // now fills. On a multi-step turn promptTokens is the sum of every step's prompt (what was
    // billed), which over-reads the context. 0 = not recorded (a single request, or older
    // data): read promptTokens instead. Defaulted so older persisted messages decode.
    val lastRequestPromptTokens: Int = 0,
    // Thinking tokens inside completionTokens (OpenAI/DeepSeek completion_tokens_details,
    // Responses output_tokens_details, Claude output_tokens_details.thinking_tokens); 0 when
    // the provider does not say. Defaulted so older persisted messages decode.
    val reasoningTokens: Int = 0,
    // The part of cacheWriteTokens written with the one-hour lifetime (Anthropic
    // cache_creation.ephemeral_1h_input_tokens; billed at 2x input). Defaulted for old data.
    val cacheWrite1hTokens: Int = 0,
)

fun TokenUsage?.merge(other: TokenUsage): TokenUsage {
    val promptTokens = if (other.promptTokens > 0) {
        other.promptTokens
    } else {
        this?.promptTokens ?: 0
    }
    val completionTokens = if (other.completionTokens > 0) {
        other.completionTokens
    } else {
        this?.completionTokens ?: 0
    }
    // Never discard a provider-reported total. It can include
    // tokens the prompt/completion split does not (reasoning, audio, tool internals), so
    // recomputing prompt+completion silently used to under-report usage/cost. Fall back to
    // the previous total, then to the sum only when the provider reported nothing.
    val totalTokens = when {
        other.totalTokens > 0 -> other.totalTokens
        (this?.totalTokens ?: 0) > 0 -> this?.totalTokens ?: 0
        else -> promptTokens + completionTokens
    }
    val cachedTokens = if (other.cachedTokens > 0) {
        other.cachedTokens
    } else {
        this?.cachedTokens ?: 0
    }
    val cacheWriteTokens = if (other.cacheWriteTokens > 0) {
        other.cacheWriteTokens
    } else {
        this?.cacheWriteTokens ?: 0
    }
    val cost = other.cost ?: this?.cost
    val reasoningTokens = if (other.reasoningTokens > 0) other.reasoningTokens else this?.reasoningTokens ?: 0
    val cacheWrite1hTokens = if (other.cacheWrite1hTokens > 0) other.cacheWrite1hTokens else this?.cacheWrite1hTokens ?: 0
    // A fresh prompt report makes promptTokens the live figure again, so a last-request value
    // stamped on an earlier turn total must not outlive it.
    val lastRequestPromptTokens = if (other.promptTokens > 0 || other.lastRequestPromptTokens > 0) {
        other.lastRequestPromptTokens
    } else {
        this?.lastRequestPromptTokens ?: 0
    }
    return TokenUsage(
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        totalTokens = totalTokens,
        cachedTokens = cachedTokens,
        cacheWriteTokens = cacheWriteTokens,
        cost = cost,
        lastRequestPromptTokens = lastRequestPromptTokens,
        reasoningTokens = reasoningTokens,
        cacheWrite1hTokens = cacheWrite1hTokens,
    )
}

/**
 * Element-wise sum for the STEPS of one turn. [merge] is
 * replace-on-non-zero, which is right inside a stream (providers resend cumulative usage) and
 * wrong across steps: the loop reuses one assistant message, so step N's usage overwrote step
 * N-1's and a ten-step turn reported roughly its last call's spend. Cost sums only when a
 * provider actually reported it, so an unknown cost never silently becomes 0.
 *
 * [TokenUsage.lastRequestPromptTokens] is not summed: the later side's request is the latest
 * one. A single step leaves it at 0, and then that step's own promptTokens is its prompt.
 */
operator fun TokenUsage.plus(other: TokenUsage): TokenUsage = TokenUsage(
    promptTokens = promptTokens + other.promptTokens,
    completionTokens = completionTokens + other.completionTokens,
    cachedTokens = cachedTokens + other.cachedTokens,
    totalTokens = totalTokens + other.totalTokens,
    cacheWriteTokens = cacheWriteTokens + other.cacheWriteTokens,
    reasoningTokens = reasoningTokens + other.reasoningTokens,
    cacheWrite1hTokens = cacheWrite1hTokens + other.cacheWrite1hTokens,
    cost = when {
        cost == null && other.cost == null -> null
        else -> (cost ?: 0.0) + (other.cost ?: 0.0)
    },
    lastRequestPromptTokens = other.lastRequestPromptTokens.takeIf { it > 0 }
        ?: other.promptTokens.takeIf { it > 0 }
        ?: lastRequestPromptTokens,
)
