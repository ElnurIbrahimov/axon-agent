package me.rerere.locallm

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import okhttp3.OkHttpClient
import okhttp3.Request
import me.rerere.common.crypto.sha256Hex
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

private const val TAG = "ModelInstall"

/**
 * A HuggingFace `/resolve/` URL is immutable only when its ref is a
 * commit hash; `main`/`dev`/branch names can move between a download and its resume, which
 * would splice two file versions together into a corrupt model. Anything not pinned to a
 * 7–40 char hex commit is treated as mutable (resume discarded).
 */
internal fun isImmutableHuggingFaceResolveUrl(url: String): Boolean {
    val marker = "/resolve/"
    val index = url.indexOf(marker)
    if (index < 0) return false
    val ref = url.substring(index + marker.length).substringBefore('/')
    return Regex("^[0-9a-fA-F]{7,40}$").matches(ref)
}

/** Extra headroom kept free beyond the download itself (temp sidecars, page cache). */
internal const val FREE_SPACE_RESERVE_BYTES = 64L * 1024 * 1024

/** Refuse to start a download that cannot fit on disk. */
internal fun hasSufficientFreeSpace(
    usableBytes: Long,
    neededBytes: Long,
    reserveBytes: Long = FREE_SPACE_RESERVE_BYTES,
): Boolean = usableBytes >= neededBytes.coerceAtLeast(0) + reserveBytes

/** Normalizes a catalog checksum; malformed values disable verification (never match). */
internal fun normalizeSha256(expected: String?): String? =
    expected?.trim()?.lowercase()?.takeIf { value ->
        value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
    }

/**
 * Trust-on-first-use digest sidecar for catalog entries that do
 * not ship a curated checksum yet. The first successful download records the streamed
 * SHA-256 next to the model; a later download of the same target verifies against it, so a
 * swapped/corrupted file fails even without a vendor-published hash. Vendor digests (when
 * present) always win over the sidecar.
 */
internal fun digestSidecarFor(target: File): File = File(target.absolutePath + ".sha256")

/** Reads a previously pinned TOFU digest; null when absent or malformed. */
internal fun readPinnedDigest(target: File): String? {
    val sidecar = digestSidecarFor(target)
    if (!sidecar.isFile) return null
    return runCatching { normalizeSha256(sidecar.readText()) }.getOrNull()
}

/** Persists the TOFU digest for [target] (best effort; temp+rename avoids torn writes). */
internal fun writePinnedDigest(target: File, digestHex: String): Boolean {
    val normalized = normalizeSha256(digestHex) ?: return false
    val sidecar = digestSidecarFor(target)
    val temp = File(sidecar.absolutePath + ".tmp")
    return runCatching {
        temp.writeText(normalized)
        if (sidecar.exists()) sidecar.delete()
        temp.renameTo(sidecar)
    }.getOrDefault(false)
}

/**
 * Beside an unfinished download (`x.partial`): the address its bytes came from. Written before the
 * first of them, so bytes on disk are never credited to an address they did not come from.
 */
internal fun unfinishedUrlFile(target: File): File = File(target.absolutePath + ".partial.url")

private fun readUnfinishedUrl(target: File): String? {
    val note = unfinishedUrlFile(target)
    return try {
        if (note.isFile) note.readText().trim().ifEmpty { null } else null
    } catch (e: IOException) {
        Log.w(TAG, "the address of the unfinished ${target.name} is unreadable; it starts again", e)
        null
    }
}

/** No note at all when it cannot be written: the unfinished file then starts again ([mayResume]). */
private fun noteUnfinishedUrl(target: File, url: String) {
    val note = unfinishedUrlFile(target)
    note.delete()
    try {
        note.writeText(url)
    } catch (e: IOException) {
        Log.w(TAG, "the address of ${target.name} could not be noted", e)
        note.delete()
    }
}

