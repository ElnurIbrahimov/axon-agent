package me.rerere.rikkahub.service

import me.rerere.ai.util.AV_INLINE_MAX_BYTES
import me.rerere.ai.util.AV_REQUEST_BUDGET_BYTES
import android.util.Log
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.transcribe.TranscribeOutcome
import me.rerere.rikkahub.data.telegram.AttachmentKind
import me.rerere.rikkahub.data.telegram.TelegramAttachment
import me.rerere.rikkahub.data.telegram.TelegramBotClient
import java.io.File

/**
 * Helpers for downloading inbound Telegram photos / documents / voice notes to a per-chat
 * shared-storage inbox, plus the structured "notes" appended to the user message so the
 * LLM sees an inventory of what arrived.
 *
 * Path policy ([inboxFor]): his own chat's files go to `/sdcard/Download/telegram_inbox/<chatId>/`,
 * shared storage so Termux, file tools, and he can reach them; anyone else's go to the app's cache.
 *
 * Inbox hygiene: files older than 24 h are pruned, then total size is capped at
 * [INBOUND_ATTACHMENT_INBOX_CAP_BYTES] (oldest first).
 */
private const val TAG = "TelegramInboundAttachments"

/** Maximum file size for auto-downloading inbound non-photo attachments.
 *  Telegram allows up to 2 GB, but the Bot API's getFile only serves files up to ~20 MB;
 *  above that getFile fails outright. We cap here at 20 MB so larger files hit the over-cap
 *  guard (and get a visible SKIPPED note) instead of silently failing in the download path. */
const val INBOUND_ATTACHMENT_SIZE_CAP_BYTES: Long = 20L * 1024 * 1024   // 20 MB

/** Total size cap for the per-chat attachment inbox. Oldest files are pruned when
 *  this is exceeded. */
private const val INBOUND_ATTACHMENT_INBOX_CAP_BYTES: Long = 500L * 1024 * 1024  // 500 MB

/**
 * Result of a single attachment download attempt.
 *
 * [savedPath] is set when the file was successfully downloaded. [skipReason] is set when we
 * intentionally did NOT download (e.g. size cap) — the LLM still gets a note about the file.
 * Both being null means an unexpected error occurred (logged separately; omitted from the note).
 */
internal data class DownloadedAttachment(
    val attachment: TelegramAttachment,
    val savedPath: String?,
    val skipReason: String?,
)

/**
 * Null in the app. A JVM test that drives a real download points it at a temp folder: on a
 * desktop host `/sdcard` is a folder at the filesystem root, which Windows lets a user create
 * (C:\sdcard) and Linux does not, so there the download failed quietly and the file never arrived.
 */
internal var sharedInboxRootOverride: File? = null

/** The per-chat inbound-attachment inbox on shared storage. Termux / file tools can reach it. */
internal fun inboxDirFor(chatId: Long): File =
    (sharedInboxRootOverride?.let { File(it, "$chatId") } ?: File("/sdcard/Download/telegram_inbox/$chatId"))
        .apply { mkdirs() }

/**
 * Where a file sent in [chatId] is kept: from his own chat, the shared-storage inbox
 * ([inboxDirFor]); from anyone else, the app's cache ([appCache]/telegram_inbox/<chatId>), never
 * his shared storage, which every app with storage access and Termux can read.
 */
internal fun inboxFor(chatId: Long, fromOwner: Boolean, appCache: File): File =
    if (fromOwner) inboxDirFor(chatId) else File(appCache, "telegram_inbox/$chatId").apply { mkdirs() }

/**
 * Prune a per-chat inbox: drop files older than 24h, then cap total size at
 * [INBOUND_ATTACHMENT_INBOX_CAP_BYTES] (oldest first). Shared by the photo and
 * non-photo download paths so both kinds get the same hygiene.
 */
internal fun pruneInbox(inboxDir: File) {
    val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
    inboxDir.listFiles()?.forEach { f -> if (f.isFile && f.lastModified() < cutoff) f.delete() }

    val allFiles = inboxDir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() }
    if (allFiles != null) {
        var totalSize = allFiles.sumOf { it.length() }
        for (f in allFiles) {
            if (totalSize <= INBOUND_ATTACHMENT_INBOX_CAP_BYTES) break
            totalSize -= f.length()
            f.delete()
        }
    }
}

/**
 * Resolve each Telegram photo file_id to a downloaded file in the per-chat shared-storage
 * inbox (so Termux / file tools can also reach it, not just the in-process vision pipeline),
 * then return both the UIMessagePart.Image entries (file:// URIs, for vision-capable models)
 * AND the saved absolute paths (so [buildPhotoNote] can surface them in the message text for
 * text-only models). Failures on individual photos are logged and skipped so a transient
 * network blip on one image does not drop the whole message.
 */
