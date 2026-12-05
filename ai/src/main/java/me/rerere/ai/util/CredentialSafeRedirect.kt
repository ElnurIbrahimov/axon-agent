package me.rerere.ai.util

import java.io.IOException
import me.rerere.common.http.await
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * Metadata calls (`/models`) send a provider API key in a
 * header, and the shared OkHttp client follows redirects. A configured base URL (or a
 * compromised proxy in front of it) could therefore answer 302 to another host and receive the
 * key on the second hop - the request the user approved was never that host's.
 *
 * This helper performs the redirect loop itself, so each hop is a decision point:
 *  - same origin (scheme+host+port): followed, headers unchanged (http->https and trailing
 *    slash normalisations still work);
 *  - different host: followed with every credential-shaped header removed, so the catalogue
 *    can still load from a CDN but the key never leaves its host;
 *  - more than [maxHops] hops: the last response is returned as-is.
 *
 * Only metadata calls use it. Inference calls let OkHttp follow redirects; the shared client's
 * [CrossOriginCredentialGuard] strips the same headers from any hop that leaves the original
 * origin (the configured baseUrl is a host the owner chose, a host it redirects to is not).
 */
suspend fun OkHttpClient.awaitCredentialSafe(
    request: Request,
    maxHops: Int = 3,
): Response {
    // A derived client so this call never follows a hop on its own; every redirect comes back
    // to us and goes through the policy below.
    val hopClient = if (followRedirects || followSslRedirects) {
        newBuilder().followRedirects(false).followSslRedirects(false).build()
    } else {
        this
    }
    var current = request
    var response = hopClient.newCall(current).await()
    var hops = 0
    while (response.isRedirect && hops < maxHops) {
        val location = response.header("Location") ?: break
        val target = current.url.resolve(location) ?: break
        response.close()
        current = if (sameOrigin(current.url, target)) {
            current.newBuilder().url(target).build()
        } else {
            stripCredentialHeaders(current, target)
        }
        response = hopClient.newCall(current).await()
        hops++
    }
    return response
}

internal fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean {
    if (!a.host.equals(b.host, ignoreCase = true)) return false
    if (a.scheme == b.scheme) return a.port == b.port
    // An upgrade to https on the same host keeps the key (same port, or the default 80 -> 443);
    // a downgrade to http never does.
    return a.scheme == "http" && b.scheme == "https" && (a.port == b.port || (a.port == 80 && b.port == 443))
}

/** Request headers that must never cross an origin boundary. */
internal val CREDENTIAL_HEADER_NAMES = setOf(
    "authorization",
    "proxy-authorization",
    "cookie",
    "x-api-key",
    "api-key",
    "x-goog-api-key",
    "x-auth-token",
    "x-access-token",
    "anthropic-version-key",
)

private fun isCredentialHeader(name: String): Boolean {
    val lower = name.lowercase()
    if (lower in CREDENTIAL_HEADER_NAMES) return true
    // Provider-specific shapes: *-api-key, *-token, *-secret, api_key...
    return lower.endsWith("-api-key") ||
        lower.endsWith("-token") ||
        lower.endsWith("-secret") ||
        lower.endsWith("_key")
}

internal fun stripCredentialHeaders(request: Request, target: HttpUrl): Request {
    val builder = request.newBuilder().url(target)
    request.headers.forEach { (name, _) ->
        if (isCredentialHeader(name)) builder.removeHeader(name)
    }
    return builder.build()
}

/**
 * Network interceptor for clients that follow redirects on their own. OkHttp drops only
 * `Authorization` when a redirect changes host, so `x-api-key` (Anthropic), `x-goog-api-key`
 * (Gemini) and the other credential-shaped headers went on to whatever host a redirect named.
 * A hop whose origin differs from the call's original request loses them here.
 */
object CrossOriginCredentialGuard : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val hop = chain.request()
        val original = chain.call().request().url
        return if (sameOrigin(original, hop.url)) chain.proceed(hop) else chain.proceed(stripCredentialHeaders(hop, hop.url))
    }
}