/**
 * Whether an unfinished file may go on from [url], given the address its bytes came from
 * ([startedFrom]). Only the same address, and only one whose file cannot change: a HuggingFace
 * branch may hold another version by now, and a file made of two versions looks finished.
 *
 * No note of the address: the file was left by an app version that kept none. Its bytes can be of
 * any version (a searched model came from main then, and is asked for at a commit now), so it goes on
 * only when the whole file's checksum is known, which finds a mixed file out.
 */
internal fun mayResume(url: String, startedFrom: String?, checksumKnown: Boolean): Boolean {
    if (url.contains("huggingface.co") && !isImmutableHuggingFaceResolveUrl(url)) return false
    return if (startedFrom == null) checksumKnown else startedFrom == url
}

private fun updateDigestFromFile(file: File, digest: MessageDigest) {
    FileInputStream(file).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
    }
}


/**
 * Downloads a local-LLM model file from a URL into app-private storage.
 *
 * Resume-aware: a leftover `.partial` from a prior interrupted attempt triggers a
 * `Range: bytes=<existing-size>-` request, the server's 206 Partial Content response is
 * appended in place, and progress emits start at the resumed offset. Server-side fall-
 * backs: 200 OK → silently overwrite from 0; 416 → delete + signal restart-needed.
 *
 * Atomic rename to the final filename only on success, after a magic-byte integrity
 * check. Cancel-safe: a cancelled coroutine leaves no partial file (it is deleted on
 * failure paths and never renamed on cancellation before [Progress.Done]).
 *
 * Files land under `${context.filesDir}/local-models/litert/<basename>`.
 */
object ModelInstall {

    /** The folder under the app's files both runtimes install their models into ([localModelsDir]). */
    const val LOCAL_MODELS_DIRNAME = "local-models"

    /**
     * Progress events emitted by [download]. Terminal events are [Done] and [Failed].
     */
    sealed class Progress {
        data class Started(val totalBytes: Long?) : Progress()
        data class Tick(val bytesRead: Long, val totalBytes: Long?) : Progress()
        data class Done(val file: File) : Progress()
        data class Failed(val cause: Throwable) : Progress()
    }

    /**
     * Normalise a HuggingFace URL so that both the viewer (blob) form and the direct
     * download (resolve) form work.
     *
     * HuggingFace "view file" URLs look like:
     *   https://huggingface.co/<user>/<repo>/blob/main/<file>
     * The actual download URL is:
     *   https://huggingface.co/<user>/<repo>/resolve/main/<file>
     *
     * Pasting the viewer URL into the manual-install field would previously succeed
     * HTTP-wise (200 OK) but return an HTML page, not the model binary. This transform
     * converts blob → resolve for any huggingface.co path. Non-HF URLs are returned
     * unchanged.
     */
    fun normalizeHuggingFaceUrl(url: String): String {
        if (!url.contains("huggingface.co")) return url
        // Single regex handles all branches (main, dev, v1, etc.); the earlier literal
        // replace for /blob/main/ was redundant since the regex already covers it.
        return url.replace(Regex("/blob/([^/]+)/")) { m -> "/resolve/${m.groupValues[1]}/" }
    }

    fun isValidDownloadUrl(url: String): Boolean {
        if (url.isBlank()) return false
        return runCatching {
            val parsed = java.net.URI(url)
            parsed.scheme == "https" && parsed.host?.isNotBlank() == true
        }.getOrDefault(false)
    }

    fun runtimeForExtension(extension: String): LocalRuntime? = when (extension.lowercase()) {
        "litertlm" -> LocalRuntime.LiteRT
        "gguf" -> LocalRuntime.LlamaCpp
        else -> null
    }

    fun extractFileNameFromUrl(url: String): String {
        val withoutQuery = url.substringBefore('?')
        return withoutQuery.substringAfterLast('/')
    }