internal suspend fun downloadInboundPhotos(
    client: TelegramBotClient,
    chatId: Long,
    fileIds: List<String>,
    /**
     * The chat's inbox ([inboxFor]); no default, so every caller decides: only his own chat's
     * files may go to his shared storage.
     */
    inbox: () -> File,
): Pair<List<UIMessagePart.Image>, List<String>> {
    if (fileIds.isEmpty()) return emptyList<UIMessagePart.Image>() to emptyList()
    val inboxDir = inbox()
    pruneInbox(inboxDir)

    val images = mutableListOf<UIMessagePart.Image>()
    val paths = mutableListOf<String>()
    for (fileId in fileIds) {
        try {
            val info = client.getFile(fileId)
            val filePath = info["file_path"]?.jsonPrimitive?.contentOrNull
            if (filePath == null) {
                Log.w(TAG, "downloadInboundPhotos: getFile returned no file_path for id=$fileId")
                continue
            }
            val ext = filePath.substringAfterLast('.', "jpg")
            // fileId suffix keeps two photos in the same message unique even within one ms.
            val dest = uniqueFile(inboxDir, "photo_${System.currentTimeMillis()}_${fileId.takeLast(6)}.$ext")
            client.downloadFile(filePath, dest)
            images.add(UIMessagePart.Image(url = "file://${dest.absolutePath}"))
            paths.add(dest.absolutePath)
            Log.i(TAG, "downloadInboundPhotos: saved ${dest.name} (${dest.length()} bytes)")
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (e: Throwable) {
            Log.w(TAG, "downloadInboundPhotos: failed for $fileId", e)
        }
    }
    return images to paths
}

/**
 * Download non-photo inbound attachments to /sdcard/Download/telegram_inbox/<chatId>/.
 *
 * Differences vs downloadInboundPhotos:
 * - Saves to shared storage (not app cache) so the LLM can point file-manager / Termux at the paths.
 * - Preserves original filenames (sanitized); falls back to tg-<ts>-<suffix>.<ext>.
 * - Skips files > INBOUND_ATTACHMENT_SIZE_CAP_BYTES and surfaces a note instead.
 * - Prunes files older than 24 h and caps total inbox size at 500 MB.
 * - Handles filename collisions by appending a timestamp suffix before the extension.
 */
internal suspend fun downloadInboundAttachments(
    client: TelegramBotClient,
    chatId: Long,
    attachments: List<TelegramAttachment>,
    /**
     * The chat's inbox ([inboxFor]); no default, so every caller decides: only his own chat's
     * files may go to his shared storage.
     */
    inbox: () -> File,
): List<DownloadedAttachment> {
    if (attachments.isEmpty()) return emptyList()

    val inboxDir = inbox()
    pruneInbox(inboxDir)

    val out = mutableListOf<DownloadedAttachment>()
    for (att in attachments) {
        // Skip over-sized attachments without downloading.
        if (att.sizeBytes != null && att.sizeBytes > INBOUND_ATTACHMENT_SIZE_CAP_BYTES) {
            val sizeMb = att.sizeBytes / (1024.0 * 1024.0)
            out.add(DownloadedAttachment(att, savedPath = null, skipReason = "exceeds 20 MB cap (${String.format("%.1f", sizeMb)} MB)"))
            continue
        }

        try {
            val info = client.getFile(att.fileId)
            val filePath = info["file_path"]?.jsonPrimitive?.contentOrNull
            if (filePath == null) {
                Log.w(TAG, "downloadInboundAttachments: no file_path for ${att.fileId}")
                continue
            }
            val ext = filePath.substringAfterLast('.', "bin")
            val safeName = sanitizeAttachmentFilename(att.originalFileName, att.fileId, ext)
            val dest = uniqueFile(inboxDir, safeName)
            client.downloadFile(filePath, dest)
            out.add(DownloadedAttachment(att, savedPath = dest.absolutePath, skipReason = null))
            Log.i(TAG, "downloadInboundAttachments: saved ${dest.name} (${dest.length()} bytes)")
        } catch (c: kotlinx.coroutines.CancellationException) {
            // Cancellation is not a download failure — rethrow so structured concurrency
            // unwinds cleanly instead of emitting a misleading "download failed" note and
            // silently swallowing the cancel.
            throw c
        } catch (e: Throwable) {
            Log.w(TAG, "downloadInboundAttachments: failed for ${att.fileId}", e)
            // Surface the failure as a SKIPPED note instead of dropping the file: the LLM/user
            // still learns the attachment arrived (e.g. getFile rejects files near the 20 MB edge).
            out.add(DownloadedAttachment(att, savedPath = null, skipReason = "download failed: ${e.message ?: e.javaClass.simpleName}"))
        }
    }
    return out
}

/**
 * Build the structured attachment note that is appended to the user message text so the LLM
 * sees a clear inventory of every file that arrived with this message.
 *
 * Format:
 * ```
 * [User attached N file(s) with this message:
 * - documents/Invoice.pdf  (application/pdf, 1.2 MB) → saved to /sdcard/Download/telegram_inbox/123/Invoice.pdf
 * - voice/voice.ogg  (audio/ogg, 30s, 0.3 MB) → saved to /sdcard/Download/telegram_inbox/123/voice.ogg
 * - documents/huge.zip  (application/zip, 200 MB) → SKIPPED: exceeds 20 MB cap
 * ]
 * ```
 */
internal fun buildAttachmentNote(
    downloads: List<DownloadedAttachment>,
    /** False in someone else's chat: no file tool works there, so where a file was kept is left out. */
    showPaths: Boolean = true,
): String {
    if (downloads.isEmpty()) return ""
    val sb = StringBuilder()
    sb.append("[User attached ${downloads.size} file(s) with this message:\n")
    for (dl in downloads) {
        val att = dl.attachment
        val kindSlug = att.kind.name.lowercase()
        val nameForDisplay = att.originalFileName ?: when (att.kind) {
            AttachmentKind.VOICE -> "voice.ogg"
            AttachmentKind.VIDEO_NOTE -> "video_note.mp4"
            else -> "attachment"
        }
        val sizePart = att.sizeBytes?.let { bytes ->
            val mb = bytes / (1024.0 * 1024.0)
            if (mb >= 0.1) String.format("%.1f MB", mb) else String.format("%d KB", bytes / 1024)
        }
        val durPart = att.durationSec?.let { "${it}s" }
        val mimePart = att.mimeType
        val metaParts = listOfNotNull(mimePart, durPart, sizePart).joinToString(", ")
        val destination = when {
            dl.savedPath != null && !showPaths -> "received"
            dl.savedPath != null -> "saved to ${dl.savedPath}"
            dl.skipReason != null -> "SKIPPED: ${dl.skipReason}"
            else -> "download failed"
        }
        val metaSuffix = if (metaParts.isNotEmpty()) "  ($metaParts)" else ""
        sb.append("- $kindSlug/$nameForDisplay$metaSuffix → $destination\n")
    }
    sb.append("]")
    return sb.toString()
}

/**
 * The downloaded documents Axon reads (PDF, Word, PowerPoint, Excel, EPUB, and an old Office file
 * for its save-as message) as Document parts, so the attachment transformer parses them as it does
 * a composer attachment. [keep] copies the file into the chat's own files and returns its URL (the
 * inbox empties after a day); when it can't, the part reads the inbox file. [ocr] false (a chat he
 * is not present for) marks each part so a scanned PDF is read from its text layer only, with no
 * OCR model calls.
 */
/**
 * Z1-A minor: where a Telegram document is kept for the chat. His own go with his attachments
 * ([keepInUploads], filesDir/upload); someone else's stay in the app's cache inbox they were
 * downloaded to (null keeps that file), out of his attachments and the workspace's /upload.
 */
internal fun documentKeep(fromOwner: Boolean, keepInUploads: (File) -> String?): (File) -> String? =
    if (fromOwner) keepInUploads else { _ -> null }

internal fun documentPartsFor(
    downloads: List<DownloadedAttachment>,
    ocr: Boolean = true,
    keep: (File) -> String?,
): List<UIMessagePart.Document> = downloads.mapNotNull { dl ->
    val path = dl.savedPath ?: return@mapNotNull null
    if (dl.attachment.kind != AttachmentKind.DOCUMENT) return@mapNotNull null
    val file = File(path)
    val name = dl.attachment.originalFileName?.takeIf { it.isNotBlank() } ?: file.name
    val kind = me.rerere.rikkahub.data.ai.transformers.documentKindOf(dl.attachment.mimeType, name)
        ?: return@mapNotNull null
    val mime = if (kind == me.rerere.rikkahub.data.ai.transformers.DocumentKind.LEGACY_OFFICE) {
        dl.attachment.mimeType ?: kind.mime
    } else {
        kind.mime
    }
    UIMessagePart.Document(
        url = keep(file) ?: "file://$path",
        fileName = name,
        mime = mime,
        metadata = if (ocr) null else me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer.NO_OCR_METADATA,
    )
}

/**
 * Whether [model] on [provider] takes audio in: a Gemini chat model by key or sign-in. Gemma, an
 * image or a TTS model on Google does not (an audio part made it answer 400).
 */
internal fun chatModelHearsAudio(model: me.rerere.ai.provider.Model, provider: me.rerere.ai.provider.ProviderSetting): Boolean =
    (provider is me.rerere.ai.provider.ProviderSetting.Google || provider is me.rerere.ai.provider.ProviderSetting.GeminiOAuth) &&
        me.rerere.rikkahub.data.ai.transcribe.geminiListens(model)

/**
 * Runs [tool] (transcribe_audio_file: whisper in Termux first, else the cloud service) on [file] and
 * reads its answer as a transcription outcome: the text and which engine made it, no service at
 * all, or why it failed.
 */
internal suspend fun transcribeVoiceNote(tool: me.rerere.ai.core.Tool, file: File): TranscribeOutcome {
    val out = tool.execute(kotlinx.serialization.json.buildJsonObject { put("path", kotlinx.serialization.json.JsonPrimitive(file.absolutePath)) })
    val text = (out.singleOrNull() as? UIMessagePart.Text)?.text
    val json = try {
        text?.let { kotlinx.serialization.json.Json.parseToJsonElement(it) as? kotlinx.serialization.json.JsonObject }
    } catch (notJson: kotlinx.serialization.SerializationException) {
        android.util.Log.w("TelegramVoice", "transcription answer is not JSON", notJson)
        null
    } ?: return TranscribeOutcome.Failed("unreadable", "the transcription gave no readable answer")
    fun str(key: String) = (json[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
    str("text")?.let { heard ->
        val engine = str("engine") ?: ("whisper.cpp in Termux" + (str("model")?.let { " ($it)" } ?: ""))
        return TranscribeOutcome.Text(heard, engine)
    }
    val code = str("error") ?: "failed"
    if (code == "no_transcription_service") return TranscribeOutcome.NoService
    return TranscribeOutcome.Failed(code, str("detail") ?: code)
}

/**
 * The name a Telegram message keeps in its conversation (UIMessageAnnotation.Sender): someone
 * else's, from a chat that is not his own private chat with the bot; none for his own lines, in
 * his chat or in a group he writes in ([ownerChatId] is his Telegram id), so a room shows them as
 * his. The turn stays someone else's either way (othersChat).
 */
internal fun telegramSenderNameFor(m: me.rerere.rikkahub.data.telegram.TelegramIncomingMessage, ownerChatId: Long?): String? = when {
    m.chatId == ownerChatId -> null
    ownerChatId != null && m.senderId == ownerChatId -> null
    else -> m.senderName ?: "someone"
}

/** What a voice note becomes in someone else's chat when the model can't hear audio. */
internal const val VOICE_NOTE_STAND_IN = "[voice note — I can't listen to voice notes here; please type]"

/** A message's voice notes, audio files and video notes, as the model gets them. */
internal data class VoiceNotes(
    /** The clips themselves, for a model that hears audio in someone else's chat. */
    val parts: List<UIMessagePart> = emptyList(),
    /** Lines for the message text: a transcript, the stand-in, or why one failed. */
    val notes: List<String> = emptyList(),
    val transcribed: Int = 0,
    val failures: List<String> = emptyList(),
    /** His own note and no transcription service: only whisper in Termux is left. */
    val noService: Boolean = false,
)

private val CLIP_KINDS = setOf(AttachmentKind.VOICE, AttachmentKind.AUDIO, AttachmentKind.VIDEO_NOTE)

/**
 * His own chat: each clip is transcribed by [transcribe] (his OpenAI, Groq or Gemini provider)
 * and the transcript goes into the message. Someone else's chat never costs a transcription call
 * (no spend for others, as with OCR): a model that hears audio (Gemini) gets the clip itself, any
 * other model a stand-in asking them to type.
 */
internal suspend fun voiceNotesFor(
    downloads: List<DownloadedAttachment>,
    fromOwner: Boolean,
    modelHearsAudio: Boolean,
    transcribe: suspend (File) -> TranscribeOutcome,
): VoiceNotes {
    val clips = downloads.filter { it.savedPath != null && it.attachment.kind in CLIP_KINDS }
    if (clips.isEmpty()) return VoiceNotes()
    if (!fromOwner) {
        if (!modelHearsAudio) return VoiceNotes(notes = listOf(VOICE_NOTE_STAND_IN))
        // A clip the request can't carry (over the inline cap, or all of them over the request
        // budget) would reach the model as "[Audio not sent…]" while the bot says it can hear it.
        val sizes = clips.map { File(it.savedPath!!).length() }
        if (sizes.any { it > AV_INLINE_MAX_BYTES } || sizes.sum() > AV_REQUEST_BUDGET_BYTES) {
            return VoiceNotes(notes = listOf(VOICE_NOTE_STAND_IN))
        }
        return VoiceNotes(
            parts = clips.map { dl ->
                val url = "file://${dl.savedPath}"
                if (dl.attachment.kind == AttachmentKind.VIDEO_NOTE) UIMessagePart.Video(url) else UIMessagePart.Audio(url)
            },
        )
    }
    val notes = mutableListOf<String>()
    val failures = mutableListOf<String>()
    for (dl in clips) {
        val what = when (dl.attachment.kind) {
            AttachmentKind.VOICE -> "Voice note"
            AttachmentKind.VIDEO_NOTE -> "Video note"
            else -> "Audio file"
        }
        when (val outcome = transcribe(File(dl.savedPath!!))) {
            is TranscribeOutcome.Text -> notes += "[$what, transcribed by ${outcome.engine}: ${outcome.text}]"
            is TranscribeOutcome.Failed -> {
                notes += "[$what not transcribed: ${outcome.detail}]"
                failures += outcome.detail
            }
            TranscribeOutcome.NoService -> return VoiceNotes(noService = true)
        }
    }
    return VoiceNotes(notes = notes, transcribed = notes.size - failures.size, failures = failures)
}

/**
 * Build the structured note appended to the user message when inbound photos arrive, so the
 * LLM learns the saved file path(s). Mirrors [buildAttachmentNote] — it lets the model OCR /
 * process the image via file tools or Termux even when the configured model has no vision
 * pipeline. Returns "" when no photo was saved.
 */
internal fun buildPhotoNote(paths: List<String>): String {
    if (paths.isEmpty()) return ""
    val noun = if (paths.size == 1) "photo" else "photos"
    val sb = StringBuilder()
    sb.append("[User attached ${paths.size} $noun with this message:\n")
    for (p in paths) {
        sb.append("- photo → saved to $p\n")
    }
    sb.append("View it directly if you have vision, or process the file at that path (e.g. OCR with `tesseract` via Termux).]")
    return sb.toString()
}

/**
 * Sanitize a Telegram-provided filename before using it as the on-disk filename in the
 * per-chat inbox. Cleans:
 * 1. Strip directory separators (use last path component only).
 * 2. Strip leading dots to avoid hidden-file names.
 * 3. Remove ASCII control characters (0x00–0x1F) and null bytes.
 * 4. Trim whitespace from both ends.
 * 5. Truncate to 200 characters preserving the file extension.
 * 6. If the result is empty after sanitization, fall back to `tg-<timestamp>-<fileIdSuffix>.<ext>`.
 */
internal fun sanitizeAttachmentFilename(
    raw: String?,
    fileId: String,
    fallbackExt: String,
): String {
    if (!raw.isNullOrBlank()) {
        // 1. Take the last path component only (strip directory separators).
        var name = raw.replace('\\', '/').substringAfterLast('/')
        // 2. Strip leading dots.
        name = name.trimStart('.')
        // 3. Remove control characters.
        name = name.filter { it.code > 0x1F }
        // 4. Trim whitespace.
        name = name.trim()
        // 5. Truncate to 200 chars, preserving extension.
        if (name.length > 200) {
            val ext = if (name.contains('.')) ".${name.substringAfterLast('.')}" else ""
            val base = name.substringBeforeLast('.').take(200 - ext.length)
            name = "$base$ext"
        }
        if (name.isNotEmpty()) return name
    }
    // 6. Fallback.
    return "tg-${System.currentTimeMillis()}-${fileId.takeLast(8)}.$fallbackExt"
}

/**
 * Return a [File] in [dir] with [preferredName] that does not already exist.
 * If a file with that name already exists, appends `-<timestamp>` before the extension.
 */
internal fun uniqueFile(dir: File, preferredName: String): File {
    val candidate = File(dir, preferredName)
    if (!candidate.exists()) return candidate
    val ts = System.currentTimeMillis()
    val ext = if (preferredName.contains('.')) ".${preferredName.substringAfterLast('.')}" else ""
    val base = if (ext.isNotEmpty()) preferredName.substringBeforeLast('.') else preferredName
    return File(dir, "$base-$ts$ext")
}
