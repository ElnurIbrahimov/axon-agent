package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import androidx.core.content.ContextCompat
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.await
import me.rerere.common.net.withEgressGuard
import me.rerere.rikkahub.data.ai.net.EgressPolicy
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.service.MediaPlaybackService
import java.io.IOException

/**
 * The transport intents are asynchronous; this is how long the tool waits
 * before reading the playback state back. Long enough for MediaSession to apply a pause, short
 * enough not to stall a turn.
 */
private const val PAUSE_SETTLE_MS = 200L

/** How close a seek must land to count as verified. Playback advances
 * between the settle and the read, and a seek past the end clamps to the track length. */
private const val SEEK_TOLERANCE_MS = 1_500L

/** What play_media plays: its sources with each web link replaced by where it really leads, or why it refuses (a JSON envelope). */
internal class MediaSources(val resolved: List<String?>, val refusal: String?)

private fun isWebSource(source: String) = source.startsWith("http://", ignoreCase = true) || source.startsWith("https://", ignoreCase = true)

private fun mediaRefusal(error: String, detail: String? = null) = MediaSources(
    emptyList(),
    buildJsonObject {
        put("error", error)
        detail?.let { put("detail", it) }
    }.toString(),
)

/**
 * T3: what play_media hands the player. Only an absolute path or a file, content or http(s) uri
 * (any case) plays: rtsp and the rest reach the network past every check. A web link is refused in
 * a headless run, gets download_file's check ([downloadTargetRefusal], his listed servers allowed
 * while he is present, [egress]), and is then followed through the guarded client ([egressGuard]:
 * every hop and name checked), because the player follows redirects and resolves names with no
 * guard: it gets the URL the chain ends at. (The player still resolves that last name itself.)
 */
internal suspend fun prepareMediaSources(
    sources: List<String?>,
    headless: Boolean,
    egress: EgressPolicy,
    client: okhttp3.OkHttpClient,
    egressGuard: (okhttp3.OkHttpClient, EgressPolicy) -> okhttp3.OkHttpClient = { base, policy ->
        base.withEgressGuard(policy, callTimeoutMs = MEDIA_RESOLVE_TIMEOUT_MS)
    },
    resolve: (String) -> List<java.net.InetAddress> = { java.net.InetAddress.getAllByName(it).toList() },
): MediaSources = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val out = ArrayList<String?>()
    for (raw in sources) {
        val source = raw?.trim()
        if (source == null) {
            out += null
            continue
        }
        val scheme = source.substringBefore(':', "").lowercase()
        if (!source.startsWith("/") && scheme !in setOf("http", "https", "file", "content")) {
            return@withContext mediaRefusal("unsupported_source", "Only a file path or a file://, content://, http:// or https:// source plays.")
        }
        if (!isWebSource(source)) {
            out += source
            continue
        }
        // Defense in depth behind the UNATTENDED_FORBIDDEN tier entry: a headless run must never make
        // the DEVICE fetch a model-chosen URL (source or artwork both egress with attacker-chosen queries).
        if (headless) return@withContext mediaRefusal("remote sources are not allowed in unattended runs")
        downloadTargetRefusal(source, egress, resolve)?.let { return@withContext MediaSources(emptyList(), it) }
        val target = with(okhttp3.HttpUrl.Companion) { source.toHttpUrlOrNull() } ?: return@withContext mediaRefusal("bad_url")
        val request = okhttp3.Request.Builder().url(target).header("Range", "bytes=0-0").build()
        out += try {
            egressGuard(client, egress.startingAt(target.host)).newCall(request).await().use { it.request.url.toString() }
        } catch (e: IOException) {
            val reason = e.message.orEmpty()
            return@withContext if (reason.startsWith("blocked_private_address")) {
                MediaSources(emptyList(), blockedAddress(target.host).toString())
            } else {
                mediaRefusal("source_unreachable", reason.ifBlank { e::class.java.simpleName })
            }
        }
    }
    MediaSources(out, null)
}

private const val MEDIA_RESOLVE_TIMEOUT_MS = 15_000L

