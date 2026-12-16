package me.rerere.rikkahub

import java.util.UUID

/**
 * In-process trust marker for own-surface quick-action launches.
 *
 * The exported quick-action family is gated to trusted callers, but on API <= 33 a launch
 * from our own process has NO attributable caller: getCallingPackage() returns null for
 * every non-result start, and launchedFromPackage only exists on API 34+. So QS tiles
 * (our service), the quick-ask window (our activity) and the widget voice button would
 * resolve to null and be silently dropped.
 *
 * Our surfaces therefore arm this handoff immediately before starting RouteActivity and
 * attach the returned nonce; a matching (action, nonce) pair proves the launch originated
 * in this process. The nonce is random and only ever travels through our own intents, so
 * an external caller cannot claim it. Kept deliberately tiny: one pending pair,
 * single-shot (claim clears it).
 */
object QuickActionHandoff {
    const val EXTRA_NONCE = "me.rerere.rikkahub.extra.QUICK_ACTION_NONCE"

    /** The OAuth redirect activities' handoff: they open a provider's settings page. */
    const val PROVIDER_SETTINGS = "me.rerere.rikkahub.handoff.PROVIDER_SETTINGS"

    @Volatile
    private var armedAction: String? = null

    @Volatile
    private var armedNonce: String? = null

    /** Arm the next own-process launch of [action]; returns the nonce to attach. */
    fun arm(action: String): String {
        val nonce = UUID.randomUUID().toString()
        armedAction = action
        armedNonce = nonce
        return nonce
    }

    /** Claim a matching (action, nonce) pair. True = this launch originated here. */
    fun claim(action: String?, nonce: String?): Boolean {
        if (action == null || nonce == null) return false
        if (armedAction == action && armedNonce == nonce) {
            armedAction = null
            armedNonce = null
            return true
        }
        return false
    }
}
