package me.rerere.ai.util

import android.content.Context
import android.media.ExifInterface
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.Base64
import android.util.Base64OutputStream
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.net.toUri
import me.rerere.ai.ui.UIMessagePart
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

private val supportedTypes = setOf(
    "image/jpeg",
    "image/png",
    "image/gif",
    "image/webp",
)

data class EncodedImage(
    val base64: String,
    val mimeType: String
)

internal enum class ExifTransformType {
    NONE,
    FLIP_HORIZONTAL,
    ROTATE_180,
    FLIP_VERTICAL,
    TRANSPOSE,
    ROTATE_90,
    TRANSVERSE,
    ROTATE_270,
}

internal fun mapExifOrientationToTransform(orientation: Int): ExifTransformType = when (orientation) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifTransformType.FLIP_HORIZONTAL
    ExifInterface.ORIENTATION_ROTATE_180 -> ExifTransformType.ROTATE_180
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifTransformType.FLIP_VERTICAL
    ExifInterface.ORIENTATION_TRANSPOSE -> ExifTransformType.TRANSPOSE
    ExifInterface.ORIENTATION_ROTATE_90 -> ExifTransformType.ROTATE_90
    ExifInterface.ORIENTATION_TRANSVERSE -> ExifTransformType.TRANSVERSE
    ExifInterface.ORIENTATION_ROTATE_270 -> ExifTransformType.ROTATE_270
    ExifInterface.ORIENTATION_NORMAL,
    ExifInterface.ORIENTATION_UNDEFINED
    -> ExifTransformType.NONE

    else -> ExifTransformType.NONE
}

/**
 * Sent in place of an image that could not be read (deleted or moved file). Providers reject an
 * empty text block, so leaving the text empty made every later request in that chat fail.
 */
const val IMAGE_UNREADABLE_PLACEHOLDER = "[image omitted: the attached file could not be read]"

fun UIMessagePart.Image.encodeBase64(withPrefix: Boolean = true): Result<EncodedImage> = runCatching {
    when {
        this.url.startsWith("file://") -> {
            val filePath =
                this.url.toUri().path ?: throw IllegalArgumentException("Invalid file URI: ${this.url}")
            val file = File(filePath)
            if (!file.exists()) {
                throw IllegalArgumentException("File does not exist: ${this.url}")
            }
            val mimeType = file.guessMimeType().getOrThrow()
            // Encoded once per file version: every request of every step re-decoded and
            // re-compressed every photo still in the conversation.
            val (encoded, outputMimeType) = ImageEncodeCache.getOrPut(file, mimeType) { file.compressAndEncode(mimeType) }
            EncodedImage(
                base64 = if (withPrefix) "data:$outputMimeType;base64,$encoded" else encoded,
                mimeType = outputMimeType
            )
        }

        this.url.startsWith("data:") -> {
            // 从 data URL 提取 mime type
            val mimeType = url.substringAfter("data:").substringBefore(";")
            // withPrefix=false must return the bare base64 payload, not the whole
            // "data:<mime>;base64,<payload>" URL — callers that pass withPrefix=false
            // expect exactly what the file:// branch above returns for that flag.
            val payload = if (withPrefix) url else url.substringAfter(",", missingDelimiterValue = "")
            EncodedImage(base64 = payload, mimeType = mimeType)
        }
        this.url.startsWith("http") -> {
            // HTTP URL 无法确定 mime type，默认使用 image/png
            EncodedImage(base64 = url, mimeType = "image/png")
        }
        else -> throw IllegalArgumentException("Unsupported URL format: $url")
    }
}

/**
 * Decode this image part into a [Bitmap] suitable for handing to a local on-device runtime
 * (e.g. LiteRT-LM's [com.google.ai.edge.litertlm.Content.ImageBytes]). Supports `file://`,
 * `content://`, `data:`, and `http(s)://` (the http path reads via Android's content
 * resolver-shaped fallback; pass an OkHttp client externally if you need a richer http
 * fetcher). Returns null when the bitmap cannot be decoded — callers should treat that as
 * "drop this image part" and surface a polite skip to the user.
 *
 * Auto-rotates per EXIF on `file://` paths and bounds the longest side to [maxDimension]
 * so a 12-MP camera image doesn't allocate a 100-MB ARGB_8888 buffer in the multimodal
 * vision encoder's input layer.
 */