    fun targetFile(baseDir: File, runtime: LocalRuntime, fileName: String): File {
        val sub = when (runtime) {
            LocalRuntime.LiteRT -> "litert"
            LocalRuntime.LlamaCpp -> "llamacpp"
        }
        return File(File(baseDir, sub), fileName)
    }

    fun localModelsDir(context: Context): File =
        File(context.filesDir, LOCAL_MODELS_DIRNAME).apply { mkdirs() }

    /**
     * Deletes the installed model at [path] and what its install left next to it: a partial
     * download with the note of its address, and the digest its first install pinned when its source
     * named none ([digestSidecarFor]). A pin left behind failed every later install of a re-uploaded
     * file of the same name as a checksum mismatch. Best effort: a file that cannot be deleted is left.
     */
    fun deleteModelFiles(path: String) {
        val target = File(path)
        val sidecar = digestSidecarFor(target)
        listOf(target, File("$path.partial"), unfinishedUrlFile(target), sidecar, File(sidecar.absolutePath + ".tmp")).forEach { file ->
            runCatching { file.delete() }
        }
    }

    /**
     * The address the unfinished download of [target] came from, while both the file and its note
     * exist: asking for exactly this one again goes on where it stopped, also when the repo's main
     * branch has moved to another version since.
     */
    fun unfinishedDownloadUrl(target: File): String? =
        if (File(target.absolutePath + ".partial").length() > 0L) readUnfinishedUrl(target) else null

    /**
     * Returns true if the first [count] bytes of [buf] look like an HTML document.
     * Used to abort downloads that succeeded HTTP-wise but returned an error page.
     */
    fun looksLikeHtml(buf: ByteArray, count: Int): Boolean {
        val sample = String(buf, 0, count.coerceAtMost(256), Charsets.UTF_8)
            .trimStart()
            .lowercase()
        return sample.startsWith("<!doctype") ||
               sample.startsWith("<html") ||
               sample.startsWith("<head") ||
               sample.startsWith("<body") ||
               sample.startsWith("<?xml")
    }

    /**
     * Returns true if [firstBytes] looks like a valid file of the type implied by
     * [extension]. Used as a post-download integrity check to refuse files that
     * downloaded successfully but whose contents are wrong (sparse-fill, server
     * misroute, partial corruption, etc.).
     */
    fun isValidMagicForExtension(extension: String, firstBytes: ByteArray): Boolean {
        if (firstBytes.size < 4) return false
        return when (extension.lowercase()) {
            "litertlm", "tflite", "task" -> {
                // LiteRT-LM files start with ASCII "LITERTLM"
                // (0x4c 0x49 0x54 0x45 0x52 0x54 0x4c 0x4d).
                // .tflite / .task files start with TFL3 (0x54 0x46 0x4c 0x33) at offset 4 in the
                // FlatBuffer header (offset 0..3 is the size prefix). The simplest check: first
                // 8 bytes are "LITERTLM" OR bytes 4..7 are "TFL3". Reject all-zero, all-FF,
                // or HTML-like first bytes.
                val isLitertlm = firstBytes.size >= 8 &&
                    firstBytes[0] == 0x4c.toByte() && firstBytes[1] == 0x49.toByte() &&
                    firstBytes[2] == 0x54.toByte() && firstBytes[3] == 0x45.toByte() &&
                    firstBytes[4] == 0x52.toByte() && firstBytes[5] == 0x54.toByte() &&
                    firstBytes[6] == 0x4c.toByte() && firstBytes[7] == 0x4d.toByte()
                val isTflite = firstBytes.size >= 8 &&
                    firstBytes[4] == 0x54.toByte() && firstBytes[5] == 0x46.toByte() &&
                    firstBytes[6] == 0x4c.toByte() && firstBytes[7] == 0x33.toByte()
                isLitertlm || isTflite
            }
            "gguf" -> {
                // GGUF files start with the ASCII magic "GGUF"
                // (0x47 0x47 0x55 0x46). A truncated download or an HTML error page
                // served in its place falls through to this arm without it and was
                // previously accepted as a model.
                firstBytes[0] == 0x47.toByte() && firstBytes[1] == 0x47.toByte() &&
                    firstBytes[2] == 0x55.toByte() && firstBytes[3] == 0x46.toByte()
            }
            else -> {
                // Unknown extension — accept by default but reject obvious zeros / HTML.
                !looksLikeHtml(firstBytes, firstBytes.size) && firstBytes.any { it != 0x00.toByte() }
            }
        }
    }

