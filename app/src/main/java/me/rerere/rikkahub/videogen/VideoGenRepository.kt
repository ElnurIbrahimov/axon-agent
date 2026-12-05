package me.rerere.rikkahub.videogen

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.util.vendorPhotoJpeg
import me.rerere.rikkahub.data.db.dao.VideoGenTaskDao
import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.GenMediaRepository
import me.rerere.videogen.model.VideoGenerationRequest
import me.rerere.videogen.model.VideoGenerationStatus
import me.rerere.videogen.provider.VideoGenerationManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import okio.buffer
import okio.sink
import java.io.File
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/** One poll iteration's outcome, driving [VideoGenPollWorker]. */
sealed interface PollOutcome {
    data class Running(val row: VideoGenTaskEntity) : PollOutcome
    data class Terminal(val row: VideoGenTaskEntity) : PollOutcome
    data object NotFound : PollOutcome
    data class Error(val message: String) : PollOutcome
}

/**
 * Submit + poll + download lifecycle for generate_video tasks. The :videogen module only
 * talks to providers; delivery (task row, download into filesDir/videos, gallery row) lives
 * here. See [VideoGenPollWorker] for the durable driver.
 */
class VideoGenRepository(
    private val context: Context,
    private val dao: VideoGenTaskDao,
    private val manager: VideoGenerationManager,
    private val prefs: VideoGenPreferences,
    private val filesManager: FilesManager,
    private val genMediaRepository: GenMediaRepository,
    private val okHttpClient: OkHttpClient,
) {
    companion object {
        private const val TAG = "VideoGenRepository"
        const val MAX_VIDEO_BYTES = 256L * 1024 * 1024

        /** The whole video download, under the poll worker's 10-minute ceiling (the guard's default is 30 s). */
        const val VIDEO_DOWNLOAD_CALL_TIMEOUT_MS = 8 * 60_000L

        /** Full-protocol round - rows this old can no longer be polled; fail them. */
        private const val STALE_TASK_MS = 24L * 60 * 60 * 1000
        /** Finished-row retention applied by [resumeSweep]. */
        private const val RETENTION_MS = 30L * 24 * 60 * 60 * 1000
    }

    /** Create the provider-side task and persist the row; enqueues the poll worker. */
    private val imageManager by lazy {
        // Replicate holds the request open up to 60 s (Prefer: wait); FLUX and fal poll.
        me.rerere.videogen.image.ImageGenerationManager(
            okHttpClient.newBuilder().readTimeout(120, java.util.concurrent.TimeUnit.SECONDS).build()
        )
    }

    /** The dedicated image service chosen in Settings -> Image generation, or null (chat model). */
    suspend fun imageService(): me.rerere.videogen.image.ImageGenerationProviderSetting? =
        prefs.mediaConfig(IMAGE_MEDIA).imageSetting()

    suspend fun generateImages(
        setting: me.rerere.videogen.image.ImageGenerationProviderSetting,
        prompt: String,
        shape: me.rerere.videogen.image.ImageShape,
        count: Int,
    ): List<me.rerere.videogen.media.MediaBytes> = imageManager.generate(setting, prompt, shape, count)

    /** Edits the images at [sourcePaths] with an edit-capable service model (ImageGenerationManager.edit). */
    suspend fun editImages(
        setting: me.rerere.videogen.image.ImageGenerationProviderSetting,
        prompt: String,
        shape: me.rerere.videogen.image.ImageShape,
        count: Int,
        sourcePaths: List<String>,
    ): List<me.rerere.videogen.media.MediaBytes> {
        // Sent downscaled (long side 2048, JPEG): a full camera photo was over Runway's and
        // Replicate's data-URI limits.
        val sources = withContext(Dispatchers.IO) {
            sourcePaths.map { path -> me.rerere.videogen.media.MediaBytes(File(path).vendorPhotoJpeg(), "image/jpeg") }
        }
        return imageManager.edit(setting, prompt, shape, count, sources)
    }

    private val musicManager by lazy {
        // ElevenLabs answers a long track only when it is done; allow minutes, not seconds.
        me.rerere.videogen.music.MusicGenerationManager(
            okHttpClient.newBuilder().readTimeout(6, java.util.concurrent.TimeUnit.MINUTES).build()
        )
    }

    /** The music service chosen in Settings -> Music generation, or null when none is set up. */
    suspend fun musicService(): me.rerere.videogen.music.MusicGenerationProviderSetting? =
        prefs.mediaConfig(MUSIC_MEDIA).musicSetting()

    suspend fun generateMusic(
        setting: me.rerere.videogen.music.MusicGenerationProviderSetting,
        prompt: String,
        durationSeconds: Int?,
        instrumental: Boolean,
    ): me.rerere.videogen.media.MediaBytes = musicManager.generate(setting, prompt, durationSeconds, instrumental)

    suspend fun submit(
        prompt: String,
        durationSeconds: Int? = null,
        aspectRatio: String? = null,
        resolution: String? = null,
        conversationId: String? = null,
        /** A photo to animate: sent as the first frame, a base64 data URI each vendor's docs accept. */
        imagePath: String? = null,
    ): Result<VideoGenTaskEntity> = runCatching {
        val config = prefs.current()
        val setting = config.toProviderSetting()
            ?: error("No API key configured for ${config.provider.displayName}. Open Settings -> Video generation.")
        val photo = imagePath?.let { path ->
            withContext(Dispatchers.IO) {
                // Downscaled (long side 2048, JPEG) before it goes out; Runway still refuses one over 5 MB.
                "data:image/jpeg;base64,${java.util.Base64.getEncoder().encodeToString(File(path).vendorPhotoJpeg())}"
            }
        }
        val request = VideoGenerationRequest(
            prompt = prompt,
            inputs = listOfNotNull(
                photo?.let {
                    me.rerere.videogen.model.VideoGenerationInput.Image(url = it, role = me.rerere.videogen.model.ImageRole.FIRST_FRAME)
                },
            ),
            durationSeconds = durationSeconds,
            aspectRatio = aspectRatio,
            resolution = resolution,
        )
        val task = manager.create(setting, request).getOrThrow()
        val now = System.currentTimeMillis()
        val entity = VideoGenTaskEntity(
            id = UUID.randomUUID().toString(),
            provider = config.provider.storageKey,
            taskId = task.id,
            modelId = config.modelFor(config.provider),
            prompt = prompt,
            paramsJson = buildJsonObject {
                durationSeconds?.let { put("duration_seconds", it) }
                aspectRatio?.let { put("aspect_ratio", it) }
                resolution?.let { put("resolution", it) }
                imagePath?.let { put("image", File(it).name) }
            }.toString(),
            status = VideoGenTaskEntity.STATUS_RUNNING,
            conversationId = conversationId,
            createdAt = now,
            updatedAt = now,
        )
        dao.insert(entity)
        VideoGenPollWorker.enqueue(context, entity.id)
        entity
    }.onFailure { e ->
        if (e is CancellationException) throw e
    }

    suspend fun get(id: String): VideoGenTaskEntity? = dao.getById(id)

    suspend fun recent(limit: Int = 20): List<VideoGenTaskEntity> = dao.recent(limit)

    /** Query the provider once; persist the transition; download on success. */
    suspend fun poll(id: String): PollOutcome = runCatching {
        val row = dao.getById(id) ?: return@runCatching PollOutcome.NotFound
        if (row.status == VideoGenTaskEntity.STATUS_SUCCEEDED || row.status == VideoGenTaskEntity.STATUS_FAILED) {
            return@runCatching PollOutcome.Terminal(row)
        }
        val config = prefs.current()
        val provider = VideoGenProvider.entries.firstOrNull { it.storageKey == row.provider }
            ?: return@runCatching markFailed(row, "Unknown provider '${row.provider}'")
        val setting = config.toProviderSetting(provider)
            ?: return@runCatching markFailed(row, "API key for ${provider.displayName} is no longer configured")
        val task = manager.query(setting, row.taskId).getOrThrow()
        when (task.status) {
            VideoGenerationStatus.SUCCEEDED -> {
                val output = task.outputs.firstOrNull()
                    ?: return@runCatching markFailed(row, "Provider reported success without an output")
                // Self-healing success finalize. The old order (download ->
                // task update -> gallery insert) lost the video when the process died in
                // the window, and the sweep only re-enqueues UNFINISHED rows, so nothing
                // healed it. Now: reuse an already-downloaded file (localPath is persisted
                // as soon as the bytes land), insert the gallery row idempotently by path,
                // and only then flip the task terminal - every crash window re-heals on
                // the next poll, with the insert guarded against duplicates.
                val existingFile = row.localPath?.let { File(it) }?.takeIf { it.isFile }
                val file = existingFile ?: download(output.url, row.id)
                if (row.localPath != file.absolutePath) {
                    dao.update(row.copy(localPath = file.absolutePath, updatedAt = System.currentTimeMillis()))
                }
                val mediaPath = "videos/${file.name}"
                if (!genMediaRepository.mediaExistsByPath(mediaPath)) {
                    genMediaRepository.insertMedia(
                        GenMediaEntity(
                            path = mediaPath,
                            modelId = row.modelId,
                            prompt = row.prompt,
                            createAt = System.currentTimeMillis(),
                            type = GenMediaEntity.TYPE_VIDEO_GENERATION,
                        )
                    )
                }
                val updated = row.copy(
                    status = VideoGenTaskEntity.STATUS_SUCCEEDED,
                    progress = 100,
                    outputUrl = output.url,
                    localPath = file.absolutePath,
                    updatedAt = System.currentTimeMillis(),
                )
                dao.update(updated)
                PollOutcome.Terminal(updated)
            }

            VideoGenerationStatus.FAILED,
            VideoGenerationStatus.CANCELLED,
            VideoGenerationStatus.EXPIRED,
            -> markFailed(row, task.error?.message ?: "Provider status: ${task.status.name}")

            VideoGenerationStatus.QUEUED,
            VideoGenerationStatus.RUNNING,
            VideoGenerationStatus.UNKNOWN,
            -> {
                val updated = row.copy(
                    status = VideoGenTaskEntity.STATUS_RUNNING,
                    updatedAt = System.currentTimeMillis(),
                )
                dao.update(updated)
                PollOutcome.Running(updated)
            }
        }
    }.getOrElse { e ->
        if (e is CancellationException) throw e
        // Transient poll failures (network) leave the row running; the worker retries.
        PollOutcome.Error(e.message ?: "poll failed")
    }

    suspend fun markFailed(id: String, message: String) {
        dao.getById(id)?.let { markFailed(it, message) }
    }

    private suspend fun markFailed(row: VideoGenTaskEntity, message: String): PollOutcome.Terminal {
        val updated = row.copy(
            status = VideoGenTaskEntity.STATUS_FAILED,
            error = message,
            updatedAt = System.currentTimeMillis(),
        )
        dao.update(updated)
        return PollOutcome.Terminal(updated)
    }

    suspend fun markNotified(id: String) {
        dao.getById(id)?.let { dao.update(it.copy(notified = true, updatedAt = System.currentTimeMillis())) }
    }

    /**
     * Full-protocol round - the boot/resume sweep [VideoGenTaskDao.unfinished] was
     * written for (both sweep queries had zero callers). A process death between the
     * task-row insert and VideoGenPollWorker.enqueue (or a lost work request) left a
     * 'running' row that nothing ever re-polled - no completion, no notification,
     * visible forever in Settings. Re-enqueues unfinished rows (unique work REPLACE is
     * idempotent), fails rows whose provider task can no longer be polled, delivers
     * terminal notifications skipped while notifications were off, and applies the
     * retention sweep deleteFinishedBefore() otherwise never got.
     */
    suspend fun resumeSweep() {
        val now = System.currentTimeMillis()
        runCatching {
            dao.unfinished().forEach { row ->
                if (now - row.updatedAt > STALE_TASK_MS) {
                    markFailed(row, "No result after 24 h - the provider task expired")
                } else {
                    VideoGenPollWorker.enqueue(context, row.id)
                }
            }
            dao.terminalUnnotified().forEach { row ->
                if (VideoGenNotifier.notify(context, row)) markNotified(row.id)
            }
            dao.deleteFinishedBefore(now - RETENTION_MS)
        }.onFailure { Log.w(TAG, "resumeSweep failed", it) }
    }

    /** Fetch the finished video into filesDir/videos with an https + streaming size guard. */
    private suspend fun download(url: String, taskLocalId: String): File = withContext(Dispatchers.IO) {
        require(url.startsWith("https://")) { "Refusing to download a non-https video URL" }
        val videosDir = filesManager.getVideosDir()
        val file = File(videosDir, "video_${taskLocalId.take(8)}_${System.currentTimeMillis()}.mp4")
        val request = Request.Builder().url(url).get().build()
        // Provider-returned URLs go through the same egress guard as tool
        // fetches: a hostile/buggy provider response pointing at an RFC1918 host used to be
        // fetched with the unguarded client.
        okHttpClient.withEgressGuard(callTimeoutMs = VIDEO_DOWNLOAD_CALL_TIMEOUT_MS).newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Download failed: HTTP ${response.code}" }
            val body = response.body
            val declared = body.contentLength()
            check(declared <= MAX_VIDEO_BYTES) { "Video exceeds the ${MAX_VIDEO_BYTES / (1024 * 1024)} MiB download cap" }
            val source = body.source()
            val sink = file.sink().buffer()
            try {
                val buffer = Buffer()
                var total = 0L
                while (true) {
                    val read = source.read(buffer, 64 * 1024)
                    if (read == -1L) break
                    total += read
                    if (total > MAX_VIDEO_BYTES) {
                        error("Video exceeds the ${MAX_VIDEO_BYTES / (1024 * 1024)} MiB download cap")
                    }
                    sink.write(buffer, read)
                }
            } catch (e: Exception) {
                sink.close()
                file.delete()
                throw e
            }
            sink.close()
        }
        check(file.length() > 0L) { "Downloaded video is empty" }
        Log.i(TAG, "Saved generated video to ${file.absolutePath} (${file.length()} bytes)")
        file
    }
}