fun UIMessagePart.Image.toBitmap(
    context: Context,
    maxDimension: Int = 1536,
): Bitmap? {
    val raw: Bitmap? = runCatching {
        when {
            url.startsWith("data:") -> {
                // data:image/<mime>;base64,<payload>  — decode the base64 directly.
                val payload = url.substringAfter(",", missingDelimiterValue = "")
                if (payload.isEmpty()) return@runCatching null
                val bytes = Base64.decode(payload, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sampleOpts(bytes, maxDimension))
            }
            url.startsWith("file://") -> {
                val path = url.toUri().path ?: return@runCatching null
                BitmapFactory.decodeFile(path, sampleOptsFromFile(path, maxDimension))
            }
            url.startsWith("content://") -> {
                val uri: Uri = url.toUri()
                context.contentResolver.openInputStream(uri).use { stream ->
                    decodeStreamWithSampling(stream, maxDimension, context, uri)
                }
            }
            url.startsWith("http://") || url.startsWith("https://") -> {
                // Bare HTTP fetch — pull as a single buffered read. This path is used by
                // chat surfaces that pasted an https image URL directly; it does NOT honor
                // the app's OkHttp interceptors (auth, network-change pool eviction, etc).
                // Callers that need those should resolve the URL upstream and hand us a
                // file:// or data: instead.
                val conn = java.net.URL(url).openConnection().apply {
                    connectTimeout = 8_000
                    readTimeout = 15_000
                }
                conn.getInputStream().use { stream ->
                    val bytes = stream.readBytes()
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sampleOpts(bytes, maxDimension))
                }
            }
            else -> null
        }
    }.getOrNull()
    if (raw == null) return null
    // Apply EXIF rotation only for file:// (we have a real path to read EXIF from).
    val rotated = if (url.startsWith("file://")) {
        val path = url.toUri().path
        if (path != null) File(path).normalizeByExif(raw) else raw
    } else raw
    return rotated
}

/**
 * Read this audio part's raw container bytes (mp3 / wav / flac / m4a) into a [ByteArray]
 * the on-device runtime can hand off to its audio executor. We do NOT decode to PCM here
 * — LiteRT-LM's [com.google.ai.edge.litertlm.Content.AudioBytes] accepts the encoded
 * container; the runtime decodes internally. Returns null when the URL can't be opened.
 */
fun UIMessagePart.Audio.audioBytes(context: Context): ByteArray? {
    return runCatching {
        when {
            url.startsWith("data:") -> {
                val payload = url.substringAfter(",", missingDelimiterValue = "")
                if (payload.isEmpty()) return@runCatching null
                Base64.decode(payload, Base64.DEFAULT)
            }
            url.startsWith("file://") -> {
                val path = url.toUri().path ?: return@runCatching null
                File(path).takeIf { it.exists() }?.readBytes()
            }
            url.startsWith("content://") -> {
                context.contentResolver.openInputStream(url.toUri())?.use { it.readBytes() }
            }
            url.startsWith("http://") || url.startsWith("https://") -> {
                val conn = java.net.URL(url).openConnection().apply {
                    connectTimeout = 8_000
                    readTimeout = 15_000
                }
                conn.getInputStream().use { it.readBytes() }
            }
            else -> null
        }
    }.getOrNull()
}

private fun sampleOpts(bytes: ByteArray, maxDimension: Int): BitmapFactory.Options {
    val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, probe)
    return BitmapFactory.Options().apply {
        inSampleSize = calculateInSampleSize(probe, maxDimension, maxDimension)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
}

private fun sampleOptsFromFile(path: String, maxDimension: Int): BitmapFactory.Options {
    val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, probe)
    return BitmapFactory.Options().apply {
        inSampleSize = calculateInSampleSize(probe, maxDimension, maxDimension)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
}

private fun decodeStreamWithSampling(
    stream: InputStream?,
    maxDimension: Int,
    context: Context,
    uri: Uri,
): Bitmap? {
    // Probing inSampleSize on a non-seekable content:// stream means a second open.
    val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, probe)
    }
    val opts = BitmapFactory.Options().apply {
        inSampleSize = calculateInSampleSize(probe, maxDimension, maxDimension)
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return BitmapFactory.decodeStream(stream, null, opts)
}

fun UIMessagePart.Video.encodeBase64(withPrefix: Boolean = true): Result<String> = runCatching {
    encodeAv(url, video = true, withPrefix)
}

