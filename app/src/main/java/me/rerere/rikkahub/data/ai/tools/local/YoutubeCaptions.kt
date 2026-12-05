package me.rerere.rikkahub.data.ai.tools.local

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * T6 (spike) - a YouTube link read from its captions. The watch page's player response lists the
 * caption tracks; the best one (his language, then English, written before auto-generated) is
 * fetched and turned into a plain transcript with a timestamp every 30 s. YouTube's page is not a
 * stable API: every step fails soft into a plain message, never an empty transcript.
 */
internal object YoutubeCaptions {

    private const val TAG = "YoutubeCaptions"
    private const val WATCH_BYTE_CAP = 4 * 1024 * 1024
    private const val TRACK_BYTE_CAP = 2 * 1024 * 1024
    const val NO_CAPTIONS = "This video has no captions"

    private val VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")
    private val YOUTUBE_HOSTS = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtube-nocookie.com", "www.youtube-nocookie.com")

    data class Track(val url: String, val language: String, val auto: Boolean, val name: String)

    data class Cue(val startMs: Long, val text: String)

    /** The 11-character video id of a YouTube video link (watch, youtu.be, shorts, embed, live), else null. */
    fun videoId(url: String): String? {
        val parsed = url.trim().toHttpUrlOrNull() ?: return null
        val host = parsed.host.lowercase()
        val segments = parsed.pathSegments.filter { it.isNotEmpty() }
        val id = when {
            host == "youtu.be" -> segments.firstOrNull()
            host !in YOUTUBE_HOSTS -> null
            segments.firstOrNull() == "watch" -> parsed.queryParameter("v")
            segments.firstOrNull() in setOf("shorts", "embed", "live", "v") -> segments.getOrNull(1)
            else -> null
        }
        return id?.takeIf { VIDEO_ID.matches(it) }
    }

    private val PLAYER_RESPONSE = Regex("ytInitialPlayerResponse\\s*=\\s*(?=\\{)")

    /** The page's player response object (ytInitialPlayerResponse), or null. */
    private fun playerResponse(watchHtml: String): JsonObject? =
        PLAYER_RESPONSE.findAll(watchHtml).firstNotNullOfOrNull { match ->
            balancedJson(watchHtml, match.range.last + 1, '{', '}')?.let { raw -> parseOrNull(raw) as? JsonObject }
        }

    /** youtube.com, www.youtube.com or any *.youtube.com: never a look-alike such as evilyoutube.com. */
    private fun youtubeHost(host: String?): Boolean =
        host != null && (host == "youtube.com" || host == "www.youtube.com" || host.endsWith(".youtube.com"))

