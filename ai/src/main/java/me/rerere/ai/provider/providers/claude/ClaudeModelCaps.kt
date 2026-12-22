package me.rerere.ai.provider.providers.claude

/**
 * What a Claude model accepts for thinking, effort and sampling. Anthropic's rules moved per
 * model in 2025-2026 (adaptive thinking, "disabled" rejected on the newest models, sampling
 * parameters removed), so choosing by server sent requests the newest models reject with a
 * 400. Matched by model id; an id that is not a known Claude family returns null and the
 * caller keeps its per-host behaviour.
 *
 * Sources, checked 2026-12-22: Anthropic's "Thinking configuration" page (its per-model table) and
 * MiniMax's "Anthropic SDK" page, for the MiniMax models that always think ([miniMaxCapsFor]).
 */
internal enum class ClaudeOff {
    /** Thinking cannot be turned off: send no `thinking` and the lowest effort. */
    OMIT_LOW_EFFORT,

    /** `{type: "between_tools"}` is the off switch (Sonnet 5.5 only; the rest answer 400); no other thinking fields. */
    BETWEEN_TOOLS,

    /** `{type: "disabled"}`. */
    DISABLED,
}

internal data class ClaudeCaps(
    /** Adaptive thinking (`{type: "adaptive"}` + `output_config.effort`); false = `budget_tokens`. */
    val adaptive: Boolean,
    val off: ClaudeOff,
    /** Effort levels the model accepts, lowest first; empty when effort is not sent. */
    val efforts: List<String>,
    /** temperature / top_p may be sent (only ever with thinking off). */
    val samplingAllowed: Boolean,
    /** false: the host thinks by itself; only the effort is said, no `thinking` field is sent. */
    val thinkingField: Boolean = true,
)

private val ALL_EFFORTS = listOf("low", "medium", "high", "xhigh", "max")
private val NO_XHIGH = listOf("low", "medium", "high", "max")

/** The caps of [modelId], or null when it is not a recognisable Claude model id. */
internal fun claudeCapsFor(modelId: String): ClaudeCaps? {
    val id = modelId.lowercase()
        .substringAfterLast('/')
        .substringBefore('@')
        .removePrefix("us.").removePrefix("eu.").removePrefix("apac.").removePrefix("global.")
        .removePrefix("anthropic.")
    val tokens = id.split('-', '.', '_', ':').filter { it.isNotEmpty() }
    val family = tokens.firstOrNull { it in FAMILIES } ?: return null
    if ("claude" !in tokens && family != "fable" && family != "mythos") return null
    // Version numbers are short; dates (20251101) and build suffixes are not.
    val numbers = tokens.filter { it.all(Char::isDigit) && it.length <= 2 }.map { it.toInt() }
    val major = numbers.getOrNull(0) ?: return null
    val minor = numbers.getOrNull(1) ?: 0
    val version = major * 10 + minor.coerceAtMost(9)
    return when (family) {
        "fable", "mythos" -> ClaudeCaps(true, ClaudeOff.OMIT_LOW_EFFORT, ALL_EFFORTS, samplingAllowed = false)
        "opus" -> when {
            version >= 55 -> ClaudeCaps(true, ClaudeOff.OMIT_LOW_EFFORT, ALL_EFFORTS, samplingAllowed = false)
            version >= 47 -> ClaudeCaps(true, ClaudeOff.DISABLED, ALL_EFFORTS, samplingAllowed = false)
            version == 46 -> ClaudeCaps(true, ClaudeOff.DISABLED, NO_XHIGH, samplingAllowed = true)
            else -> ClaudeCaps(false, ClaudeOff.DISABLED, emptyList(), samplingAllowed = true)
        }
        "sonnet" -> when {
            version >= 56 -> ClaudeCaps(true, ClaudeOff.OMIT_LOW_EFFORT, ALL_EFFORTS, samplingAllowed = false)
            version == 55 -> ClaudeCaps(true, ClaudeOff.BETWEEN_TOOLS, ALL_EFFORTS, samplingAllowed = false)
            version >= 50 -> ClaudeCaps(true, ClaudeOff.DISABLED, ALL_EFFORTS, samplingAllowed = false)
            version == 46 -> ClaudeCaps(true, ClaudeOff.DISABLED, NO_XHIGH, samplingAllowed = true)
            else -> ClaudeCaps(false, ClaudeOff.DISABLED, emptyList(), samplingAllowed = true)
        }
        "haiku" -> when {
            version >= 55 -> ClaudeCaps(true, ClaudeOff.DISABLED, ALL_EFFORTS, samplingAllowed = false)
            else -> ClaudeCaps(false, ClaudeOff.DISABLED, emptyList(), samplingAllowed = true)
        }
        else -> null
    }
}

private val FAMILIES = setOf("opus", "sonnet", "haiku", "fable", "mythos")

/**
 * MiniMax's always-thinking models (M4, M4-Highspeed, M3.1-Flash), by id; null for M3 and older, which
 * take the classic shape. They refuse `disabled`, and read the depth only from `output_config.effort`:
 * left out, they think at `max`.
 */
internal fun miniMaxCapsFor(modelId: String): ClaudeCaps? {
    val tokens = modelId.lowercase().substringAfterLast('/').split('-', '_', ':').filter { it.isNotEmpty() }
    if (tokens.firstOrNull() != "minimax") return null
    val version = tokens.getOrNull(1)?.removePrefix("m")?.toFloatOrNull() ?: return null
    val alwaysThinks = version >= 4f || (version >= 3.1f && "flash" in tokens)
    return if (alwaysThinks) ClaudeCaps(true, ClaudeOff.OMIT_LOW_EFFORT, ALL_EFFORTS, samplingAllowed = false, thinkingField = false) else null
}

/** What [modelId] takes on an Anthropic-shaped host. */
internal fun thinkingCapsFor(modelId: String): ClaudeCaps? = claudeCapsFor(modelId) ?: miniMaxCapsFor(modelId)

/**
 * [effort] if the model accepts it, else the nearest lower level it does accept (falling back
 * to the lowest). Null caps keep the requested value.
 */
internal fun clampClaudeEffort(effort: String, caps: ClaudeCaps?): String {
    if (caps == null || caps.efforts.isEmpty() || effort in caps.efforts) return effort
    val order = ALL_EFFORTS
    val wanted = order.indexOf(effort).takeIf { it >= 0 } ?: return caps.efforts.first()
    return (wanted downTo 0).map { order[it] }.firstOrNull { it in caps.efforts } ?: caps.efforts.first()
}
