package me.rerere.rikkahub.workflow.trigger

/**
 * The notification judge is one LLM call per posted notification. A chatty
 * app with a matching condition could call the model hundreds of times an hour, and a broken
 * provider made every notification pay an 8-second timeout.
 *
 * This bounds the judge without changing its fail-open contract:
 *  - a verdict is cached for [cacheTtlMs] per full notification signature (app + title +
 *    text + condition), so a repeated notification costs nothing;
 *  - at most [maxPerMinute] calls are made in any rolling minute;
 *  - [maxConsecutiveFailures] failures in a row trip a [failureCooldownMs] cooldown during
 *    which the judge is skipped entirely.
 * Every refusal path means "do not call the model"; the caller then keeps the workflow firing
 * (fail-open), which is the same answer an unparseable verdict produces today.
 */
internal class NotificationJudgeBudget(
    private val maxPerMinute: Int = 10,
    private val maxConsecutiveFailures: Int = 3,
    private val failureCooldownMs: Long = 10 * 60_000L,
    private val cacheTtlMs: Long = 10 * 60_000L,
    private val cacheCapacity: Int = 64,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private data class Entry(val verdict: Boolean, val at: Long)

    private val cache = object : LinkedHashMap<String, Entry>(cacheCapacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > cacheCapacity
    }

    private val callTimes = ArrayDeque<Long>()
    private var consecutiveFailures = 0
    private var trippedUntilMs = 0L

    fun cached(key: String): Boolean? {
        synchronized(this) {
            val entry = cache[key] ?: return null
            if (now() - entry.at > cacheTtlMs) {
                cache.remove(key)
                return null
            }
            return entry.verdict
        }
    }

    /** True when a call is allowed right now (not tripped and under the minute budget). */
    fun allowCall(): Boolean {
        synchronized(this) {
            val at = now()
            if (at < trippedUntilMs) return false
            while (callTimes.isNotEmpty() && at - callTimes.first() >= 60_000L) {
                callTimes.removeFirst()
            }
            if (callTimes.size >= maxPerMinute) return false
            callTimes.addLast(at)
            return true
        }
    }

    fun recordSuccess(key: String, verdict: Boolean) {
        synchronized(this) {
            consecutiveFailures = 0
            cache[key] = Entry(verdict, now())
        }
    }

    fun recordFailure() {
        synchronized(this) {
            consecutiveFailures += 1
            if (consecutiveFailures >= maxConsecutiveFailures) {
                trippedUntilMs = now() + failureCooldownMs
                consecutiveFailures = 0
            }
        }
    }

    /** Test/diagnostics hook: true while the failure cooldown is active. */
    fun isTripped(): Boolean = synchronized(this) { now() < trippedUntilMs }

    companion object {
        /** Stable cache key: identical notifications under the same condition share a verdict. */
        fun signature(
            condition: String,
            packageName: String?,
            title: String?,
            text: String?,
        ): String = listOf(condition, packageName.orEmpty(), title.orEmpty(), text.orEmpty())
            .joinToString("\u0000")
    }
}
