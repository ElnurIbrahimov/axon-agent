package me.rerere.common.backoff

/**
 * The pure exponential-with-cap rule that
 * `SearchEngineGate` and the MCP reconnect loop each re-implemented.
 *
 * Domain-specific retry policies stay where they are: `StreamRetryBudget` (jitter + total wait
 * budget), Gemini account retry (server `Retry-After`) and Telegram backoff (its own error
 * classification). Only the "double `base` for `attempt - 1` steps, cap at `max`" shape is
 * shared.
 *
 * @param attempt 1-based attempt/failure count; 0 or negative means "no delay yet".
 * @param baseMs delay for the first attempt.
 * @param maxMs upper bound.
 * @param doublingsBeforeCap safety stop so a huge attempt cannot loop for long.
 */
fun exponentialBackoffMs(
    attempt: Int,
    baseMs: Long,
    maxMs: Long,
    doublingsBeforeCap: Int = 10,
): Long {
    require(baseMs >= 0L) { "baseMs must be >= 0" }
    require(maxMs >= 0L) { "maxMs must be >= 0" }
    if (attempt <= 0) return 0L
    var value = baseMs.coerceAtMost(maxMs)
    repeat((attempt - 1).coerceAtMost(doublingsBeforeCap)) {
        value = if (value > maxMs / 2) maxMs else value * 2
    }
    return value.coerceAtMost(maxMs)
}
