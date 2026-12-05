package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.media.settle
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.media.MediaSpendLedger
import me.rerere.rikkahub.data.ai.tools.ToolEffect
import me.rerere.rikkahub.data.ai.tools.withEffect
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.videogen.VideoGenRepository
import me.rerere.videogen.music.vendor
import kotlin.coroutines.cancellation.CancellationException

/**
 * `generate_music` - a track from a text prompt through the music service chosen in
 * Settings -> Music generation (ElevenLabs Music, Google Lyria, Stable Audio). The track is
 * saved with the chat's files and plays inline. Approval-gated by name: each call spends
 * money and sends the prompt to the service.
 */
fun generateMusicTool(
    videoGenRepository: VideoGenRepository,
    filesManager: FilesManager,
    callerConversationId: String? = null,
    genMediaRepository: me.rerere.rikkahub.data.repository.GenMediaRepository? = null,
    mediaLedger: me.rerere.rikkahub.data.ai.media.MediaLedger? = null,
): Tool = Tool(
    name = "generate_music",
    description = "Compose a piece of music or a song from a text prompt with the user's music service. " +
        "The track plays inline in the chat. Describe genre, mood, instruments, tempo and, for songs, the lyrics or theme.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("prompt", buildJsonObject {
                    put("type", "string")
                    put("description", "What the music should sound like; include lyrics for a song.")
                })
                put("duration_seconds", buildJsonObject {
                    put("type", "integer")
                    put("description", "Optional length in seconds (the service may round it).")
                })
                put("instrumental", buildJsonObject {
                    put("type", "boolean")
                    put("description", "True for no vocals. Default false.")
                })
            },
            required = listOf("prompt"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val prompt = obj["prompt"]?.jsonPrimitive?.contentOrNull
        if (prompt.isNullOrBlank()) {
            return@Tool fmTextPart(fmErrEnvelope("missing_prompt", "prompt is required"))
        }
        val duration = obj["duration_seconds"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
        val instrumental = obj["instrumental"]?.jsonPrimitive?.booleanOrNull ?: false
        // His daily cap (Settings -> Video generation) is checked and a slot reserved before anything is spent.
        val hold = mediaLedger?.hold(callerConversationId, "music", 1)
        if (hold is me.rerere.rikkahub.data.ai.media.MediaHold.Refused) {
            return@Tool fmTextPart(fmErrEnvelope("daily_cap_reached", hold.reason))
        }
        val paid = me.rerere.rikkahub.data.ai.media.PaidOutput()
        try {
            val service = videoGenRepository.musicService()
                ?: return@Tool fmTextPart(fmErrEnvelope(
                    "no_music_service",
                    "No music service is set up. Choose one and add its key in Settings -> Music generation.",
                ))
            val track = videoGenRepository.generateMusic(service, prompt, duration, instrumental)
            val extension = musicExtension(track.mimeType)
            val uri = filesManager.createChatFilesByByteArrays(
                byteArrays = listOf(track.bytes),
                displayName = "music_${System.currentTimeMillis()}.$extension",
                mimeType = track.mimeType,
            ).firstOrNull()
                ?: return@Tool fmTextPart(fmErrEnvelope("save_failed", "The track could not be saved."))
            MediaSpendLedger.record(callerConversationId, "music", 1)
            paid.made(1, service.vendor)
            // The track shows in the media gallery too, where he can share it or save it to Music.
            // Bookkeeping: a gallery that can't be written never fails the paid track.
            genMediaRepository?.let { gallery ->
                runCatching { addMusicToGallery(gallery, uri, service.model, prompt) }
                    .onFailure { android.util.Log.w("GenerateMusicTool", "gallery row for the track failed", it) }
            }
            listOf(
                UIMessagePart.Audio(url = uri.toString()),
                UIMessagePart.Text(buildJsonObject {
                    put("service", service.vendor)
                    put("model", service.model)
                    put("bytes", track.bytes.size)
                    put("file", uri.toString())
                }.withEffect(ToolEffect.VERIFIED).toString()),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fmTextPart(fmErrEnvelope("generation_failed", me.rerere.rikkahub.data.ai.tools.ToolResultProvenance.vendorText(e.message)))
        } finally {
            mediaLedger.settle(hold, paid)
        }
    },
)

/** A gallery row for a saved track, by its path inside the app's files (as deleting its chat finds it). */
private suspend fun addMusicToGallery(
    gallery: me.rerere.rikkahub.data.repository.GenMediaRepository,
    uri: android.net.Uri,
    model: String,
    prompt: String,
) {
    val path = musicGalleryPath(uri.path ?: return) ?: return
    if (gallery.mediaExistsByPath(path)) return
    gallery.insertMedia(
        me.rerere.rikkahub.data.db.entity.GenMediaEntity(
            path = path,
            modelId = model,
            prompt = prompt,
            createAt = System.currentTimeMillis(),
            type = me.rerere.rikkahub.data.db.entity.GenMediaEntity.TYPE_MUSIC_GENERATION,
        ),
    )
}

/** "upload/<name>" for a track saved with the chat's files, else null. */
internal fun musicGalleryPath(absolutePath: String): String? {
    val marker = "/files/${me.rerere.rikkahub.data.files.FileFolders.UPLOAD}/"
    val at = absolutePath.replace('\\', '/').lastIndexOf(marker)
    if (at < 0) return null
    return me.rerere.rikkahub.data.files.FileFolders.UPLOAD + "/" + absolutePath.replace('\\', '/').substring(at + marker.length)
}

internal fun musicExtension(mimeType: String): String = when (mimeType.lowercase()) {
    "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
    "audio/ogg", "audio/opus" -> "ogg"
    "audio/flac" -> "flac"
    else -> "mp3"
}
