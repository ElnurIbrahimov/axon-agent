package me.rerere.rikkahub.data.ai.mcp

import okhttp3.HttpUrl

/**
 * Redirect policy for MCP OAuth metadata GETs: a redirect is followed only
 * when it stays on the same origin (scheme + host + port); everything else is refused, and the
 * hop count is capped. Pure and unit-tested; the transport must be built with
 * `followRedirects(false)` so every hop lands here (see McpOAuthDiscoveryClient).
 */
internal object McpRedirectPolicy {

    const val DEFAULT_MAX_HOPS = 3

    sealed interface Decision {
        /** Not a redirect (or no Location header) - return the response as-is. */
        data object NotARedirect : Decision

        /** Redirect to the same origin within the hop cap - re-request [target]. */
        data class Follow(val target: HttpUrl) : Decision

        /** Redirect must not be followed; refuse with [reason]. */
        data class Refuse(val reason: String) : Decision
    }

    fun decide(
        current: HttpUrl,
        code: Int,
        location: String?,
        hops: Int,
        maxHops: Int = DEFAULT_MAX_HOPS,
    ): Decision {
        if (code !in 300..399 || location == null) return Decision.NotARedirect
        if (hops >= maxHops) return Decision.Refuse("too many redirects")
        val target = current.resolve(location)
            ?: return Decision.Refuse("unresolvable redirect target")
        if (target.scheme != current.scheme || target.host != current.host || target.port != current.port) {
            return Decision.Refuse("cross-origin redirect to ${target.host}")
        }
        return Decision.Follow(target)
    }
}
