package me.rerere.rikkahub.data.ai.transcribe

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

private const val TAG = "AudioChunker"

/** The longest piece one transcription request carries: ten minutes. */
const val CHUNK_MAX_US = 10L * 60 * 1_000_000

/** The largest piece, well under Gemini's 14 MB inline cap and the endpoints' 25 MB. */
const val CHUNK_MAX_BYTES = 8L * 1024 * 1024

/** One piece of a recording, from [startUs] up to (not including) [endUs]. */
data class AudioPiece(val startUs: Long, val endUs: Long)

/**
 * How a recording of [durationUs] and [bytes] is cut: one piece when it is at most ten minutes
 * and [maxBytes], else equal back-to-back pieces, as few as keep each within both.
 */
fun chunkPlan(durationUs: Long, bytes: Long, maxUs: Long = CHUNK_MAX_US, maxBytes: Long = CHUNK_MAX_BYTES): List<AudioPiece> {
    if (durationUs <= 0) return emptyList()
    if (durationUs <= maxUs && bytes <= maxBytes) return listOf(AudioPiece(0, durationUs))
    val byTime = (durationUs + maxUs - 1) / maxUs
    val bySize = if (bytes > 0) (bytes + maxBytes - 1) / maxBytes else 1
    val count = maxOf(byTime, bySize)
    val length = (durationUs + count - 1) / count
    return (0 until count).map { i -> AudioPiece(i * length, minOf((i + 1) * length, durationUs)) }
}

/**
 * Cuts a recording into pieces for transcription, into [outDir]. Returns the file itself when it
 * needs no cut, the pieces when it does, or null when it should be cut but can't be here.
 */
fun interface AudioSplitter {
    fun split(file: File, outDir: File): List<File>?
}

/**
 * Cuts without re-encoding: the audio track's samples are copied into new files, AAC into .m4a
 * and Opus into .ogg (Android 10+). Other codecs (MP3, FLAC, PCM WAV) are not cut: null.
 */
object MediaAudioSplitter : AudioSplitter {
    override fun split(file: File, outDir: File): List<File>? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            val format = extractor.getTrackFormat(track)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else -1L
            if (durationUs <= 0) return if (file.length() <= CHUNK_MAX_BYTES) listOf(file) else null
            val plan = chunkPlan(durationUs, file.length())
            // A video note's audio track alone is a smaller, plainer file; a short audio file goes as it is.
            if (plan.size <= 1 && extractor.trackCount == 1) return listOf(file)
            val (container, ext) = when (format.getString(MediaFormat.KEY_MIME)) {
                MediaFormat.MIMETYPE_AUDIO_AAC -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4 to "m4a"
                MediaFormat.MIMETYPE_AUDIO_OPUS ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG to "ogg" else return null
                else -> return null
            }
            extractor.selectTrack(track)
            val capacity = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 256 * 1024
            val buffer = ByteBuffer.allocate(capacity.coerceAtLeast(64 * 1024))
            val info = MediaCodec.BufferInfo()
            outDir.mkdirs()
            return plan.mapIndexed { index, piece ->
                val out = File(outDir, "${file.nameWithoutExtension}_part${index + 1}.$ext")
                val muxer = MediaMuxer(out.absolutePath, container)
                try {
                    val outTrack = muxer.addTrack(format)
                    muxer.start()
                    extractor.seekTo(piece.startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    while (true) {
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val time = extractor.sampleTime
                        if (time >= piece.endUs) break
                        if (time >= piece.startUs) {
                            val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            info.set(0, size, time - piece.startUs, flags)
                            muxer.writeSampleData(outTrack, buffer, info)
                        }
                        extractor.advance()
                    }
                    muxer.stop()
                } finally {
                    muxer.release()
                }
                out
            }
        } catch (e: IOException) {
            Log.w(TAG, "can't cut ${file.name}", e)
            return null
        } catch (e: RuntimeException) {
            // MediaExtractor / MediaMuxer refuse a file or a format with IllegalState / IllegalArgument.
            Log.w(TAG, "can't cut ${file.name}", e)
            return null
        } finally {
            extractor.release()
        }
    }
}
