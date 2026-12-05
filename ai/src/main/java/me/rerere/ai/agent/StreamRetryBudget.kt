package me.rerere.ai.agent

/**
 * The first agent-layer policy moved out of `:app`.
 *
 * Stream retry timing is pure policy: linear backoff, a capped provider hint
 * (Retry-After seconds embedded in the error body/message), bounded jitter, and a total
 * wait budget so a persistently failing provider surfaces instead of stacking delays until
 * the turn's wall-clock cap. It depends only on [Throwable], so it lives in `:ai` where a
 * future `:agent` module can reuse it and where it is tested without Android.
 */
object StreamRetryBudget {
    /** Linear backoff step (attempt 0 waits one step). */
    const val INITIAL_DELAY_MS = 750L

    /** Per-attempt backoff ceiling. */
    const val MAX_DELAY_MS = 4_000L

    /** Accumulated retry wait allowed within one turn. */
    const val TOTAL_WAIT_CAP_MS = 30_000L

    /** A provider hint is capped so a hostile/broken value cannot stall the turn. */
    const val RETRY_AFTER_CAP_MS = 30_000L

    /** Maximum jitter added on top of a delay (breaks synchronized retry storms). */
    const val MAX_JITTER_MS = 250L

    /**
     * Compose the delay: the provider hint overrides linear backoff, jitter is bounded, and
     * everything stays under the hint cap + jitter.
     */
    fun delayMs(
        retryAttempt: Long,
        retryAfterMs: Long? = null,
        jitterMs: Long = 0L,
    ): Long {
        val base = ((retryAttempt + 1) * INITIAL_DELAY_MS).coerceAtMost(MAX_DELAY_MS)
        val hint = retryAfterMs?.takeIf { it > 0 }?.coerceAtMost(RETRY_AFTER_CAP_MS)
        val boundedJitter = jitterMs.coerceIn(0L, MAX_JITTER_MS)
        return ((hint ?: base) + boundedJitter).coerceAtMost(RETRY_AFTER_CAP_MS + MAX_JITTER_MS)
    }

    /** True when the next delay still fits inside the accumulated-wait budget. */
    fun withinBudget(
        waitedMs: Long,
        delayMs: Long,
        capMs: Long = TOTAL_WAIT_CAP_MS,
    ): Boolean = waitedMs + delayMs <= capMs

    /**
     * Extract a Retry-After hint from a provider failure. Providers surface it either as
     * JSON (`"retry_after": 5`, `retry_after_seconds`) or as text ("retry after 5 seconds");
     * the cause chain is searched so wrapped errors still yield the hint.
     */
    fun retryAfterMillis(failure: Throwable): Long? {
        // The server's own header (kept on the exception) wins over text in the message.
        generateSequence(failure) { it.cause }
            .take(8)
            .firstNotNullOfOrNull { (it as? me.rerere.ai.util.HttpException)?.retryAfterMs }
            ?.let { return it }
        val pattern = Regex(
            """retry[_ -]?after(?:[_ -]?seconds)?["']?\s*[:=]?\s*(\d{1,4})""",
            RegexOption.IGNORE_CASE,
        )
        generateSequence(failure) { it.cause }
            .take(8)
            .mapNotNull { it.message }
            .forEach { message ->
                val match = pattern.find(message) ?: return@forEach
                val seconds = match.groupValues[1].toLongOrNull() ?: return@forEach
                return seconds * 1_000L
            }
        return null
    }
}