    /** The caption tracks the watch page's player response lists (empty when none or unreadable). */
    fun tracks(watchHtml: String): List<Track> {
        val array = playerResponse(watchHtml)
            ?.let { it["captions"] as? JsonObject }
            ?.let { it["playerCaptionsTracklistRenderer"] as? JsonObject }
            ?.let { it["captionTracks"] as? JsonArray }
            ?: return emptyList()
        return array.mapNotNull { element ->
            val track = element as? JsonObject ?: return@mapNotNull null
            val base = track["baseUrl"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val url = if (base.startsWith("/")) "https://www.youtube.com$base" else base
            if (!youtubeHost(url.toHttpUrlOrNull()?.host)) return@mapNotNull null
            val name = (track["name"] as? JsonObject)?.let { name ->
                name["simpleText"]?.jsonPrimitive?.contentOrNull
                    ?: (name["runs"] as? JsonArray)?.joinToString("") { (it as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty() }
            }.orEmpty()
            Track(
                url = url,
                language = track["languageCode"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                auto = track["kind"]?.jsonPrimitive?.contentOrNull == "asr",
                name = name,
            )
        }
    }

    /** The video's title from the player response, else the page title. */
    fun title(watchHtml: String): String? {
        val details = playerResponse(watchHtml)?.get("videoDetails") as? JsonObject
        details?.get("title")?.jsonPrimitive?.contentOrNull?.let { return it }
        return Regex("<title>([^<]*)</title>").find(watchHtml)?.groupValues?.get(1)?.removeSuffix(" - YouTube")?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** His [language] written, English written, his language auto-generated, English auto-generated, then any. */
    fun pick(tracks: List<Track>, language: String): Track? {
        fun lang(track: Track) = track.language.substringBefore('-').lowercase()
        val mine = language.substringBefore('-').lowercase()
        return tracks.firstOrNull { !it.auto && lang(it) == mine }
            ?: tracks.firstOrNull { !it.auto && lang(it) == "en" }
            ?: tracks.firstOrNull { it.auto && lang(it) == mine }
            ?: tracks.firstOrNull { it.auto && lang(it) == "en" }
            ?: tracks.firstOrNull { !it.auto }
            ?: tracks.firstOrNull()
    }

    private val SRV1_CUE = Regex("<text\\s+start=\"([0-9.]+)\"[^>]*>(.*?)</text>", RegexOption.DOT_MATCHES_ALL)
    private val SRV3_CUE = Regex("<p\\s+t=\"([0-9]+)\"[^>]*>(.*?)</p>", RegexOption.DOT_MATCHES_ALL)
    private val TAG_PATTERN = Regex("<[^>]+>")
    private val SPACES = Regex("\\s+")

    /** The timed lines of a caption track: the classic format (text start=seconds) or format 3 (p t=ms). */
    fun cues(xml: String): List<Cue> {
        val classic = SRV1_CUE.findAll(xml).mapNotNull { m ->
            val start = m.groupValues[1].toDoubleOrNull() ?: return@mapNotNull null
            cue((start * 1000).toLong(), m.groupValues[2])
        }.toList()
        if (classic.isNotEmpty()) return classic
        return SRV3_CUE.findAll(xml).mapNotNull { m ->
            cue(m.groupValues[1].toLongOrNull() ?: return@mapNotNull null, m.groupValues[2])
        }.toList()
    }

    private fun cue(startMs: Long, raw: String): Cue? {
        // Tracks escape their text twice (&amp;#39;): decode, strip any markup, decode again.
        val text = decodeEntities(decodeEntities(raw).replace(TAG_PATTERN, "")).replace(SPACES, " ").trim()
        return if (text.isEmpty()) null else Cue(startMs, text)
    }

    private fun decodeEntities(text: String): String =
        Regex("&(#[0-9]+|#x[0-9a-fA-F]+|amp|lt|gt|quot|apos|nbsp);").replace(text) { m ->
            when (val name = m.groupValues[1]) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                "nbsp" -> " "
                else -> {
                    val code = if (name.startsWith("#x")) name.drop(2).toIntOrNull(16) else name.drop(1).toIntOrNull()
                    code?.takeIf { Character.isValidCodePoint(it) }?.let { String(Character.toChars(it)) } ?: m.value
                }
            }
        }

    /** One line per stretch of about [everyMs], each starting with its time ("[1:05] ..."). */
    fun transcript(cues: List<Cue>, everyMs: Long = 30_000L): String {
        val blocks = mutableListOf<Pair<Long, StringBuilder>>()
        for (cue in cues.sortedBy { it.startMs }) {
            val last = blocks.lastOrNull()
            if (last == null || cue.startMs >= last.first + everyMs) {
                blocks += cue.startMs to StringBuilder(cue.text)
            } else {
                last.second.append(' ').append(cue.text)
            }
        }
        return blocks.joinToString("\n") { (start, text) -> "[${clock(start)}] $text" }
    }

    private fun clock(ms: Long): String {
        val total = ms / 1000
        val hours = total / 3600
        val minutes = (total % 3600) / 60
        val seconds = total % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%d:%02d".format(minutes, seconds)
    }

    /**
     * The result for a video: its transcript in windows (start_index / max_chars, like a page), or
     * [NO_CAPTIONS] when the page lists none, or captions_unreadable when a listed track comes back
     * empty. [fetchTrack] reads a track's URL (null or "" when it could not).
     */
    fun envelope(
        url: String,
        videoId: String,
        watchHtml: String,
        language: String,
        startIndex: Int,
        maxChars: Int,
        fetchTrack: (String) -> String?,
    ): String {
        val title = title(watchHtml)
        val track = pick(tracks(watchHtml), language) ?: return buildJsonObject {
            put("status", 200)
            put("final_url", url)
            title?.let { put("title", it) }
            putJsonObject("youtube") {
                put("video_id", videoId)
                put("captions", false)
            }
            put("text", NO_CAPTIONS)
            put("truncated", false)
        }.toString()
        val text = fetchTrack(track.url)?.let { transcript(cues(it)) }.orEmpty()
        if (text.isBlank()) {
            return buildJsonObject {
                put("error", "captions_unreadable")
                put("detail", "YouTube lists ${track.name.ifBlank { track.language }} captions for this video but sent no caption text back.")
                put("recovery", "Say the captions could not be read; the page itself (web_extract mode=metadata) has the title and description.")
            }.toString()
        }
        val window = text.drop(startIndex.coerceAtLeast(0)).take(maxChars)
        val more = startIndex + window.length < text.length
        return buildJsonObject {
            put("status", 200)
            put("final_url", url)
            title?.let { put("title", it) }
            putJsonObject("youtube") {
                put("video_id", videoId)
                put("captions", track.language)
                put("auto_generated", track.auto)
            }
            put("text", window)
            put("truncated", more)
            if (more) put("next_start_index", startIndex + window.length)
        }.toString()
    }

    /** Reads [videoId]'s watch page and best caption track through [client] (already egress-guarded). */
    fun read(client: OkHttpClient, url: String, videoId: String, userAgent: String, language: String, startIndex: Int, maxChars: Int): String {
        fun get(target: String, cap: Int): String? =
            client.newCall(
                Request.Builder().url(target).header("User-Agent", userAgent).header("Accept-Language", "$language,en;q=0.8").get().build(),
            ).execute().use { response ->
                if (!response.isSuccessful) return null
                val (bytes, _) = me.rerere.rikkahub.data.ai.net.PageReader.readBoundedWithHead(response.body.byteStream(), ByteArray(0), cap)
                bytes.decodeToString()
            }
        val watch = get("https://www.youtube.com/watch?v=$videoId", WATCH_BYTE_CAP) ?: return buildJsonObject {
            put("error", "youtube_unreachable")
            put("detail", "The video's page could not be read.")
            put("recovery", "Retry later, or open the link in the browser tools.")
        }.toString()
        return envelope(url, videoId, watch, language, startIndex, maxChars) { track ->
            try {
                get(track, TRACK_BYTE_CAP)
            } catch (e: java.io.IOException) {
                Log.w(TAG, "caption track read failed", e)
                null
            }
        }
    }

    /**
     * web_extract's and web_fetch's YouTube branch: [read] within [timeoutMs], in his phone's
     * language, with a network failure or a timeout said as the tools say them.
     */
    suspend fun readForTool(client: OkHttpClient, url: String, videoId: String, userAgent: String, startIndex: Int, maxChars: Int, timeoutMs: Long): String {
        val language = java.util.Locale.getDefault().language.ifBlank { "en" }
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            try {
                read(client, url, videoId, userAgent, language, startIndex, maxChars)
            } catch (e: java.io.IOException) {
                Log.w(TAG, "youtube read failed", e)
                buildJsonObject {
                    put("error", if (e is java.io.InterruptedIOException) "timeout" else "network_error")
                    put("detail", e.message ?: e::class.java.simpleName)
                    put("recovery", "Check connectivity and retry, or open the link in the browser tools.")
                }.toString()
            }
        } ?: buildJsonObject {
            put("error", "timeout")
            put("detail", "Reading the video's captions took longer than ${timeoutMs / 1000}s.")
            put("recovery", "Retry, or open the link in the browser tools.")
        }.toString()
    }

    private fun parseOrNull(raw: String) = try {
        Json.parseToJsonElement(raw)
    } catch (e: kotlinx.serialization.SerializationException) {
        Log.w(TAG, "the watch page's JSON could not be read", e)
        null
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "the watch page's JSON could not be read", e)
        null
    }

    /** The JSON value that starts with [open] at [start] in [text], read to its matching [close]. */
    private fun balancedJson(text: String, start: Int, open: Char, close: Char): String? {
        if (start !in text.indices || text[start] != open) return null
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                open -> depth++
                close -> if (--depth == 0) return text.substring(start, i + 1)
            }
        }
        return null
    }
}