fun playMediaTool(
    context: Context,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
    /** The private addresses this run may reach: his listed servers in a run he is present for (egressPolicyFor). */
    egress: EgressPolicy = EgressPolicy.PUBLIC_ONLY,
    /** Follows a web source's redirects through the egress guard before the player gets it. */
    client: okhttp3.OkHttpClient,
): Tool = Tool(
    name = "play_media",
    description = "Start a new playback session from position 0 with system media controls (lock-screen notification, Bluetooth buttons). DESTRUCTIVE — replaces any active session; loses prior playback position. Use only for a brand-new track or 'play X from the start'. To fix an inaudible session use resume_media / seek_media / set_volume — NOT this. Sources: file://, content://, https://. Optional title/artist/album/artwork_uri for the notification.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("source", buildJsonObject {
                    put("type", "string")
                    put("description", "File path or URL to play")
                })
                put("title", buildJsonObject {
                    put("type", "string")
                    put("description", "Track title for the media notification (optional)")
                })
                put("artist", buildJsonObject {
                    put("type", "string")
                    put("description", "Artist name for the media notification (optional)")
                })
                put("album", buildJsonObject {
                    put("type", "string")
                    put("description", "Album name for the media notification (optional)")
                })
                put("artwork_uri", buildJsonObject {
                    put("type", "string")
                    put("description", "URI for album artwork image (optional, file:// or https://)")
                })
            },
            required = listOf("source")
        )
    },
    execute = {
        wakeScreenIfNeeded(context)
        val params = it.jsonObject
        val source = params["source"]?.jsonPrimitive?.contentOrNull
            ?: error("source is required")
        val title = params["title"]?.jsonPrimitive?.contentOrNull
        val artist = params["artist"]?.jsonPrimitive?.contentOrNull
        val album = params["album"]?.jsonPrimitive?.contentOrNull
        val artworkUri = params["artwork_uri"]?.jsonPrimitive?.contentOrNull

        // T3: the schemes it plays, the headless refusal, the address check, and each web link
        // followed through the guarded client to where it really leads (prepareMediaSources).
        val prepared = prepareMediaSources(listOf(source, artworkUri), invocationContext.isHeadless, egress, client)
        prepared.refusal?.let { refusal -> return@Tool listOf(UIMessagePart.Text(refusal)) }
        val (playSource, playArtwork) = prepared.resolved

        val payload = try {
            val intent = MediaPlaybackService.buildPlayIntent(
                context, playSource!!, title, artist, album, playArtwork
            )
            ContextCompat.startForegroundService(context, intent)
            // Same settle-and-read as pause/resume/stop. Starting playback is
            // asynchronous: `session_active: true` used to be an assumption about the service, not
            // an observation of it.
            kotlinx.coroutines.delay(PAUSE_SETTLE_MS)
            val playingNow = MediaPlaybackService.instance?.isPlaying
            buildJsonObject {
                put("source", source)
                put("session_active", MediaPlaybackService.instance != null)
                put("effect", when (playingNow) {
                    true -> "verified"
                    null -> "unknown"
                    false -> "dispatched"
                })
            }
        } catch (e: IOException) {
            buildJsonObject { put("error", e.message ?: "io error") }
        } catch (e: IllegalStateException) {
            buildJsonObject { put("error", e.message ?: "illegal state") }
        } catch (e: IllegalArgumentException) {
            buildJsonObject { put("error", e.message ?: "invalid argument") }
        } catch (e: SecurityException) {
            buildJsonObject { put("error", e.message ?: "security error") }
        }
        streamer.streamIfHeadless(invocationContext, "PlayMedia: ${source.take(60)}")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun stopMediaTool(context: Context): Tool = Tool(
    name = "stop_media",
    description = "Stop the active media session and dismiss the notification. Use this only when the user is DONE with the track and is moving on to something else (\"stop the music\", \"end playback\"). For \"hold on\" / \"I'll be right back\" / \"pause for a sec\" use pause_media instead — that preserves the live MediaPlayer and lets resume_media continue exactly where the user left off. stop_media tears the player down; resume_media's fallback can replay the last-stopped track from the saved position, but it's a best-effort recovery, not the primary path.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject { })
    },
    execute = {
        val wasPlaying = MediaPlaybackService.instance?.isPlaying ?: false
        val intent = android.content.Intent(context, MediaPlaybackService::class.java).apply {
            action = MediaPlaybackService.ACTION_STOP
        }
        context.startService(intent)
        // Same asynchronous trap as pause: read the transport back after the
        // settle. A stopped session reports not-playing (or no instance at all).
        kotlinx.coroutines.delay(PAUSE_SETTLE_MS)
        val stillPlaying = MediaPlaybackService.instance?.isPlaying
        val payload = buildJsonObject {
            put("was_playing", wasPlaying)
            put("effect", when (stillPlaying) {
                null -> "unknown"       // no observer: the session is gone, we cannot tell why
                false -> "verified"     // stopped, session still alive
                true -> "failed"        // still playing: the stop did not land
            })
            put("success", stillPlaying != true)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun pauseMediaTool(context: Context): Tool = Tool(
    name = "pause_media",
    description = "Pause audio currently playing via play_media. Use resume_media to continue.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject { })
    },
    execute = {
        val svc = MediaPlaybackService.instance
        val state = when {
            svc == null -> "no_session"
            !svc.isPlaying -> "already_paused"
            else -> {
                val intent = android.content.Intent(context, MediaPlaybackService::class.java).apply {
                    action = MediaPlaybackService.ACTION_PAUSE
                }
                context.startService(intent)
                // The intent is asynchronous: read the transport back after a
                // short settle instead of claiming the pause happened because it was requested.
                kotlinx.coroutines.delay(PAUSE_SETTLE_MS)
                if (MediaPlaybackService.instance?.isPlaying == false) "paused" else "still_playing"
            }
        }
        val payload = buildJsonObject {
            put("success", state != "no_session")
            put("state", state)
            // "paused" is observed; "still_playing" means the pause did not take effect.
            put("effect", when (state) {
                "paused", "already_paused" -> "verified"
                "still_playing" -> "dispatched"
                else -> "unknown"
            })
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

fun resumeMediaTool(context: Context): Tool = Tool(
    name = "resume_media",
    description = "Resume playback. Primary path: continues the active media session at its current position (after pause_media or seek_media) — does NOT restart from 0. Fallback path: if the session was torn down by stop_media, restarts the last-stopped track at the saved position so the user gets close to \"resume\" semantics even when stop was called. Always prefer this over play_media when continuing.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject { })
    },
    execute = {
        val svc = MediaPlaybackService.instance
        if (svc != null) {
            // Live session — just nudge ACTION_PLAY (no source extra → resumePlayback).
            val state = if (svc.isPlaying) {
                "already_playing"
            } else {
                val intent = android.content.Intent(context, MediaPlaybackService::class.java).apply {
                    action = MediaPlaybackService.ACTION_PLAY
                }
                context.startService(intent)
                // Read the transport back after the settle; "playing" used to
                // mean "we asked it to play".
                kotlinx.coroutines.delay(PAUSE_SETTLE_MS)
                if (MediaPlaybackService.instance?.isPlaying == true) "playing" else "not_playing"
            }
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("success", state != "not_playing")
                put("state", state)
                put("effect", when (state) {
                    "playing", "already_playing" -> "verified"
                    "not_playing" -> "dispatched"
                    else -> "unknown"
                })
            }.toString()))
        }
        // No live session — fall back to the post-stop snapshot if we have one.
        val snap = MediaPlaybackService.lastStoppedSnapshot
        if (snap != null) {
            val intent = MediaPlaybackService.buildPlayIntent(
                context = context,
                source = snap.source,
                title = snap.title,
                artist = snap.artist,
                album = snap.album,
                artworkUri = snap.artworkUri,
                startPositionMs = snap.positionMs,
            )
            ContextCompat.startForegroundService(context, intent)
            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                put("success", true)
                put("state", "resumed_from_snapshot")
                put("source", snap.source)
                put("position_ms", snap.positionMs)
            }.toString()))
        }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("success", false)
            put("state", "no_session")
        }.toString()))
    }
)