fun UIMessagePart.Audio.encodeBase64(withPrefix: Boolean = true): Result<String> = runCatching {
    encodeAv(url, video = false, withPrefix)
}

/** The MIME type a video part is sent with: its file's real type ([avMimeType]). */
fun UIMessagePart.Video.mimeType(): String = avFileOrNull(url)?.let { avMimeType(it, video = true) } ?: "video/mp4"

/** The MIME type an audio part is sent with: its file's real type ([avMimeType]). */
fun UIMessagePart.Audio.mimeType(): String = avFileOrNull(url)?.let { avMimeType(it, video = false) } ?: "audio/mp3"

/**
 * Audio and video travel inline (base64 in the request), and Gemini takes a request of at most
 * 20 MB ("Maximum request size is 20 MB total"). Base64 makes a file a third larger, so 14 MB raw
 * is the most one clip, or all clips of one request together ([AV_REQUEST_BUDGET_BYTES]), may
 * be; a larger one is refused here with a reason instead of failing the whole request. The
 * Gemini File API is not used.
 */
const val AV_INLINE_MAX_BYTES = 14L * 1024 * 1024

/** All audio and video of one request together, raw bytes (see [AV_INLINE_MAX_BYTES]). */
const val AV_REQUEST_BUDGET_BYTES = AV_INLINE_MAX_BYTES

/** The size of the local file a file:// URL names, or null when it names none. */
fun avFileSize(url: String): Long? = avFileOrNull(url)?.takeIf { it.isFile }?.length()

/** The file name a file:// URL ends in, for the notes that stand in for a clip. */
fun avFileName(url: String): String = avFileOrNull(url)?.name ?: url.substringAfterLast('/').ifEmpty { url }

/** A clip too large to send inline; its message says so in words the model can pass on. */
class AvTooLargeException(val fileName: String, val bytes: Long) : IllegalArgumentException(
    "$fileName is ${bytes / (1024 * 1024)} MB; audio and video over ${AV_INLINE_MAX_BYTES / (1024 * 1024)} MB can't be sent to the model. Send a shorter clip.",
)

private fun encodeAv(url: String, video: Boolean, withPrefix: Boolean): String {
    require(url.startsWith("file://")) { "Unsupported URL format: $url" }
    val file = avFileOrNull(url) ?: throw IllegalArgumentException("Invalid file URI: $url")
    require(file.exists()) { "File does not exist: $url" }
    if (file.length() > AV_INLINE_MAX_BYTES) throw AvTooLargeException(file.name, file.length())
    val encoded = file.encodeToBase64Streaming()
    return if (withPrefix) "data:${avMimeType(file, video)};base64,$encoded" else encoded
}

/** The local file a file:// URL names (percent-escapes decoded); null when it names none. */
private fun avFileOrNull(url: String): File? {
    if (!url.startsWith("file://")) return null
    return try {
        File(java.net.URI(url))
    } catch (notStrict: IllegalArgumentException) {
        // A URL Android's lenient parser accepts but java.net.URI does not (an unescaped space).
        url.toUri().path?.let(::File)
    } catch (notStrict: java.net.URISyntaxException) {
        url.toUri().path?.let(::File)
    }
}

/**
 * A clip's MIME type as Gemini names it (video and audio understanding docs): from its extension,
 * else from its first bytes; mp4 / mp3 only when neither tells.
 */
fun avMimeType(file: File, video: Boolean): String {
    val byExtension = if (video) VIDEO_MIME[file.extension.lowercase()] else AUDIO_MIME[file.extension.lowercase()]
    if (byExtension != null) return byExtension
    val head = ByteArray(12)
    val read = try {
        file.inputStream().use { it.read(head) }
    } catch (unreadable: java.io.IOException) {
        android.util.Log.w("FileEncoder", "avMimeType: can't read ${file.name}; typed by extension only", unreadable)
        -1
    }
    fun at(offset: Int, text: String) = read >= offset + text.length && String(head, offset, text.length, Charsets.ISO_8859_1) == text
    return when {
        read >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() ->
            if (video) "video/webm" else "audio/webm"
        at(0, "RIFF") && at(8, "WAVE") -> "audio/wav"
        at(0, "RIFF") && at(8, "AVI ") -> "video/avi"
        at(0, "OggS") -> "audio/ogg"
        at(0, "fLaC") -> "audio/flac"
        at(0, "FORM") && (at(8, "AIFF") || at(8, "AIFC")) -> "audio/aiff"
        at(0, "ID3") -> "audio/mp3"
        at(4, "ftyp") && video -> when {
            at(8, "qt  ") -> "video/mov"
            at(8, "3gp") -> "video/3gpp"
            else -> "video/mp4"
        }
        at(4, "ftyp") -> "audio/aac"
        else -> if (video) "video/mp4" else "audio/mp3"
    }
}

