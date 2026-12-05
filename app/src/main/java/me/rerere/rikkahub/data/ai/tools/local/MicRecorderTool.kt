package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffect
import android.Manifest
import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.io.IOException
import java.util.UUID

/** The longest recording: 30 minutes (a meeting); transcribe_audio_file takes it in ten-minute pieces. */
internal const val RECORD_MAX_MS = 30 * 60_000

/** The length a call records for: 10 s when not given, 1 s to [RECORD_MAX_MS]. */
internal fun recordDurationMs(requested: Int?): Int = (requested ?: 10_000).coerceIn(1_000, RECORD_MAX_MS)

internal const val MIC_NEEDS_APP_OPEN = "Android blocks the microphone while Axon is in the background. Open Axon and ask again."

internal const val MIC_SERVICE_NOT_STARTED = "The microphone service didn't start. Try again."

internal const val SILENT_RECORDING_NOTE =
    "The recording is silent: the phone may have locked or another app took the mic. Keep Axon on screen and record again."

/** What record_audio needs from the phone; tests stand in for it. */
internal interface MicHost {
    /** Axon has a visible screen: the only time Android lets it start a microphone foreground service. */
    fun appVisible(): Boolean

    /**
     * Starts the microphone foreground service and waits until it is in the foreground; false when
     * Android refused it. The caller calls [stopMicService] after every attempt, refused or not.
     */
    suspend fun startMicService(): Boolean

    fun stopMicService()

    /**
     * Voice mode's own microphone service is up (it outlives a locked screen): Axon holds the mic
     * while it runs, so a recording may start under it even with no screen visible.
     */
    fun voiceSessionHoldsMic(): Boolean = false

    /** A new recorder; a broken audio stack can make this throw. */
    fun newRecorder(): MediaRecorder
}

/** How long record_audio waits for the recording service's notification to be up. */
private const val MIC_SERVICE_WAIT_MS = 3_000L

/** The real phone: the process lifecycle says whether a screen of Axon's is started (visible). */
internal class AndroidMicHost(private val context: Context) : MicHost {
    override fun appVisible(): Boolean =
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)

    /**
     * Refused, or not up in time, it returns false and leaves the stop to the caller: record_audio
     * stops the service after every start it attempted (a plainly started service stops safely
     * before startForeground), a cancel during this wait included.
     */
    override suspend fun startMicService(): Boolean {
        val service = me.rerere.rikkahub.service.RecordingForegroundService
        if (!service.start(context)) return false
        return service.awaitForeground(MIC_SERVICE_WAIT_MS)
    }

    override fun stopMicService() = me.rerere.rikkahub.service.RecordingForegroundService.stop(context)

    override fun voiceSessionHoldsMic(): Boolean = me.rerere.rikkahub.service.VoiceSessionForegroundService.running

    override fun newRecorder(): MediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        MediaRecorder(context)
    } else {
        @Suppress("DEPRECATION")
        MediaRecorder()
    }
}

/**
 * Waits [durationMs], reading the loudest level since the last read every [pollMs]; true when any
 * read was above 0. Android hands a mic it has taken away (a background app, another app's call)
 * all zeros, while a quiet room still reads above 0.
 */
internal suspend fun listenFor(durationMs: Long, pollMs: Long = 500L, level: () -> Int): Boolean {
    var heard = false
    var left = durationMs
    while (left > 0) {
        val step = minOf(pollMs, left)
        delay(step)
        left -= step
        if (!heard && level() > 0) heard = true
    }
    return heard
}

/**
 * Whether a recording proves a capture: a file with bytes that heard something. An empty file, or
 * a silent one (the mic was taken away, or the phone locked), proves only that it was dispatched.
 */
internal fun recordingProvesCapture(bytes: Long, heard: Boolean): Boolean = bytes > 0 && heard