fun seekMediaTool(context: Context): Tool = Tool(
    name = "seek_media",
    description = "Jump to a specific position (milliseconds from start) in the active media session. Works whether playing or paused — preserves the play/pause state. Pair with resume_media if currently paused. NEVER use play_media to seek; that wipes the session and restarts from 0.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("position_ms", buildJsonObject {
                    put("type", "integer")
                    put("description", "Target position in milliseconds")
                })
            },
            required = listOf("position_ms")
        )
    },
    execute = {
        val posMs = it.jsonObject["position_ms"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: error("position_ms is required")
        val svc = MediaPlaybackService.instance
        if (svc == null) {
            val payload = buildJsonObject {
                put("success", false)
                put("error", "no_session")
            }
            listOf(UIMessagePart.Text(payload.toString()))
        } else {
            val intent = android.content.Intent(context, MediaPlaybackService::class.java).apply {
                action = MediaPlaybackService.ACTION_SEEK
                putExtra(MediaPlaybackService.EXTRA_POSITION_MS, posMs)
            }
            context.startService(intent)
            // A seek's success is a POSITION, not a boolean: settle, then read
            // the transport's own position and compare. Playback drifts while playing and clamps at
            // the track end, so a tolerance is required rather than equality.
            kotlinx.coroutines.delay(PAUSE_SETTLE_MS)
            val observedMs = runCatching { MediaPlaybackService.instance?.readCurrentPositionMs() }
                .getOrNull()
            val close = observedMs != null && kotlin.math.abs(observedMs - posMs) <= SEEK_TOLERANCE_MS
            val payload = buildJsonObject {
                put("success", close)
                put("position_ms", posMs)
                if (observedMs != null) put("observed_position_ms", observedMs)
                put("effect", when {
                    close -> "verified"
                    observedMs == null -> "unknown"
                    else -> "dispatched"
                })
            }
            listOf(UIMessagePart.Text(payload.toString()))
        }
    }
)

fun getMediaStatusTool(): Tool = Tool(
    name = "get_media_status",
    parallelSafe = true,
    description = "Get the current media playback status: whether something is playing, the source, position, duration, and metadata.",
    parameters = {
        InputSchema.Obj(properties = buildJsonObject { })
    },
    execute = {
        val svc = MediaPlaybackService.instance
        val payload = if (svc == null) {
            buildJsonObject { put("playing", false) }
        } else {
            buildJsonObject {
                put("playing", svc.isPlaying)
                svc.currentSource?.let { put("source", it) }
                put("position_ms", svc.readCurrentPositionMs())
                put("duration_ms", svc.durationMs)
                svc.currentTitle?.let { put("title", it) }
                svc.currentArtist?.let { put("artist", it) }
                svc.currentAlbum?.let { put("album", it) }
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
