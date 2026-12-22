package me.rerere.rikkahub.videogen

import android.content.Context
import android.util.Log
import androidx.work.ExistingWorkPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.util.vendorPhotoJpeg
import me.rerere.rikkahub.data.db.dao.VideoGenTaskDao
import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import me.rerere.rikkahub.data.db.entity.VideoGenTaskEntity
import me.rerere.common.net.withEgressGuard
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
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

/** The error of a job the app stopped asking about after a day; the provider gave no verdict on it. */
internal const val VIDEO_NO_ANSWER =
    "No finished video after 24 hours. Check again, or look in your account at the provider."

/**
 * Every error text that means "the app stopped asking", not "the provider said no". Besides
 * [VIDEO_NO_ANSWER], the ones older versions wrote (40 minutes, 24 hours, the key taken out): those
 * videos were paid for too, so they can be checked again as well.
 */
private val GIVEN_UP_ERRORS: List<String> = listOf(
    VIDEO_NO_ANSWER,
    "Timed out waiting for the provider",
    "No result after 24 h - the provider task expired",
) + VideoGenProvider.entries.map { "API key for ${it.displayName} is no longer configured" }

/** Whether the app gave this job up without a verdict, so "Check again" can open it ([VideoGenRepository.checkAgain]). */
internal val VideoGenTaskEntity.isGivenUp: Boolean
    get() = status == VideoGenTaskEntity.STATUS_FAILED && error in GIVEN_UP_ERRORS

internal val VideoGenTaskEntity.isFinished: Boolean
    get() = status == VideoGenTaskEntity.STATUS_SUCCEEDED || status == VideoGenTaskEntity.STATUS_FAILED

/** The provider made this video ([VideoGenTaskEntity.outputUrl] is its copy), but it is not on the phone. */
internal val VideoGenTaskEntity.isMadeButNotSaved: Boolean
    get() = outputUrl != null && status != VideoGenTaskEntity.STATUS_SUCCEEDED

/** Why a video the provider finished could not be kept here, in the words he reads. */
internal enum class SaveProblem(val words: String) {
    NO_SPACE("there is not enough free space on the phone"),
    TOO_BIG("the file is larger than ${VideoGenRepository.MAX_VIDEO_BYTES / (1024 * 1024)} MB"),
    TOO_SLOW("the download took too long"),
    BROKE_OFF("the download broke off"),
    BAD_LINK("the provider's link did not give the file"),
}

/**
 * The [SaveProblem]s met so far by a job that is still open, the latest last. They are kept in the
 * row's error, one a line: an open job has no other error, and he is told of each of them once
 * ([VideoGenTaskEntity.notified] says whether the latest new one was).
 */
private val VideoGenTaskEntity.saveProblems: List<String>
    get() = if (isFinished || !isMadeButNotSaved) emptyList() else error?.lines().orEmpty()

/** Why the last try to save this open job's finished video failed; null when none has. */
internal val VideoGenTaskEntity.saveProblem: String? get() = saveProblems.lastOrNull()

/** A download refused or cut short for a reason worth telling him. */
private class SaveFailure(val problem: SaveProblem, message: String) : IOException(message)

private fun saveProblemOf(e: Exception): SaveProblem = when {
    e is SaveFailure -> e.problem
    // The call's own time limit, and a connection that stands still.
    e is InterruptedIOException -> SaveProblem.TOO_SLOW
    generateSequence<Throwable>(e) { it.cause }.any { it.message.orEmpty().contains("ENOSPC") } -> SaveProblem.NO_SPACE
    e is IOException -> SaveProblem.BROKE_OFF
    else -> SaveProblem.BAD_LINK
}

/** One poll iteration's outcome, driving [VideoGenPollWorker]. */
sealed interface PollOutcome {
    data class Running(val row: VideoGenTaskEntity) : PollOutcome
    data class Terminal(val row: VideoGenTaskEntity) : PollOutcome
    data object NotFound : PollOutcome

