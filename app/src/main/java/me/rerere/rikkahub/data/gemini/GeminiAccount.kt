package me.rerere.rikkahub.data.gemini

import kotlinx.serialization.Serializable

/**
 * One signed-in Google account usable against Cloud Code Assist.
 *
 * [projectId] is the `cloudaicompanionProject` resolved once at sign-in through
 * loadCodeAssist / onboardUser. Every generate request has to carry it, so it is stored with the
 * tokens rather than rediscovered per request.
 */
@Serializable
data class GeminiAccount(
    val id: String,
    val name: String,
    val email: String = "",
    val projectId: String,
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
    val enabled: Boolean = true,
    val tokenStatus: GeminiTokenStatus = GeminiTokenStatus.UNKNOWN,
    val usage: GeminiUsageSnapshot? = null,
)

/**
 * What is left of the account's Code Assist quota.
 *
 * Cloud Code Assist reports quota per model rather than per account. [daily] and [weekly] are the
 * scarcest reading across every model the account can reach (what the account screen shows);
 * [models] keeps each model's own scarcest window, which is what decides whether a request for
 * that model can use this account.
 */
@Serializable
data class GeminiUsageSnapshot(
    val daily: GeminiUsageWindow? = null,
    val weekly: GeminiUsageWindow? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val models: Map<String, GeminiUsageWindow> = emptyMap(),
)

@Serializable
data class GeminiUsageWindow(
    val remainingFraction: Double,
    val resetsAt: Long? = null, // epoch seconds
)

@Serializable
enum class GeminiTokenStatus {
    UNKNOWN,
    AVAILABLE,
    EXPIRED,
    INVALID,
}

/** Used up, and its reset (when known) is still ahead. */
internal fun GeminiUsageWindow.isExhausted(nowMillis: Long): Boolean =
    remainingFraction <= 0.0 && (resetsAt == null || resetsAt * 1000 > nowMillis)

/**
 * Whether a request (for [model], when known) can use this account. With a per-model reading
 * only that model's quota counts, so an exhausted model leaves the others usable; a model the
 * report does not name is not gated. Without a model, or with a snapshot stored before per-model
 * readings existed, the account-wide windows decide.
 */
internal fun GeminiAccount.isAvailable(model: String? = null, nowMillis: Long = System.currentTimeMillis()): Boolean {
    if (!enabled || tokenStatus == GeminiTokenStatus.INVALID) return false
    val usage = usage ?: return true
    if (model != null && usage.models.isNotEmpty()) {
        return usage.models[model]?.isExhausted(nowMillis) != true
    }
    // A pooled account whose Code Assist quota is exhausted (and
    // whose reset is still ahead) must not be picked; the picker used to hand it out again
    // and the request failed outright while other accounts sat idle. Mirrors
    // CodexAccount.isAvailable.
    return listOfNotNull(usage.daily, usage.weekly).none { it.isExhausted(nowMillis) }
}