internal fun micRecorderTool(context: Context, host: MicHost = AndroidMicHost(context)): Tool = Tool(
    name = "record_audio",
    description = """
        Record audio from the microphone for a bounded duration (up to 30 minutes). Returns the
        local file path of the AAC/m4a recording (speech quality, mono). Use sparingly — recording
        without user awareness is intrusive.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("duration_ms", buildJsonObject {
                    put("type", "integer")
                    put("description", "Recording duration in milliseconds (default 10000, min 1000, max 1800000 = 30 minutes)")
                })
            }
        )
    },
    execute = {
        if (!PermissionHelper.hasRuntime(context, listOf(Manifest.permission.RECORD_AUDIO))) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "permission RECORD_AUDIO not granted") }.toString()
                )
            )
        }

        val params = it.jsonObject
        val durationMs = recordDurationMs(params["duration_ms"]?.jsonPrimitive?.intOrNull)

        // A background app gets a silent mic (Android's while-in-use rule), so a request that came
        // while Axon is not on screen (Telegram, a locked phone) is refused before it records nothing.
        val micNeedsAppOpen = listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("error", "mic_needs_app_open")
                    put("detail", MIC_NEEDS_APP_OPEN)
                }.toString()
            )
        )
        // Voice mode with the screen locked: its microphone service already holds the mic, so the
        // recording runs under it (Android would refuse a second one started from the background).
        val underVoiceSession = !host.appVisible() && host.voiceSessionHoldsMic()
        if (!underVoiceSession && !host.appVisible()) return@Tool micNeedsAppOpen

        val recordingsDir = File(context.cacheDir, "recordings").apply { mkdirs() }
        val outputFile = File(recordingsDir, "${UUID.randomUUID()}.m4a")

        var heard = false
        var startAttempted = false
        var made: MediaRecorder? = null
        try {
            // Inside the try, and marked before the call: whatever fails from here on, a cancel
            // during the readiness wait included, the finally takes the service and its "Axon is
            // recording" notification down.
            if (!underVoiceSession) startAttempted = true
            if (!underVoiceSession && !host.startMicService()) {
                // Still on screen: Android was slow or refused it for another reason, not because
                // Axon is in the background.
                if (!host.appVisible()) return@Tool micNeedsAppOpen
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("error", "mic_service_not_started")
                            put("detail", MIC_SERVICE_NOT_STARTED)
                        }.toString()
                    )
                )
            }
            val recorder = try {
                host.newRecorder()
            } catch (e: RuntimeException) {
                android.util.Log.w("MicRecorderTool", "making the recorder failed", e)
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject { put("error", "recorder failed: ${e.message ?: "unknown"}") }.toString()
                    )
                )
            }
            made = recorder
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            // Speech quality: mono 16 kHz at 32 kbps keeps 30 minutes near 7 MB, so each ten-minute
            // piece is far under the transcription services' size caps (the device default could be several times larger).
            recorder.setAudioChannels(1)
            recorder.setAudioSamplingRate(16_000)
            recorder.setAudioEncodingBitRate(32_000)
            recorder.setOutputFile(outputFile.absolutePath)

            try {
                recorder.prepare()
            } catch (e: IOException) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("error", "recorder failed: ${e.message ?: "unknown"}")
                        }.toString()
                    )
                )
            }

            try {
                recorder.start()
            } catch (_: IllegalStateException) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject { put("error", "another recording in progress") }.toString()
                    )
                )
            }

            heard = listenFor(durationMs.toLong()) {
                try {
                    recorder.maxAmplitude
                } catch (e: IllegalStateException) {
                    android.util.Log.w("MicRecorderTool", "reading the recording level failed", e)
                    0
                }
            }
        } finally {
            made?.let { recorder ->
                try {
                    recorder.stop()
                } catch (_: Throwable) {
                    // start() may have failed; stop() can throw. Swallow.
                }
                try {
                    recorder.release()
                } catch (_: Throwable) {
                    // Best-effort.
                }
            }
            if (startAttempted) host.stopMicService()
        }

        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("path", outputFile.absolutePath)
                    put("duration_ms", durationMs)
                    put("bytes", outputFile.length())
                    // A mic Android took away reads all zeros; the file is there but holds nothing.
                    if (!heard) {
                        put("silent", true)
                        put("note", SILENT_RECORDING_NOTE)
                    }
                // A recording is a file on disk. A microphone that produced
                // nothing (permission granted but no input, or an encoder that wrote a header only)
                // used to read as a successful capture.
                }.withEffect(
                    if (recordingProvesCapture(if (outputFile.isFile) outputFile.length() else 0L, heard)) {
                        me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                    } else {
                        me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
                    },
                ).toString()
            )
        )
    }
)
