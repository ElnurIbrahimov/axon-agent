package me.rerere.rikkahub.skills

import java.net.URI
import me.rerere.rikkahub.data.ai.net.isBlockedTarget
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import okio.Buffer
import java.util.concurrent.TimeUnit

/**
 * Wire-up round - fetch a remote skills catalog JSON.
 *
 * Guards mirror [SkillUrlImporter]: manual redirects (guard re-run on every hop), loopback
 * rejection, and a hard byte cap applied DURING the read. The scheme rule is stricter:
 * catalogs must be https (plain http only survives in tests via [requireHttps] = false).
 * Parse failures are non-fatal by contract of [parseSkillCatalogJson] - the caller gets an
 * empty catalog rather than an exception; only transport/scheme problems are failures.
 */
class RemoteSkillCatalogFetcher(
    private val httpClient: OkHttpClient = defaultClient(),
    private val requireHttps: Boolean = true,
) {
    /**
     * The guard-time DNS check resolves the name separately from the
     * fetch, so a rebinding host could pass the check and then connect to a private address.
     * GuardedDns becomes the client's resolver, pinning the check to the socket it opens.
     */
    private val guardedClient: OkHttpClient = httpClient.withEgressGuard()

    suspend fun fetch(url: String): Result<SkillCatalog> = withContext(Dispatchers.IO) {
        runCatching {
            val raw = fetchRaw(url)
            parseSkillCatalogJson(raw)
        }
    }

    private fun fetchRaw(url: String): String {
        var current = url
        var hops = 0
        while (true) {
            urlGuard(current)?.let { (code, detail) ->
                throw IllegalArgumentException("$code: $detail")
            }
            val req = Request.Builder()
                .url(current)
                .header("User-Agent", "rikkahub-agent/skill-catalog")
                .header("Accept", "application/json, */*")
                .build()
            var next: String? = null
            guardedClient.newCall(req).execute().use { resp ->
                if (resp.isRedirect) {
                    val location = resp.header("Location")
                        ?: throw IllegalStateException("HTTP ${resp.code} redirect without Location")
                    if (++hops > MAX_REDIRECT_HOPS) {
                        throw IllegalStateException("too many redirects (max $MAX_REDIRECT_HOPS)")
                    }
                    next = resp.request.url.resolve(location)?.toString()
                        ?: throw IllegalStateException("invalid redirect target: $location")
                } else {
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code}")
                    }
                    return readCapped(resp.body)
                }
            }
            current = next!!
        }
    }

    /** Public for testability (mirrors the importer's seam). */
    fun urlGuard(url: String): Pair<String, String>? {
        if (url.isBlank()) return "invalid_url" to "URL is empty"
        val uri = runCatching { URI(url) }.getOrNull() ?: return "invalid_url" to "URL did not parse"
        val scheme = uri.scheme?.lowercase() ?: return "invalid_url" to "missing scheme"
        if (scheme != "https" && !(scheme == "http" && !requireHttps)) {
            return "unsupported_url_scheme" to "catalogs must be served over https (got '$scheme')"
        }
        val host = uri.host ?: return "invalid_url" to "missing host"
        if (isLoopbackHost(host)) {
            return "loopback_host_rejected" to "loopback / non-routable hosts are not allowed"
        }
        return null
    }

    internal fun readCapped(body: ResponseBody?): String {
        val source = (body ?: throw IllegalStateException("empty response body")).source()
        val buffer = Buffer()
        var total = 0L
        while (true) {
            val read = source.read(buffer, 64L * 1024)
            if (read == -1L) break
            total += read
            if (total > MAX_CATALOG_BYTES) {
                throw IllegalStateException("body_too_large: catalog exceeds ${MAX_CATALOG_BYTES / 1024}KB cap")
            }
        }
        return buffer.readUtf8()
    }

    companion object {
        const val MAX_CATALOG_BYTES = 512 * 1024
        const val MAX_REDIRECT_HOPS = 3

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()

        /** Public for testability - same rule as the importer. */
        fun isLoopbackHost(host: String): Boolean {
            val h = host.lowercase().trimEnd('.')
            if (h == "localhost" || h.endsWith(".localhost")) return true
            if (h.startsWith("[") && h.endsWith("]")) {
                return isLoopbackHost(h.removePrefix("[").removeSuffix("]"))
            }
            // Full non-routable predicate (RFC1918, link-local, CGNAT,
            // ULA, multicast) and resolved addresses for hostnames, mirroring the tool
            // egress guard. Fail CLOSED: a name that cannot be
            // resolved has not been inspected, and getOrDefault(false) let it through.
            return runCatching {
                java.net.InetAddress.getAllByName(h).any { it.isBlockedTarget() }
            }.getOrDefault(true)
        }
    }
}
