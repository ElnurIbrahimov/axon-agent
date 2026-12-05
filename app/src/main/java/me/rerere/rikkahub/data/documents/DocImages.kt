package me.rerere.rikkahub.data.documents

import android.os.Environment
import me.rerere.rikkahub.data.ai.tools.local.PathSafetyGuard
import java.io.File
import java.io.IOException

/**
 * Which pictures may go into a made document: only this chat's own files (what he attached or
 * Axon made in it) and `Documents/Axon` or `Pictures/Axon`, through [PathSafetyGuard]. A
 * document is a file he shares, so it must not become a way to lift any picture on the phone
 * (his DCIM, another app's files) into an attachment.
 */
object DocImages {
    const val MAX_IMAGE_BYTES = 8L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 16L * 1024 * 1024
    const val MAX_IMAGES = 24

    private val MIMES = mapOf(
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "webp" to "image/webp",
    )

    sealed interface Resolution {
        /** [bytes] were read when the path was checked (Z1-B minor): a link swapped after it reads nothing new. */
        class Allowed(val file: File, val mime: String, val bytes: ByteArray) : Resolution
        data class Refused(val reason: String) : Resolution
    }

    /** The shared folders pictures may come from (canonical). */
    fun sharedRoots(): List<String> {
        val base = Environment.getExternalStorageDirectory()
        return listOf(File(base, "Documents/Axon"), File(base, "Pictures/Axon")).map { canonical(it.path) }
    }

    /**
     * [raw] (a path or `file://` URL as the model wrote it) if it is one of [chatFiles] or under
     * one of [roots], passes [PathSafetyGuard], exists and is a picture within the size cap.
     */
    fun resolve(raw: String, chatFiles: Set<String>, roots: List<String>): Resolution {
        val path = raw.trim().removePrefix("file://")
        if (path.isEmpty() || !File(path).isAbsolute) return Resolution.Refused("only a full path on the phone can be used")
        PathSafetyGuard.check(path)?.let { return Resolution.Refused(it.detail) }
        val canonicalPath = try {
            canonical(path)
        } catch (_: IOException) {
            return Resolution.Refused("the path could not be resolved")
        }
        val inChat = canonicalPath in chatFiles
        val inRoot = roots.any { root -> canonicalPath.startsWith("$root/") }
        if (!inChat && !inRoot) {
            return Resolution.Refused("pictures come only from this chat's files, Documents/Axon or Pictures/Axon")
        }
        val mime = MIMES[canonicalPath.substringAfterLast('.', "").lowercase()]
            ?: return Resolution.Refused("only PNG, JPEG, GIF and WebP pictures can be used")
        val file = File(canonicalPath)
        if (!file.isFile) return Resolution.Refused("no such file")
        if (file.length() > MAX_IMAGE_BYTES) return Resolution.Refused("larger than ${MAX_IMAGE_BYTES / 1024 / 1024} MB")
        val bytes = try {
            file.readBytes()
        } catch (e: IOException) {
            android.util.Log.w("DocImages", "picture unreadable", e)
            return Resolution.Refused("the picture could not be read")
        }
        if (bytes.size > MAX_IMAGE_BYTES) return Resolution.Refused("larger than ${MAX_IMAGE_BYTES / 1024 / 1024} MB")
        return Resolution.Allowed(file, mime, bytes)
    }

    /** The canonical form of each file this chat holds (attachments and made pictures). */
    fun chatFileSet(urls: Collection<String>): Set<String> = urls.mapNotNullTo(HashSet()) { url ->
        if (!url.startsWith("file://") && !File(url).isAbsolute) return@mapNotNullTo null
        try {
            canonical(url.removePrefix("file://"))
        } catch (_: IOException) {
            null
        }
    }

    private fun canonical(path: String): String = PathSafetyGuard.canonicalize(path)
}
