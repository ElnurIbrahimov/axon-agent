package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Research upgrade R2.4 - the copy half of the read ladder. A page whose direct read failed
 * (bot wall, paywall, dead link) is tried as a free open-access copy when its link carries a
 * DOI (OpenAlex knows the legal copies), then as the Internet Archive's closest snapshot. The
 * source keeps its own URL so citations still open the original; [ResearchSource.readVia] says
 * where the text came from, and an archived copy's text starts with its snapshot date so an
 * old page is never read as current. The on-device render stays the last rung (it only runs
 * for sources this leaves unread).
 */
internal suspend fun readWithFallbacks(
    source: ResearchSource,
    read: suspend (ResearchSource) -> ResearchSource,
    lookup: suspend (String) -> String?,
    /** A direct read still running after this long gets the copies tried alongside it. */
    slowAfterMs: Long = READ_FALLBACK_AFTER_MS,
): ResearchSource = kotlinx.coroutines.coroutineScope {
    val web = source.url.startsWith("http://", true) || source.url.startsWith("https://", true)
    val pending = async { read(source) }
    val early = kotlinx.coroutines.withTimeoutOrNull(slowAfterMs) { pending.await() }
    if (early != null) return@coroutineScope if (web) fallbackAfter(early, source, read, lookup) else early
    if (!web) return@coroutineScope pending.await()
    // A slow page (a stalled server, a tarpit) used to hold the copies back for the whole
    // 20 s read; they now race it, and the first readable text wins.
    val copy = copyOf(source, read, lookup)
    if (copy != null) {
        pending.cancel()
        copy
    } else {
        pending.await()
    }
}

private suspend fun fallbackAfter(
    direct: ResearchSource,
    source: ResearchSource,
    read: suspend (ResearchSource) -> ResearchSource,
    lookup: suspend (String) -> String?,
): ResearchSource {
    if (direct.readOk()) return direct
    if (direct.readError?.startsWith("blocked_private_address") == true) return direct
    return copyOf(source, read, lookup) ?: direct
}

/** An open-access or archived copy of [source] that reads, or null. */
private suspend fun copyOf(
    source: ResearchSource,
    read: suspend (ResearchSource) -> ResearchSource,
    lookup: suspend (String) -> String?,
): ResearchSource? {

    doiInUrl(source.url)?.let { doi ->
        val copyUrl = lookup("https://api.openalex.org/works/doi:$doi")?.let(::parseOpenAccessUrl)
        if (copyUrl != null && canonicalUrlKey(copyUrl) != canonicalUrlKey(source.url)) {
            val copy = read(source.copy(url = copyUrl))
            if (copy.readOk()) return copy.copy(url = source.url, readVia = "open_access")
        }
    }

    val snapshot = lookup("https://archive.org/wayback/available?url=${URLEncoder.encode(source.url, "UTF-8")}")
        ?.let(::parseWaybackSnapshot)
    if (snapshot != null) {
        val copy = read(source.copy(url = snapshot.first))
        if (copy.readOk()) {
            return copy.copy(
                url = source.url,
                text = "[Archived copy from ${snapshot.second}]\n\n${copy.text}",
                readVia = "archive",
            )
        }
    }
    return null
}

/** How long a direct read may run before the open-access and archive copies are tried alongside it. */
internal const val READ_FALLBACK_AFTER_MS = 8_000L

private fun ResearchSource.readOk() = readError == null && !text.isNullOrBlank()

private val DOI_IN_URL = Regex("""10\.\d{4,9}/[^\s?#&]+""")

/** The DOI a publisher or doi.org link carries, lowercased (DOIs are case-insensitive). */
internal fun doiInUrl(url: String): String? {
    val decoded = runCatching { URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)
    return DOI_IN_URL.find(decoded)?.value
        ?.trimEnd('/', '.')
        ?.removeSuffix(".pdf")
        ?.lowercase()
}

private val fallbackJson = Json { ignoreUnknownKeys = true; isLenient = true }

private fun JsonObject.child(key: String) = this[key] as? JsonObject
private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

/** OpenAlex work -> its best free copy (open_access.oa_url, else the best OA location). */
internal fun parseOpenAccessUrl(body: String): String? {
    val work = runCatching { fallbackJson.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
    return work.child("open_access")?.text("oa_url")
        ?: work.child("best_oa_location")?.let { it.text("pdf_url") ?: it.text("landing_page_url") }
}

/**
 * Wayback availability answer -> (raw snapshot URL, snapshot date). The `id_` form returns the
 * page as archived, without the archive's toolbar markup.
 */
internal fun parseWaybackSnapshot(body: String): Pair<String, String>? {
    val root = runCatching { fallbackJson.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
    val closest = root.child("archived_snapshots")?.child("closest") ?: return null
    if (closest.text("status") != "200") return null
    val url = closest.text("url") ?: return null
    val stamp = closest.text("timestamp")?.takeIf { it.length >= 8 } ?: return null
    val raw = url.replaceFirst("http://", "https://").replaceFirst("/web/$stamp/", "/web/${stamp}id_/")
    return raw to "${stamp.substring(0, 4)}-${stamp.substring(4, 6)}-${stamp.substring(6, 8)}"
}

/** GET a small JSON answer through the egress guard; null on any failure. */
internal suspend fun fetchJsonOrNull(httpClient: OkHttpClient, url: String): String? = withContext(Dispatchers.IO) {
    try {
        httpClient.withEgressGuard().newCall(
            // The archive refuses anonymous clients (429 measured 2026-11-02); name the app.
            Request.Builder().url(url)
                .header("User-Agent", "AxonAgent-research/1.0")
                .header("Accept", "application/json")
                .get().build(),
        ).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body.source()
            body.request(LOOKUP_BODY_CAP)
            body.buffer.readUtf8(minOf(body.buffer.size, LOOKUP_BODY_CAP))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

private const val LOOKUP_BODY_CAP = 256L * 1024