private val VIDEO_MIME = mapOf(
    "mp4" to "video/mp4", "m4v" to "video/mp4", "mpeg" to "video/mpeg", "mpg" to "video/mpg",
    "mov" to "video/mov", "avi" to "video/avi", "flv" to "video/x-flv", "webm" to "video/webm",
    "wmv" to "video/wmv", "3gp" to "video/3gpp", "3gpp" to "video/3gpp",
)

private val AUDIO_MIME = mapOf(
    "wav" to "audio/wav", "mp3" to "audio/mp3", "aif" to "audio/aiff", "aiff" to "audio/aiff",
    // Gemini documents wav, mp3, aiff, aac, ogg and flac: an m4a/mp4 voice note is AAC, Opus is
    // carried in Ogg (a Telegram voice note).
    "aac" to "audio/aac", "ogg" to "audio/ogg", "oga" to "audio/ogg", "opus" to "audio/ogg",
    "flac" to "audio/flac", "m4a" to "audio/aac", "mp4" to "audio/aac", "mpga" to "audio/mpeg", "weba" to "audio/webm",
)

/**
 * The long side an image is sent at. Claude rejects sides over 2000 px once a request carries
 * more than 20 images (and over 8000 px always), and every provider downscales large images
 * anyway; a full-size photo was upload and on-phone compression work with nothing gained.
 */
internal const val IMAGE_MAX_DIMENSION = 2_000

/**
 * P2 - the size an image of [width] x [height] is sent at (sampled down by powers of two to fit
 * [IMAGE_MAX_DIMENSION]). A screenshot tool reports it, so the model can turn what it sees into
 * screen pixels instead of tapping on image pixels.
 */
fun encodedImageSize(width: Int, height: Int): Pair<Int, Int> {
    val sample = calculateImageInSampleSize(width, height, IMAGE_MAX_DIMENSION, IMAGE_MAX_DIMENSION.toLong() * IMAGE_MAX_DIMENSION)
    return (width / sample) to (height / sample)
}

/** The long side of a photo sent to a video or image service (animate, edit). */
const val VENDOR_PHOTO_MAX_SIDE = 2048

/** JPEG quality of a photo sent to a service. */
const val VENDOR_PHOTO_JPEG_QUALITY = 85

/**
 * The size a [width] x [height] photo is sent to a service at: its long side at most [maxSide],
 * its shape kept, never 0. A photo already small enough keeps its size.
 */
fun vendorPhotoSize(width: Int, height: Int, maxSide: Int = VENDOR_PHOTO_MAX_SIDE): Pair<Int, Int> {
    val long = maxOf(width, height)
    if (long <= maxSide || long <= 0) return width to height
    val scale = maxSide.toDouble() / long
    return maxOf(1, Math.round(width * scale).toInt()) to maxOf(1, Math.round(height * scale).toInt())
}

/**
 * This photo as a service gets it (animate, edit): turned upright by its EXIF orientation, scaled
 * to [vendorPhotoSize], and re-encoded as JPEG at quality [VENDOR_PHOTO_JPEG_QUALITY]. A 12 MP camera
 * photo (4-8 MB) becomes a few hundred KB, inside every vendor's data-URI limit.
 */
