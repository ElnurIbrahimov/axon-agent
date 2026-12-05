package me.rerere.rikkahub.data.documents

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import java.io.File
import java.io.IOException

/** What the document engine makes; the extension and MIME type come from here, never the model. */
enum class DocFormat(val extension: String, val mime: String) {
    PDF("pdf", "application/pdf"),
    DOCX("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    PPTX("pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"),
    XLSX("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
    PNG("png", "image/png"),
}

/** A file the engine saved: where it is, how to open it, what it is. */
data class SavedDocument(val path: String, val uri: String, val mime: String, val bytes: Long)

/**
 * Where made documents go and what they are called. Kotlin, not the page, picks the path:
 * `Documents/Axon/<sanitized name>.<extension fixed by format>`, never overwriting (" (2)" is
 * added instead), written through MediaStore on Android 10+ so the Files app sees it at once.
 */
object DocOutput {
    /** The longest file name, " (NN)" and extension included. */
    const val MAX_NAME_CHARS = 80
    const val RELATIVE_DIR = "Documents/Axon"
    const val PICTURES_DIR = "Pictures/Axon"

    /** Room kept for " (99)" so a numbered name still fits [MAX_NAME_CHARS]. */
    private const val COUNTER_ROOM = 5

    /** The folder on shared storage (`/storage/emulated/0/Documents/Axon`). */
    fun outputDir(): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "Axon")

    /**
     * [raw] as a safe base name for [format]: path parts joined by spaces (dot-only parts dropped), control and
     * format characters (bidi overrides included) and characters other file systems refuse
     * removed, leading dots dropped, the format's own extension dropped, at most
     * [MAX_NAME_CHARS] with room for the extension and a counter. Empty becomes a default.
     */
    fun sanitizeBaseName(raw: String?, format: DocFormat): String {
        // "../../x" keeps its words, never its traversal: dot-only path parts are dropped.
        var name = raw.orEmpty().split('/', '\\').map { it.trim() }
            .filter { part -> part.isNotEmpty() && !part.all { it == '.' } }
            .joinToString(" ")
        val cleaned = StringBuilder()
        for (ch in name) {
            cleaned.append(
                when {
                    ch == '/' || ch == '\\' -> ' '
                    ch.isISOControl() -> ' '
                    Character.getType(ch) == Character.FORMAT.toInt() -> ' '
                    ch in RESERVED -> ' '
                    else -> ch
                },
            )
        }
        name = cleaned.toString().replace(WHITESPACE, " ").trim()
        if (name.lowercase().endsWith(".${format.extension}")) name = name.dropLast(format.extension.length + 1)
        name = name.trim().trimStart('.').trimEnd('.', ' ').trim()
        val maxBase = MAX_NAME_CHARS - format.extension.length - 1 - COUNTER_ROOM
        if (name.length > maxBase) name = name.take(maxBase).trimEnd('.', ' ')
        return name.ifEmpty { defaultName(format) }
    }

    /**
     * The size of [saved] as the storage now reports it, read back after the write: the MediaStore
     * row opened through the resolver (its descriptor's size), or the file itself. Null when it
     * cannot be read (gone, refused).
     */
    fun readBackSize(context: Context, saved: SavedDocument): Long? {
        val uri = saved.uri.toUri()
        return try {
            if (uri.scheme == "content") {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }?.takeIf { it >= 0 }
            } else {
                File(uri.path ?: saved.path).takeIf { it.isFile }?.length()
            }
        } catch (e: java.io.IOException) {
            android.util.Log.w("DocOutput", "the saved file could not be read back", e)
            null
        } catch (e: SecurityException) {
            android.util.Log.w("DocOutput", "reading the saved file back was refused", e)
            null
        }
    }

    /** "Report.pdf", else "Report (2).pdf", "Report (3).pdf" … for the first name [exists] says is free. */
    fun uniqueName(base: String, format: DocFormat, exists: (String) -> Boolean): String {
        val first = "$base.${format.extension}"
        if (!exists(first)) return first
        for (n in 2..999) {
            val candidate = "$base ($n).${format.extension}"
            if (!exists(candidate)) return candidate
        }
        return "$base (${System.currentTimeMillis()}).${format.extension}"
    }

    /**
     * Writes [bytes] as a new file named after [rawName] in [relativeDir] (Documents/Axon unless a
     * chart picture goes to Pictures/Axon). Never replaces a file.
     */
    fun save(context: Context, rawName: String?, format: DocFormat, bytes: ByteArray, relativeDir: String = RELATIVE_DIR): SavedDocument {
        require(relativeDir == RELATIVE_DIR || relativeDir == PICTURES_DIR) { "not an Axon folder: $relativeDir" }
        val dir = File(Environment.getExternalStorageDirectory(), relativeDir)
        val base = sanitizeBaseName(rawName, format)
        val name = uniqueName(base, format) { File(dir, it).exists() }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveThroughMediaStore(context, dir, relativeDir, name, format, bytes)
        } else {
            saveToDirectory(dir, name, format, bytes)
        }
    }

    /**
     * Before Android 10 (and in tests): a new file in [dir]. `createNewFile` is the no-overwrite
     * guarantee: if another write took the name in between, the next number is used.
     */
    fun saveToDirectory(dir: File, name: String, format: DocFormat, bytes: ByteArray): SavedDocument {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create ${dir.path}")
        var target = File(dir, name)
        if (!target.createNewFile()) {
            val base = name.removeSuffix(".${format.extension}")
            target = File(dir, uniqueName(base, format) { File(dir, it).exists() })
            if (!target.createNewFile()) throw IOException("${target.name} already exists")
        }
        target.writeBytes(bytes)
        return SavedDocument(target.path, Uri.fromFile(target).toString(), format.mime, target.length())
    }

    /** Android 10+ only ([save] picks it there): RELATIVE_PATH, IS_PENDING and VOLUME_EXTERNAL_PRIMARY are API 29. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveThroughMediaStore(context: Context, dir: File, relativeDir: String, name: String, format: DocFormat, bytes: ByteArray): SavedDocument {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, format.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$relativeDir/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        // Pictures go in the image collection; documents of any type in the files collection.
        val collection = if (format == DocFormat.PNG && relativeDir == PICTURES_DIR) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore refused $name")
        try {
            val out = resolver.openOutputStream(uri, "w") ?: throw IOException("cannot open $uri")
            out.use { it.write(bytes) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        // MediaStore renames on a clash it knows of ("Report (1).pdf"): report the name it kept.
        val kept = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: name
        return SavedDocument(File(dir, kept).path, uri.toString(), format.mime, bytes.size.toLong())
    }

    private fun defaultName(format: DocFormat) = when (format) {
        DocFormat.PDF, DocFormat.DOCX -> "Document"
        DocFormat.PPTX -> "Slides"
        DocFormat.XLSX -> "Spreadsheet"
        DocFormat.PNG -> "Chart"
    }

    private val RESERVED = setOf(':', '*', '?', '"', '<', '>', '|')
    private val WHITESPACE = Regex("\\s+")
}
