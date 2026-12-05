package me.rerere.rikkahub.service

/**
 * Phase 7.4 - per-chat inbound burst limiter for the Telegram bot. A whitelisted chat
 * (or a compromised account in it) could otherwise start one LLM turn per message with
 * no ceiling. Sliding-window counter per chat: over-budget messages get ONE polite
 * refusal notice per window, then are dropped silently so the refusal itself cannot be
 * used to amplify outbound traffic.
 *
 * Stateless across restarts by design - this is burst suppression, not a quota ledger.
 */
internal class InboundRateLimiter(
    private val maxPerWindow: Int = 20,
    private val windowMs: Long = 60_000L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class Decision { ALLOW, DENY_NOTIFY, DENY_SILENT }

    private class Bucket(var windowStart: Long, var count: Int, var notified: Boolean)

    private val buckets = HashMap<Long, Bucket>()
    private val lock = Any()

    fun check(chatId: Long): Decision = synchronized(lock) {
        val t = now()
        if (buckets.size > 256) pruneLocked(t)
        val bucket = buckets[chatId]
        if (bucket == null || t - bucket.windowStart >= windowMs) {
            buckets[chatId] = Bucket(t, 1, false)
            return@synchronized Decision.ALLOW
        }
        bucket.count += 1
        if (bucket.count <= maxPerWindow) {
            Decision.ALLOW
        } else if (!bucket.notified) {
            bucket.notified = true
            Decision.DENY_NOTIFY
        } else {
            Decision.DENY_SILENT
        }
    }

    private fun pruneLocked(nowMs: Long) {
        buckets.entries.removeAll { nowMs - it.value.windowStart >= windowMs }
    }
}