    /** Nothing learned (offline, a vendor error, no key, a download that failed): the job stays open. */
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
    /** Room left where the videos are kept; a test sets it. */
    private val freeBytes: (File) -> Long = { freeNow(it) },
) {
    companion object {
        private const val TAG = "VideoGenRepository"
        const val MAX_VIDEO_BYTES = 256L * 1024 * 1024

        /** The whole video download, under the poll worker's 10-minute ceiling (the guard's default is 30 s). */
        const val VIDEO_DOWNLOAD_CALL_TIMEOUT_MS = 8 * 60_000L

        /** Finished-row retention applied by [resumeSweep]. */
        private const val RETENTION_MS = 30L * 24 * 60 * 60 * 1000

        // Only a go/no-go check on space; nothing here allocates on the strength of it.
        @android.annotation.SuppressLint("UsableSpace")
        private fun freeNow(dir: File): Long = dir.usableSpace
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

    private val polling = ConcurrentHashMap<String, Mutex>()

    /**
     * Query the provider once; persist the transition; download on success. One poll of a job at a
     * time: a poll that was replaced while it downloads finishes cleaning up before the next starts,
     * so one paid video is never saved twice.
     */
    suspend fun poll(id: String): PollOutcome = polling.getOrPut(id) { Mutex() }.withLock { pollOnce(id) }

    private suspend fun pollOnce(id: String): PollOutcome = runCatching {
        val row = dao.getById(id) ?: return@runCatching PollOutcome.NotFound
        if (row.isFinished) return@runCatching PollOutcome.Terminal(row)
        val config = prefs.current()
        val provider = VideoGenProvider.entries.firstOrNull { it.storageKey == row.provider }
            ?: return@runCatching markFailed(row, "Unknown provider '${row.provider}'")
        // Asked with the model the job was made with: fal's status address is built from it, and he
        // may have picked another since. A key taken out may come back: no reason to end the job.
        val setting = config.copy(models = config.models + (provider to row.modelId)).toProviderSetting(provider)
            ?: return@runCatching PollOutcome.Error("no API key for ${provider.displayName}")
        val task = manager.query(setting, row.taskId).getOrThrow()
        when (task.status) {
            VideoGenerationStatus.SUCCEEDED -> {
                val output = task.outputs.firstOrNull()
                    ?: return@runCatching markFailed(row, "Provider reported success without an output")
                // The link is on the job before the download starts: one that fails still leaves it.
                val linked = row.copy(outputUrl = output.url, updatedAt = System.currentTimeMillis())
                if (row.outputUrl != output.url) dao.update(linked)
                // Self-healing success finalize. The old order (download ->
                // task update -> gallery insert) lost the video when the process died in
                // the window, and the sweep only re-enqueues UNFINISHED rows, so nothing
                // healed it. Now: reuse an already-downloaded file (localPath is persisted
                // as soon as the bytes land), insert the gallery row idempotently by path,
                // and only then flip the task terminal - every crash window re-heals on
                // the next poll, with the insert guarded against duplicates.
                val existingFile = row.localPath?.let { File(it) }?.takeIf { it.isFile }
                val file = existingFile ?: try {
                    download(output.url, row.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    noteNotSaved(linked, saveProblemOf(e))
                    throw e
                }
                if (row.localPath != file.absolutePath) {
                    dao.update(linked.copy(localPath = file.absolutePath, updatedAt = System.currentTimeMillis()))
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
                val updated = linked.copy(
                    status = VideoGenTaskEntity.STATUS_SUCCEEDED,
                    progress = 100,
                    localPath = file.absolutePath,
                    // Whatever kept it off the phone before is over, and "Video ready" is still to be said.
                    error = null,
                    notified = false,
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
        // A failed poll (or download) leaves the row open; the worker asks again.
        PollOutcome.Error(e.message ?: "poll failed")
    }

    /** Stops asking about [id]: a day went by without the video. [checkAgain] opens it again. */
    suspend fun giveUp(id: String) {
        dao.giveUp(id, VIDEO_NO_ANSWER, System.currentTimeMillis())
    }

    /**
     * "Check again" on a job the app gave up ([isGivenUp]): asks the provider now, then at the slow
     * pace for another day. False when there is nothing to open again: the job is gone, still open,
     * finished, or refused by the provider itself.
     */
    suspend fun checkAgain(id: String): Boolean {
        val now = System.currentTimeMillis()
        if (dao.reopen(id, GIVEN_UP_ERRORS, now) == 0) return false
        // Before the poll, which can finish at once: the notice it posts is the last word.
        VideoGenNotifier.notifyInProgress(context, dao.getById(id))
        VideoGenPollWorker.enqueue(context, id, attempt = VIDEO_FAST_POLLS, reopenedAtMs = now)
        return true
    }

    private suspend fun markFailed(row: VideoGenTaskEntity, message: String): PollOutcome.Terminal {
        val updated = row.copy(
            status = VideoGenTaskEntity.STATUS_FAILED,
            error = message,
            notified = false,
            updatedAt = System.currentTimeMillis(),
        )
        dao.update(updated)
        return PollOutcome.Terminal(updated)
    }

    suspend fun markNotified(id: String) {
        dao.markNotified(id, System.currentTimeMillis())
    }

    /** Puts [problem] on the open job; one he has not heard of yet is to be told ([markToldNotSaved]). */
    private suspend fun noteNotSaved(row: VideoGenTaskEntity, problem: SaveProblem) {
        val before = row.saveProblems
        dao.update(
            row.copy(
                error = (before - problem.words + problem.words).joinToString("\n"),
                notified = row.notified && problem.words in before,
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    /** He was told why [row]'s finished video is not on the phone. */
    suspend fun markToldNotSaved(row: VideoGenTaskEntity) {
        dao.markToldNotSaved(row.id, row.error.orEmpty())
    }

    /**
     * Full-protocol round - the boot/resume sweep [VideoGenTaskDao.unfinished] was
     * written for (both sweep queries had zero callers). A process death between the
     * task-row insert and VideoGenPollWorker.enqueue (or a lost work request) left a
     * 'running' row that nothing ever re-polled - no completion, no notification,
     * visible forever in Settings. Re-enqueues every unfinished row, however old: only a poll may
     * end a job. A chain still alive is kept (its pace, its place in the day, the download it may be
     * in the middle of). Delivers terminal notifications skipped while notifications were off, and
     * applies the retention sweep deleteFinishedBefore() otherwise never got.
     */
    suspend fun resumeSweep() {
        val now = System.currentTimeMillis()
        runCatching {
            dao.unfinished().forEach { row ->
                VideoGenPollWorker.enqueue(context, row.id, policy = ExistingWorkPolicy.KEEP)
            }
            dao.terminalUnnotified().forEach { row ->
                if (VideoGenNotifier.notify(context, row)) markNotified(row.id)
            }
            dao.deleteFinishedBefore(now - RETENTION_MS)
        }.onFailure { Log.w(TAG, "resumeSweep failed", it) }
    }

    /** Fetch the finished video into filesDir/videos with an https + streaming size guard. */
    private suspend fun download(url: String, taskLocalId: String): File = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://")) throw SaveFailure(SaveProblem.BAD_LINK, "Refusing to download a non-https video URL")
        val videosDir = filesManager.getVideosDir()
        val file = File(videosDir, "video_${taskLocalId.take(8)}_${System.currentTimeMillis()}.mp4")
        val request = Request.Builder().url(url).get().build()
        // Provider-returned URLs go through the same egress guard as tool
        // fetches: a hostile/buggy provider response pointing at an RFC1918 host used to be
        // fetched with the unguarded client.
        okHttpClient.withEgressGuard(callTimeoutMs = VIDEO_DOWNLOAD_CALL_TIMEOUT_MS).newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw SaveFailure(SaveProblem.BAD_LINK, "Download failed: HTTP ${response.code}")
            val body = response.body
            val declared = body.contentLength()
            if (declared > MAX_VIDEO_BYTES) throw SaveFailure(SaveProblem.TOO_BIG, "Video of $declared bytes exceeds the download cap")
            // Before the body is read: on a full phone every retry would fetch it again for nothing.
            if (declared > freeBytes(videosDir)) throw SaveFailure(SaveProblem.NO_SPACE, "No room for a video of $declared bytes")
            val source = body.source()
            val sink = file.sink().buffer()
            try {
                val buffer = Buffer()
                var total = 0L
                while (true) {
                    // A poll that was stopped or replaced ends here, not after the whole file.
                    ensureActive()
                    val read = source.read(buffer, 64 * 1024)
                    if (read == -1L) break
                    total += read
                    if (total > MAX_VIDEO_BYTES) throw SaveFailure(SaveProblem.TOO_BIG, "Video exceeds the download cap")
                    sink.write(buffer, read)
                }
                sink.close()
                if (file.length() == 0L) throw SaveFailure(SaveProblem.BAD_LINK, "Downloaded video is empty")
            } catch (e: Exception) {
                // On a full disk the close fails too; the partial file goes all the same.
                runCatching { sink.close() }.onFailure { Log.w(TAG, "closing a partial video failed", it) }
                file.delete()
                throw e
            }
        }
        Log.i(TAG, "Saved generated video to ${file.absolutePath} (${file.length()} bytes)")
        file
    }
}