fun File.vendorPhotoJpeg(): ByteArray {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(absolutePath, bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Can't read the photo $name" }
    // Decode at a power-of-two step that still leaves at least the target size, then scale exactly.
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= VENDOR_PHOTO_MAX_SIDE) sample *= 2
    val decoded = BitmapFactory.decodeFile(absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        ?: throw IllegalArgumentException("Can't read the photo $name")
    val upright = normalizeByExif(decoded)
    val (w, h) = vendorPhotoSize(upright.width, upright.height)
    val sized = if (w == upright.width && h == upright.height) upright else upright.scale(w, h, filter = true)
    // JPEG has no alpha: a transparent PNG or WebP is laid on white first (it came out black).
    val scaled = if (sized.hasAlpha()) onWhite(sized) else sized
    return try {
        ByteArrayOutputStream().also { out -> scaled.compress(Bitmap.CompressFormat.JPEG, VENDOR_PHOTO_JPEG_QUALITY, out) }.toByteArray()
    } finally {
        if (scaled !== sized) scaled.recycle()
        if (sized !== upright) sized.recycle()
        if (upright !== decoded) upright.recycle()
        decoded.recycle()
    }
}

/** [bitmap] as an opaque copy laid on white, a row at a time ([flattenOnWhite]). */
private fun onWhite(bitmap: Bitmap): Bitmap {
    val out = createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
    val row = IntArray(bitmap.width)
    for (y in 0 until bitmap.height) {
        bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
        flattenOnWhite(row)
        out.setPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
    }
    return out
}

/** Lays each ARGB pixel of [pixels] on white, in place: the result is opaque, a transparent pixel white. */
fun flattenOnWhite(pixels: IntArray) {
    for (i in pixels.indices) {
        val c = pixels[i]
        val a = c ushr 24
        if (a == 0xFF) continue
        fun over(channel: Int) = (channel * a + 0xFF * (0xFF - a)) / 0xFF
        val red = over((c shr 16) and 0xFF)
        val green = over((c shr 8) and 0xFF)
        val blue = over(c and 0xFF)
        pixels[i] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
    }
}

private fun File.compressAndEncode(
    mimeType: String,
    maxDimension: Int = IMAGE_MAX_DIMENSION,
    maxPixels: Long = IMAGE_MAX_DIMENSION.toLong() * IMAGE_MAX_DIMENSION,
    quality: Int = 85
): Pair<String, String> {
    // GIF 保持原样（可能是动图）
    if (mimeType == "image/gif") {
        return Pair(encodeToBase64Streaming(), mimeType)
    }

    // 读取图片尺寸
    val options = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
    }
    BitmapFactory.decodeFile(absolutePath, options)

    options.inSampleSize = calculateImageInSampleSize(
        width = options.outWidth,
        height = options.outHeight,
        maxDimension = maxDimension,
        maxPixels = maxPixels
    )
    options.inJustDecodeBounds = false

    val bitmap = BitmapFactory.decodeFile(absolutePath, options)
        ?: throw IllegalArgumentException("Failed to decode image: $absolutePath")
    val normalizedBitmap = normalizeByExif(bitmap)

    return try {
        val byteArrayOutputStream = ByteArrayOutputStream()
        // 强制使用 JPEG 格式，因为很多提供商不支持 webp
        Base64OutputStream(byteArrayOutputStream, Base64.NO_WRAP).use { base64Stream ->
            normalizedBitmap.compress(Bitmap.CompressFormat.JPEG, quality, base64Stream)
        }
        Pair(byteArrayOutputStream.toString(Charsets.ISO_8859_1.name()), "image/jpeg")
    } finally {
        if (normalizedBitmap !== bitmap) {
            normalizedBitmap.recycle()
        }
        bitmap.recycle()
    }
}