    /**
     * Download [url] into [target], emitting progress as it goes. Atomic rename to
     * [target] only on success after a magic-byte integrity check.
     *
     * Resume logic is intentionally omitted in v1 (Phase 22A). Always starts fresh —
     * any leftover .partial file is deleted before the request is issued. Resume with
     * proper FileOutputStream(file, append=true) handling comes in 22B.
     *
     * Root cause of the previous sparse-file corruption: the old resume path called
     * File.outputStream() (which is FileOutputStream(file, append=false) — truncates to
     * zero on open) and then seeked the resulting FileChannel to `existing` bytes past
     * EOF. This produced a file of the right total length where bytes 0..existing were
     * all-zero (sparse fill) and the real data started at offset `existing`.
     *
     * HuggingFace blob URLs are automatically normalised to resolve URLs before the
     * request is issued. Callers may also pre-normalise with [normalizeHuggingFaceUrl].
     */
    // Lint's UsableSpace advice (StorageManager#getAllocatableBytes) needs a Context, and this
    // module-level download() deliberately has none (it runs off an OkHttpClient + a target
    // File). usableSpace is the conservative number — it under-reports by ignoring clearable
    // cache — so it can only make the precheck stricter, never let a write overrun the
    // partition; FREE_SPACE_RESERVE_BYTES absorbs the difference.
    @SuppressLint("UsableSpace")
    fun download(
        client: OkHttpClient,
        url: String,
        target: File,
        expectedSha256: String? = null,
    ): Flow<Progress> = flow {
        target.parentFile?.mkdirs()
        val partial = File(target.absolutePath + ".partial")
        // Resume support: if a `.partial` survives from a prior interrupted attempt, ask
        // the server for `Range: bytes=<existing-size>-`. HuggingFace's `/resolve/` URLs
        // serve immutable per-commit files so the partial bytes are guaranteed to match
        // the rest of the response. If the server returns 206 we append; if it returns
        // 200 (Range not honored) we silently overwrite the partial; if 416 (partial >=
        // server's file size, e.g. server file shrank or partial corrupt-trailing) we
        // delete + restart from zero. Without this, leaving the Settings page mid-
        // download cancelled the coroutine and the next tap re-downloaded the entire
        // multi-GB file from scratch.
        val resumeFromCandidate = if (partial.exists() && partial.length() > 0) partial.length() else 0L

        val normalized = normalizeHuggingFaceUrl(url)
        val expectedDigest = normalizeSha256(expectedSha256)
        // When the catalog has no vendor checksum, fall back to
        // the digest pinned on the first successful download (TOFU).
        val pinnedDigest = if (expectedDigest == null) readPinnedDigest(target) else null
        val effectiveExpectedDigest = expectedDigest ?: pinnedDigest
        // Never resume across a mutable ref, nor from another address than the bytes on disk came
        // from: either could splice two file versions into one model (see [mayResume]).
        val startedFrom = readUnfinishedUrl(target)
        val resumeFrom = if (resumeFromCandidate > 0 && !mayResume(normalized, startedFrom, checksumKnown = effectiveExpectedDigest != null)) {
            Log.w(
                TAG,
                "Discarding $resumeFromCandidate-byte partial for $normalized: it came from " +
                    "${startedFrom ?: "an address that was not noted"} (pinned to a commit now: " +
                    "${isImmutableHuggingFaceResolveUrl(normalized)}), so a resume could splice two file versions",
            )
            runCatching { partial.delete() }
            0L
        } else {
            resumeFromCandidate
        }
        // Always hash the stream: catalog verification uses it when a checksum is known,
        // and the first successful uncurated download records it as the TOFU pin.
        val digest: MessageDigest = MessageDigest.getInstance("SHA-256")
        if (expectedSha256 != null && expectedDigest == null) {
            Log.w(TAG, "Ignoring malformed expected SHA-256 '$expectedSha256' (not 64 hex chars)")
        }
        val requestBuilder = Request.Builder().url(normalized)
        if (resumeFrom > 0) {
            requestBuilder.header("Range", "bytes=$resumeFrom-")
        }
        val request = requestBuilder.build()
        // The app's shared client ends any call after 15 minutes, body included: a big model on an
        // ordinary line never got finished. No limit on the whole here; a silent minute still ends it.
        val http = client.newBuilder().callTimeout(0, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

        http.newCall(request).execute().use { response ->
            // 416 Range Not Satisfiable — partial bigger than server file (corruption or
            // server-side replacement). Restart fresh.
            if (response.code == 416 && resumeFrom > 0) {
                Log.w(TAG, "Server returned 416 (Range Not Satisfiable) — partial=$resumeFrom; restarting from 0")
                runCatching { partial.delete() }
                // Fall through to a clean retry by emitting Failed + letting the caller retry.
                emit(Progress.Failed(IllegalStateException(
                    "Existing partial file no longer matches server. Tap Install again to restart."
                )))
                return@flow
            }
            if (!response.isSuccessful) {
                Log.w(TAG, "Download failed: HTTP ${response.code} for $normalized")
                if (resumeFrom > 0 && (response.code == 404 || response.code == 410)) {
                    // Kept, the unfinished file would send every next tap to the same missing version.
                    runCatching { partial.delete() }
                    emit(Progress.Failed(IllegalStateException(
                        "The version this download started from is no longer there. Tap Install again to start over."
                    )))
                    return@flow
                }
                emit(Progress.Failed(IllegalStateException("HTTP ${response.code}")))
                return@flow
            }

            // Reject HTML responses immediately — a 200 OK from HuggingFace viewer pages,
            // Cloudflare error pages, etc. would otherwise land silently as an HTML file.
            val contentType = response.header("Content-Type").orEmpty()
            if (contentType.startsWith("text/html") || contentType.startsWith("application/xhtml")) {
                Log.w(TAG, "Download rejected: HTML content-type '$contentType' for $normalized")
                emit(Progress.Failed(IllegalStateException(
                    "Server returned an HTML page, not a model file. " +
                    "Use a /resolve/ URL — for HuggingFace, /blob/ paths auto-rewrite to /resolve/."
                )))
                return@flow
            }

            // 206 Partial Content means the server honoured our Range header → append to
            // the existing partial. 200 OK means the server ignored the Range header (or
            // we didn't send one) → overwrite the partial from byte 0. Total file size
            // comes from Content-Range when resuming (`bytes 1024-4095/4096`); from
            // Content-Length when fresh.
            val isResume = response.code == 206 && resumeFrom > 0
            val total: Long? = if (isResume) {
                response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
            } else {
                response.header("Content-Length")?.toLongOrNull()
            }
            emit(Progress.Started(total))

            val effectiveResumeFrom = if (isResume) resumeFrom else 0L
            if (effectiveResumeFrom > 0) {
                // Surface the current bytes-on-disk so the UI's first tick shows the
                // right starting percentage instead of jumping from 0% to the resumed
                // figure on the next data chunk.
                emit(Progress.Tick(effectiveResumeFrom, total))
            } else if (resumeFrom > 0) {
                // We sent Range but server returned 200 — clear the partial so we don't
                // double-write its old contents.
                Log.w(TAG, "Server returned 200 (Range not honoured); restarting partial from 0")
                runCatching { partial.delete() }
            }

            // Free-space precheck from the authoritative total
            // (Content-Length / Content-Range) before writing gigabytes into a full
            // partition: a late ENOSPC mid-write is a confusing failure and can leave a
            // truncated partial behind.
            if (total != null && total > 0) {
                val needed = (total - effectiveResumeFrom).coerceAtLeast(0)
                val usable = partial.parentFile?.usableSpace ?: Long.MAX_VALUE
                if (!hasSufficientFreeSpace(usable, needed)) {
                    Log.w(TAG, "Insufficient storage for $normalized: need $needed, usable $usable")
                    emit(Progress.Failed(IllegalStateException(
                        "Not enough free storage for this model: need about " +
                            "${(needed + FREE_SPACE_RESERVE_BYTES) / 1_000_000} MB, only " +
                            "${usable / 1_000_000} MB available. Free some space and try again."
                    )))
                    return@flow
                }
            }
            if (effectiveResumeFrom > 0) {
                // The resumed prefix was written by a previous attempt; feed it into the
                // checksum before appending the rest, or the final digest only covers the tail.
                updateDigestFromFile(partial, digest)
            }

            val body = response.body

            // Skip the HTML magic-byte sniff when resuming — those bytes are already on
            // disk from the prior attempt, and the body now starts mid-file. A false
            // positive would otherwise nuke valid partials.
            var sniffed = isResume
            var bailed = false
            // Noted before the first byte. A file resumed without a note stays without one: part of
            // it came from who knows where, so only a checksum may let it go on again.
            if (!isResume) noteUnfinishedUrl(target, normalized)
            // FileOutputStream(file, append=true) when resuming so we extend rather than
            // truncate. partial.outputStream() truncates implicitly.
            val out = if (isResume) {
                java.io.FileOutputStream(partial, /* append = */ true)
            } else {
                partial.outputStream()
            }
            // Wrap the read loop. SocketException ("Software caused connection abort"),
            // SSL handshake errors, and IOException all happen mid-stream when the OS
            // tears down the socket — user backgrounded the app, WiFi flipped, server
            // closed the connection, etc. Without this catch the throw propagates up
            // through .collect{}, lands on whatever dispatcher the collector runs on
            // (Main, in our case), and crashes the process. The partial bytes already
            // on disk are intact and resumable on the next Install tap because of the
            // Range-resume logic above.
            var totalRead = effectiveResumeFrom
            val ioFailure: Throwable? = try {
                out.use { sink ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            if (!sniffed) {
                                sniffed = true
                                if (looksLikeHtml(buf, n)) {
                                    bailed = true
                                    break
                                }
                            }
                            // He may have left the page while the read was blocked, and a new download
                            // may be writing the same file by now.
                            currentCoroutineContext().ensureActive()
                            digest.update(buf, 0, n)
                            sink.write(buf, 0, n)
                            totalRead += n
                            emit(Progress.Tick(totalRead, total))
                        }
                    }
                }
                null
            } catch (e: java.io.IOException) {
                e
            }
            if (ioFailure != null) {
                Log.w(TAG, "Download read interrupted: ${ioFailure::class.simpleName}: ${ioFailure.message}")
                emit(Progress.Failed(java.io.IOException(
                    "Download interrupted (${ioFailure::class.simpleName}: ${ioFailure.message}). " +
                    "Tap Install again to resume from where it stopped.",
                    ioFailure,
                )))
                return@flow
            }

            if (bailed) {
                runCatching { partial.delete() }
                Log.w(TAG, "Download aborted: HTML magic bytes detected in response body for $normalized")
                emit(Progress.Failed(IllegalStateException(
                    "Server returned an HTML page (magic-byte check failed). Check the URL."
                )))
                return@flow
            }

            // The read loop above treats a clean EOF (n <= 0) as "done", but a server or
            // proxy can close the connection early without ever throwing - the socket just
            // ends. Content-Length (or, resuming, Content-Range's total) is the only way to
            // tell that apart from a real completed download; without this check a short
            // read silently passed the magic-byte check below whenever the truncation
            // landed after the first few bytes, and got registered as a working model.
            if (total != null && totalRead < total) {
                Log.w(TAG, "Download short: got $totalRead of $total bytes for $normalized")
                emit(Progress.Failed(java.io.IOException(
                    "Download incomplete: received $totalRead of $total bytes. " +
                    "Tap Install again to resume from where it stopped."
                )))
                return@flow
            }

            // Post-download magic-byte validation: ensure the file we just wrote is
            // actually a valid model file. Catches sparse-file / partial-write
            // corruption, server misroutes, and other ways the bytes can go wrong.
            val ext = target.name.substringAfterLast('.', "").lowercase()
            val firstBytes = ByteArray(16)
            val bytesRead = partial.inputStream().use { it.read(firstBytes) }
            if (bytesRead > 0 && !isValidMagicForExtension(ext, firstBytes.copyOf(bytesRead))) {
                val hexDump = firstBytes.take(8).joinToString(" ") { "%02x".format(it.toInt() and 0xff) }
                Log.w(TAG, "Magic-byte check failed for .$ext — first bytes: $hexDump ($normalized)")
                runCatching { partial.delete() }
                emit(Progress.Failed(IllegalStateException(
                    "Downloaded file does not have the expected magic bytes for .$ext " +
                    "(starts with: $hexDump). " +
                    "The server may have served the wrong content, or the download was corrupted."
                )))
                return@flow
            }

            // Catalog checksum verification (when the entry ships
            // one): a wrong-but-plausible file (wrong quant, truncated HTTP cache) fails
            // here, and the corrupt bytes are deleted rather than resumable.
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (effectiveExpectedDigest != null && actual != effectiveExpectedDigest) {
                    val source = if (expectedDigest != null) "catalog checksum" else "digest pinned on first install"
                Log.w(TAG, "SHA-256 mismatch for $normalized: expected $effectiveExpectedDigest ($source), got $actual")
                    runCatching { partial.delete() }
                    emit(Progress.Failed(IllegalStateException(
                        "Downloaded file failed its SHA-256 checksum (expected $effectiveExpectedDigest " +
                            "from the $source, got $actual). The partial download was deleted - try installing again."
                    )))
                return@flow
            }

            if (target.exists()) target.delete()
            val renamed = partial.renameTo(target)
            if (!renamed) {
                // renameTo() returns false silently on cross-partition moves or permission errors.
                Log.e(TAG, "Rename failed: ${partial.absolutePath} -> ${target.absolutePath}")
                runCatching { partial.delete() }
                emit(Progress.Failed(IllegalStateException(
                    "Failed to move downloaded file to its final location: ${target.absolutePath}. " +
                    "Check available storage and permissions."
                )))
                return@flow
            }
            if (expectedDigest == null) {
                // First successful install of an uncurated entry: pin what was just verified.
                val pinned = writePinnedDigest(target, actual)
                Log.i(TAG, "TOFU digest ${if (pinned) "pinned" else "could not be pinned"} for ${target.absolutePath}")
            }
            Log.i(TAG, "Download complete: ${target.absolutePath}")
            emit(Progress.Done(target))
        }
    }.onCompletion {
        // The note goes with its file: installed, or dropped as unusable.
        if (!File(target.absolutePath + ".partial").exists()) unfinishedUrlFile(target).delete()
    }.flowOn(Dispatchers.IO)

    /**
     * Copies [input] into [target], emitting the same [Progress] events as [download]. Used
     * to import a model file the user already has on-device (SAF file picker): there is
     * nothing to fetch or resume, just a local stream copy, but sharing [Progress] lets
     * callers register a finished import exactly like a finished download.
     *
     * The magic-byte check runs against [expectedExtension] on the FIRST bytes read, before
     * anything is written to disk — a mis-picked file fails immediately instead of after
     * copying gigabytes for nothing. [expectedExtension] is passed explicitly rather than
     * derived from [target]'s name, since the picker lets the user choose any file regardless
     * of its own claimed name/extension.
     */
    fun copyFromStream(
        input: InputStream,
        target: File,
        totalBytes: Long?,
        expectedExtension: String,
    ): Flow<Progress> = flow {
        target.parentFile?.mkdirs()
        val partial = File(target.absolutePath + ".partial")
        // These bytes replace an unfinished download of the same name: they are not from its address.
        unfinishedUrlFile(target).delete()
        emit(Progress.Started(totalBytes))

        var invalidMagic = false
        val ioFailure: Throwable? = try {
            input.use { source ->
                partial.outputStream().use { sink ->
                    val buf = ByteArray(64 * 1024)
                    // InputStream.read(ByteArray) is only guaranteed to return at least one
                    // byte, not four — a network-backed SAF provider (Google Drive and
                    // similar) can hand back 1-3 bytes on the very first read. Accumulate
                    // across reads into a dedicated 4-byte buffer until either 4 bytes are
                    // in hand or the stream hits EOF, then validate once. Every byte read
                    // during accumulation is still written to sink below, so the copy stays
                    // byte-exact regardless of how the reads happen to chunk.
                    val sniffBuf = ByteArray(4)
                    var sniffLen = 0
                    var sniffed = false
                    var totalRead = 0L
                    while (true) {
                        val n = source.read(buf)
                        if (n <= 0) {
                            // EOF before 4 bytes accumulated (including a 0-byte file, where
                            // sniffLen stays 0): validate whatever was collected.
                            // isValidMagicForExtension rejects anything shorter than 4 bytes.
                            if (!sniffed) {
                                sniffed = true
                                if (!isValidMagicForExtension(expectedExtension, sniffBuf.copyOf(sniffLen))) {
                                    invalidMagic = true
                                }
                            }
                            break
                        }
                        sink.write(buf, 0, n)
                        totalRead += n
                        emit(Progress.Tick(totalRead, totalBytes))
                        if (!sniffed) {
                            val need = (4 - sniffLen).coerceAtMost(n)
                            System.arraycopy(buf, 0, sniffBuf, sniffLen, need)
                            sniffLen += need
                            if (sniffLen >= 4) {
                                sniffed = true
                                if (!isValidMagicForExtension(expectedExtension, sniffBuf)) {
                                    invalidMagic = true
                                    break
                                }
                            }
                        }
                    }
                }
            }
            null
        } catch (e: java.io.IOException) {
            e
        }

        if (invalidMagic) {
            Log.w(TAG, "Import rejected: first bytes are not a valid .$expectedExtension file")
            runCatching { partial.delete() }
            emit(Progress.Failed(IllegalArgumentException(
                "Selected file does not look like a valid .$expectedExtension model " +
                "(unexpected magic bytes)."
            )))
            return@flow
        }
        if (ioFailure != null) {
            Log.w(TAG, "Import read interrupted: ${ioFailure::class.simpleName}: ${ioFailure.message}")
            runCatching { partial.delete() }
            emit(Progress.Failed(java.io.IOException(
                "Import interrupted (${ioFailure::class.simpleName}: ${ioFailure.message}).",
                ioFailure,
            )))
            return@flow
        }

        if (target.exists()) target.delete()
        val renamed = partial.renameTo(target)
        if (!renamed) {
            Log.e(TAG, "Rename failed: ${partial.absolutePath} -> ${target.absolutePath}")
            runCatching { partial.delete() }
            emit(Progress.Failed(IllegalStateException(
                "Failed to move the imported file to its final location: ${target.absolutePath}."
            )))
            return@flow
        }
        Log.i(TAG, "Import complete: ${target.absolutePath}")
        emit(Progress.Done(target))
    }.flowOn(Dispatchers.IO)
}
