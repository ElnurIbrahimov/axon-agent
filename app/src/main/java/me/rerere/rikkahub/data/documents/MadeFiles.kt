package me.rerere.rikkahub.data.documents

import android.webkit.MimeTypeMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.DOCUMENT_MAKER_TOOLS
import me.rerere.rikkahub.data.ai.tools.local.PathSafetyGuard
import java.io.File
import java.io.IOException

/** A file a tool made that the chat offers with Open, Share and Save. */
data class MadeFile(val path: String, val mime: String) {
    val name: String get() = path.substringAfterLast('/')
}

/** Writers whose files get a chip only when they land in Documents/Axon. */
private val AXON_FOLDER_WRITERS = mapOf("write_text_file" to "path", "zip_files" to "destination")
/** The shared Documents/Axon only, in each spelling the tools write (not a nested Documents/Axon). */
private val AXON_DOCUMENTS = Regex("^(/sdcard|/storage/emulated/0|/storage/self/primary)/Documents/Axon/[^/]+$")
private val lenient = Json { ignoreUnknownKeys = true; isLenient = true }

/**
 * The files made in [parts]: every successful make_document / make_slides / make_spreadsheet
 * result, a render_chart saved with save_png, and write_text_file / zip_files results saved in
 * Documents/Axon. In order, no repeats.
 */
fun madeFilesOf(parts: List<UIMessagePart>): List<MadeFile> = parts.filterIsInstance<UIMessagePart.Tool>()
    .filter { it.isExecuted }
    .mapNotNull { tool ->
        val result = tool.output.filterIsInstance<UIMessagePart.Text>().firstOrNull()?.text?.let(::parseObject)
            ?: return@mapNotNull null
        if (result["error"] != null) return@mapNotNull null
        when (tool.toolName) {
            in DOCUMENT_MAKER_TOOLS -> {
                val path = result.string("path") ?: return@mapNotNull null
                MadeFile(path, result.string("mime") ?: mimeOfName(path))
            }
            me.rerere.rikkahub.data.ai.tools.local.RENDER_CHART_TOOL -> {
                // A chart saved with save_png.
                val saved = result["saved"] as? JsonObject ?: return@mapNotNull null
                MadeFile(saved.string("path") ?: return@mapNotNull null, saved.string("mime") ?: "image/png")
            }
            in AXON_FOLDER_WRITERS -> {
                val key = AXON_FOLDER_WRITERS.getValue(tool.toolName)
                val path = result.string(key) ?: (tool.inputAsJson() as? JsonObject)?.string(key) ?: return@mapNotNull null
                if (!AXON_DOCUMENTS.containsMatchIn(path.replace('\\', '/'))) return@mapNotNull null
                MadeFile(path, mimeOfName(path))
            }
            else -> null
        }
    }
    .distinctBy { it.path }

/**
 * [path] (a path a tool result names) as a file to open, share, save or send, only when it really
 * is in the shared Documents/Axon or Pictures/Axon (canonical, PathSafetyGuard first) and exists.
 * The tool result is not trusted to name only those folders.
 */
fun madeFileOnDisk(path: String, roots: List<String> = axonRoots()): File? {
    if (path.isBlank() || !File(path).isAbsolute) return null
    if (PathSafetyGuard.check(path) != null) return null
    val canonical = try {
        PathSafetyGuard.canonicalize(path)
    } catch (_: IOException) {
        return null
    }
    if (roots.none { canonical.startsWith("$it/") }) return null
    return File(path).takeIf { it.isFile }
}

/** The canonical shared Documents/Axon and Pictures/Axon. */
fun axonRoots(): List<String> {
    val base = android.os.Environment.getExternalStorageDirectory()
    return listOf(DocOutput.RELATIVE_DIR, DocOutput.PICTURES_DIR).map { PathSafetyGuard.canonicalize(File(base, it).path) }
}

/** The real MIME type of a file name: the document formats first, then Android's table. */
fun mimeOfName(name: String): String {
    val extension = name.substringAfterLast('.', "").lowercase()
    DocFormat.entries.firstOrNull { it.extension == extension }?.let { return it.mime }
    return when (extension) {
        "md", "markdown" -> "text/markdown"
        "csv" -> "text/csv"
        "txt" -> "text/plain"
        "html", "htm" -> "text/html"
        "json" -> "application/json"
        "zip" -> "application/zip"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> try {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        } catch (_: RuntimeException) {
            null
        } ?: "application/octet-stream"
    }
}

/**
 * The folders share(path) may hand to another app: Documents/Axon, the chat files (attachments
 * and made pictures, filesDir/upload) and a workspace's own files/ folder. Never the app's
 * databases, settings or credential stores, never anywhere else on shared storage.
 */
object ShareablePaths {
    sealed interface Resolution {
        data class Allowed(val file: File, val mime: String) : Resolution
        data class Refused(val reason: String) : Resolution
    }

    fun roots(filesDir: File, documentsAxon: File = DocOutput.outputDir()): Roots = Roots(
        documents = canonical(documentsAxon.path),
        upload = canonical(File(filesDir, me.rerere.rikkahub.data.files.FileFolders.UPLOAD).path),
        workspaces = canonical(File(filesDir, me.rerere.rikkahub.data.files.FileFolders.WORKSPACES).path),
    )

    data class Roots(val documents: String, val upload: String, val workspaces: String)

    fun resolve(raw: String, roots: Roots): Resolution {
        val path = raw.trim().removePrefix("file://")
        if (path.isEmpty() || !File(path).isAbsolute) return Resolution.Refused("give the file's full path on the phone")
        PathSafetyGuard.check(path)?.let { return Resolution.Refused(it.detail) }
        val c = try {
            canonical(path)
        } catch (_: IOException) {
            return Resolution.Refused("the path could not be resolved")
        }
        val inWorkspaceFiles = c.startsWith("${roots.workspaces}/") &&
            c.removePrefix("${roots.workspaces}/").split('/').let { it.size >= 3 && it[1] == "files" }
        val allowed = c.startsWith("${roots.documents}/") || c.startsWith("${roots.upload}/") || inWorkspaceFiles
        if (!allowed) return Resolution.Refused("only files in Documents/Axon, this app's chat files or a workspace's files folder can be shared")
        // Z1-B minor: the file checked, by its canonical path, not the name as written (a link there can be swapped).
        val file = File(c)
        if (!file.isFile) return Resolution.Refused("no such file")
        return Resolution.Allowed(file, mimeOfName(file.name))
    }

    private fun canonical(path: String) = PathSafetyGuard.canonicalize(path)
}

/**
 * The documents a make_* call saved in this turn's [messages], for the bot to send back as files:
 * only to his own private chat with the bot ([chatId] == [ownerChatId]), never anywhere else.
 */
fun telegramMadeFiles(messages: List<me.rerere.ai.ui.UIMessage>, chatId: Long, ownerChatId: Long?): List<MadeFile> {
    if (ownerChatId == null || chatId != ownerChatId) return emptyList()
    val makerParts = messages.flatMap { it.parts }
        .filter { it is UIMessagePart.Tool && it.toolName in DOCUMENT_MAKER_TOOLS }
    return madeFilesOf(makerParts)
}

private fun parseObject(text: String): JsonObject? = try {
    lenient.parseToJsonElement(text) as? JsonObject
} catch (_: kotlinx.serialization.SerializationException) {
    null
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