private fun File.normalizeByExif(bitmap: Bitmap): Bitmap {
    val orientation = runCatching {
        ExifInterface(absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val transform = mapExifOrientationToTransform(orientation)
    return applyExifTransform(bitmap, transform)
}

private fun applyExifTransform(bitmap: Bitmap, transform: ExifTransformType): Bitmap {
    if (transform == ExifTransformType.NONE) return bitmap

    val matrix = Matrix()
    when (transform) {
        ExifTransformType.NONE -> return bitmap
        ExifTransformType.FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifTransformType.ROTATE_180 -> matrix.setRotate(180f)
        ExifTransformType.FLIP_VERTICAL -> matrix.setScale(1f, -1f)
        ExifTransformType.TRANSPOSE -> {
            matrix.setRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifTransformType.ROTATE_90 -> matrix.setRotate(90f)
        ExifTransformType.TRANSVERSE -> {
            matrix.setRotate(270f)
            matrix.postScale(-1f, 1f)
        }
        ExifTransformType.ROTATE_270 -> matrix.setRotate(270f)
    }

    return runCatching {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }.getOrElse { bitmap }
}

private fun File.encodeToBase64Streaming(): String {
    val byteArrayOutputStream = ByteArrayOutputStream()
    Base64OutputStream(byteArrayOutputStream, Base64.NO_WRAP).use { base64Stream ->
        inputStream().use { input ->
            input.copyTo(base64Stream, bufferSize = 8 * 1024)
        }
    }
    return byteArrayOutputStream.toString(Charsets.ISO_8859_1.name())
}

internal fun calculateImageInSampleSize(
    width: Int,
    height: Int,
    maxDimension: Int,
    maxPixels: Long
): Int {
    if (width <= 0 || height <= 0) return 1

    var inSampleSize = 1
    while (
        (height / inSampleSize) > maxDimension ||
        (width / inSampleSize) > maxDimension ||
        (width.toLong() / inSampleSize) * (height.toLong() / inSampleSize) > maxPixels
    ) {
        inSampleSize *= 2
    }
    return inSampleSize
}

// Dimension-only sampling for the on-device decode paths (sampleOpts /
// sampleOptsFromFile / decodeStreamWithSampling). compressAndEncode uses the
// pixel-capped calculateImageInSampleSize above; these callers intentionally
// bound by max edge length only and must keep their original behaviour.
private fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
    val height = options.outHeight
    val width = options.outWidth
    var inSampleSize = 1
    while ((height / inSampleSize) > reqHeight || (width / inSampleSize) > reqWidth) {
        inSampleSize *= 2
    }
    return inSampleSize
}

private fun File.guessMimeType(): Result<String> = runCatching {
    inputStream().use { input ->
        val bytes = ByteArray(16)
        val read = input.read(bytes)
        if (read < 12) error("File too short to determine MIME type")

        // 判断 HEIF/HEIC/AVIF 格式：ISO-BMFF 容器，"ftyp" box 位于字节 4..8，主品牌码位于 8..12
        // 新手机的 HDR HEIF 照片常用 heix/hevc/mif1/msf1 等品牌码，而非仅 heic，需全部识别
        if (bytes.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp") {
            when (bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII)) {
                "heic", "heix", "heim", "heis",
                "hevc", "hevx", "hevm", "hevs",
                "mif1", "msf1", "heif",
                    -> return@runCatching "image/heic"

                "avif", "avis" -> return@runCatching "image/avif"
            }
        }

        // 判断 JPEG 格式：开头为 0xFF 0xD8
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
            return@runCatching "image/jpeg"
        }

        // 判断 PNG 格式：开头为 89 50 4E 47 0D 0A 1A 0A
        if (bytes.copyOfRange(0, 8).contentEquals(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            )
        ) {
            return@runCatching "image/png"
        }

        // 判断WebP格式：开头为 "RIFF" + 4字节长度 + "WEBP"
        if (bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" && bytes.copyOfRange(8, 12)
                .toString(Charsets.US_ASCII) == "WEBP"
        ) {
            return@runCatching "image/webp"
        }

        // 判断 GIF 格式：开头为 "GIF89a" 或 "GIF87a"
        val header = bytes.copyOfRange(0, 6).toString(Charsets.US_ASCII)
        if (header == "GIF89a" || header == "GIF87a") {
            return@runCatching "image/gif"
        }

        error(
            "Failed to guess MIME type: $header, ${
                bytes.joinToString(",") {
                    it.toUByte().toString()
                }
            }"
        )
    }
}

/**
 * Encoded images by file version (path, size, modified time, type), least recently used
 * dropped past [MAX_BYTES] of base64. In memory only: a restart encodes each image once more.
 */
internal object ImageEncodeCache {
    private const val MAX_BYTES = 48L * 1024 * 1024
    private val entries = LinkedHashMap<String, Pair<String, String>>(16, 0.75f, true)
    private var bytes = 0L

    @Synchronized
    private fun get(key: String): Pair<String, String>? = entries[key]

    @Synchronized
    private fun put(key: String, value: Pair<String, String>) {
        entries.put(key, value)?.let { bytes -= it.first.length }
        bytes += value.first.length
        val iterator = entries.entries.iterator()
        while (bytes > MAX_BYTES && iterator.hasNext()) {
            val eldest = iterator.next()
            if (eldest.key == key) continue
            bytes -= eldest.value.first.length
            iterator.remove()
        }
    }

    fun getOrPut(file: File, mimeType: String, encode: () -> Pair<String, String>): Pair<String, String> {
        val key = "${file.absolutePath}|${file.length()}|${file.lastModified()}|$mimeType"
        get(key)?.let { return it }
        return encode().also { put(key, it) }
    }
}
