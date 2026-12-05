package me.rerere.rikkahub.web

import java.security.SecureRandom

/**
 * Pairing-code bootstrap for the web companion.
 *
 * Typing the shared access password on a laptop/TV keyboard is the step users skip or
 * reuse badly. Instead the phone shows a short numeric code (2-minute TTL, one active code,
 * at most three guesses) and the browser exchanges it for its own named session token. The
 * code is never a long-lived credential: it dies on first use, on expiry, or after the
 * guess budget is spent.
 *
 * State lives in the app process (see [PairingCodeHub]); the settings screen mints and shows
 * the code, the unauthenticated `/api/auth/pair` route consumes it.
 */
internal class PairingCodes(
    private val ttlMillis: Long = TTL_MILLIS,
    private val maxAttempts: Int = MAX_ATTEMPTS,
    private val now: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
) {
    internal data class ActiveCode(val code: String, val expiresAt: Long) {
        fun remainingMillis(nowMillis: Long): Long = (expiresAt - nowMillis).coerceAtLeast(0)
    }

    private val lock = Any()
    private var active: ActiveCode? = null
    private var attempts = 0

    /** Mints a fresh code. Any previously displayed code stops working immediately. */
    fun create(): ActiveCode = synchronized(lock) {
        val code = "%06d".format(random.nextInt(1_000_000))
        val fresh = ActiveCode(code = code, expiresAt = now() + ttlMillis)
        active = fresh
        attempts = 0
        fresh
    }

    /** The code to display, or null when there is none / it has expired. */
    fun activeOrNull(): ActiveCode? = synchronized(lock) {
        pruneExpired()
        active
    }

    /**
     * Validates and consumes [candidate]. Success is single-use; a wrong guess uses up the
     * budget, and spending it invalidates the code so a LAN attacker cannot grind 10^6
     * combinations with unlimited attempts.
     */
    fun consume(candidate: String, nowMillis: Long = now()): Boolean = synchronized(lock) {
        pruneExpired(nowMillis)
        val current = active ?: return@synchronized false
        val normalized = candidate.filter(Char::isDigit)
        // A submission with no digits at all (empty field, junk pasted) is not a guess: it
        // must not burn the budget, or a fumbled submit would invalidate a valid code.
        if (normalized.isEmpty()) return@synchronized false
        if (normalized == current.code) {
            active = null
            attempts = 0
            return@synchronized true
        }
        attempts += 1
        if (attempts >= maxAttempts) {
            active = null
            attempts = 0
        }
        false
    }

    fun clear() = synchronized(lock) {
        active = null
        attempts = 0
    }

    private fun pruneExpired(nowMillis: Long = now()) {
        if (active != null && active!!.expiresAt <= nowMillis) {
            active = null
            attempts = 0
        }
    }

    private companion object {
        /** Two minutes is long enough to walk to a laptop, short enough to matter little. */
        const val TTL_MILLIS = 2L * 60_000L

        /** Wrong guesses allowed before the code dies; also the brute-force floor. */
        const val MAX_ATTEMPTS = 3
    }
}

/** Process-wide pairing state shared by the settings screen and the Ktor route. */
internal object PairingCodeHub {
    val codes = PairingCodes()
}
