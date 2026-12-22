package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffect
import android.content.Context
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private fun arcErr(code: String, vararg extra: Pair<String, String>) =
    listOf(UIMessagePart.Text(buildJsonObject {
        put("error", code)
        extra.forEach { put(it.first, it.second) }
    }.toString()))

// ---------- extraction ceilings (zip-bomb defence) ----------

/** Abort an unzip once total extracted size crosses this. 2 GiB. */
private const val UNZIP_MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024

/** Abort an unzip once entry count crosses this. */
private const val UNZIP_MAX_ENTRIES = 100_000

/** Skip any single entry whose declared (central-directory) size exceeds this. 1 GiB. */
private const val UNZIP_MAX_ENTRY_BYTES = 1L * 1024 * 1024 * 1024

// ---------- path-safety guard ----------

/**
 * Guard a single archive path argument the same way the file-manager tools do: content://
 * URIs go through [ContentUriSafetyGuard] (structural; SAF grant is the real gate, and an address
 * of the app's own passes the rules of the path behind it, [write] included), every
 * other path is `~`-expanded then run through [PathSafetyGuard] on its file:// -stripped
 * form. Returns null when safe, otherwise an [arcErr] envelope to return verbatim.
 */
private fun guardArchivePath(raw: String, tree: Boolean = false, write: Boolean = false): List<UIMessagePart>? {
    if (isContent(raw)) {
        (ContentUriSafetyGuard.check(raw)
            ?: ContentUriSafetyGuard.checkOwnProvider(raw, ContentUriSafetyGuard.OWN_FILE_PROVIDER_AUTHORITY, write))
            ?.let { return arcErr(it.code, "detail" to it.detail) }
        return null
    }
    val expanded = AgentWorkspace.expand(raw).removePrefix("file://")
    // A zip source is read whole: check every entry under it, not just the folder name.
    // A destination is written to: it may not be a path that loads into later prompts.
    (if (write) PathSafetyGuard.checkWrite(expanded) else if (tree) PathSafetyGuard.checkTree(expanded) else PathSafetyGuard.check(expanded))
        ?.let { return arcErr(it.code, "detail" to it.detail) }
    return null
}

// ---------- URI abstraction (file:// or content://) ----------

/** True for an LLM-supplied path that points to a content:// URI. */
private fun isContent(raw: String) = raw.startsWith("content://")

/** Open an input stream for either a file:// path or a content:// URI. */
private fun openIn(context: Context, raw: String): InputStream? = if (isContent(raw)) {
    runCatching { ContentUriResolver.openInput(context, raw) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
} else {
    val f = File(raw.removePrefix("file://"))
    if (f.exists() && f.isFile) runCatching { f.inputStream() }.getOrNull() else null
}

/** Open an output stream for either a file:// path or a content:// URI. */
private fun openOut(context: Context, raw: String): OutputStream? = if (isContent(raw)) {
    runCatching { ContentUriResolver.openOutput(context, raw) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
} else {
    val f = File(raw.removePrefix("file://"))
    runCatching { f.parentFile?.mkdirs(); f.outputStream() }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
}

/** Counts the bytes that actually reach [out], i.e. the archive's own size. */
private class CountingOutputStream(out: OutputStream) : java.io.FilterOutputStream(out) {
    var count = 0L
        private set

    override fun write(b: Int) {
        out.write(b)
        count++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        count += len
    }
}

/** A single concrete file to be added to an archive: its entry name + a stream opener. */
private data class ArchiveSource(val entryName: String, val open: () -> InputStream?)

/** Recursively collect file sources from a file:// path (file or directory). */
private fun collectFileSources(raw: String, baseDir: String?): List<ArchiveSource> {
    val root = File(raw.removePrefix("file://"))
    if (!root.exists()) return emptyList()
    val base = baseDir?.removePrefix("file://")?.let { File(it) }
    fun nameOf(f: File): String = when {
        base != null -> f.relativeToOrNull(base)?.path ?: f.name
        root.isDirectory -> "${root.name}/${f.relativeTo(root).path}"
        else -> f.name
    }
    return if (root.isFile) {
        listOf(ArchiveSource(nameOf(root)) { runCatching { root.inputStream() }.getOrNull() })
    } else {
        root.walkTopDown().filter { it.isFile }.map { f ->
            ArchiveSource(nameOf(f)) { runCatching { f.inputStream() }.getOrNull() }
        }.toList()
    }
}

/** Recursively collect file sources from a content:// tree (or single file). */
private fun collectContentSources(context: Context, raw: String): List<ArchiveSource> {
    val doc = ContentUriResolver.resolve(context, raw) ?: return emptyList()
    val out = mutableListOf<ArchiveSource>()
    fun walk(d: DocumentFile, prefix: String) {
        if (d.isFile) {
            val name = if (prefix.isEmpty()) (d.name ?: "file") else "$prefix/${d.name}"
            val uri = d.uri.toString()
            out.add(ArchiveSource(name) {
                runCatching { ContentUriResolver.openInput(context, uri) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            })
        } else if (d.isDirectory) {
            val childPrefix = if (prefix.isEmpty()) (d.name ?: "") else "$prefix/${d.name}"
            d.listFiles().forEach { walk(it, childPrefix) }
        }
    }
    walk(doc, "")
    return out
}

// ---------- zip_files ----------

fun zipFilesTool(context: Context): Tool = Tool(
    name = "zip_files",
    description = """
        Create a .zip archive from a list of files and/or directories. sources and
        destination accept file:// and content:// (USB / SD / Downloads / cloud via SAF
        grant) URIs. compression_level 0-9 (default 6). An existing destination is replaced
        only with overwrite=true, and the old one goes to the agent trash for 7 days. Returns
        {success, bytes_written, entry_count}.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("sources", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("destination", buildJsonObject { put("type", "string") })
                put("overwrite", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Replace an existing destination (the old one goes to the agent trash for 7 days). Default false.")
                })
                put("base_dir", buildJsonObject { put("type", "string") })
                put("compression_level", buildJsonObject {
                    put("type", "integer"); put("minimum", 0); put("maximum", 9)
                })
            },
            required = listOf("sources", "destination"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        // `~`-expand every path arg up-front so the guard and the collectors see the same
        // concrete path the streams will open.
        val sources = obj["sources"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?.map { AgentWorkspace.expand(it) }
            ?: emptyList()
        if (sources.isEmpty()) return@Tool arcErr("sources is required")
        val destination = (obj["destination"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool arcErr("destination is required")).let { AgentWorkspace.expand(it) }
        val baseDir = obj["base_dir"]?.jsonPrimitive?.contentOrNull?.let { AgentWorkspace.expand(it) }
        val level = (obj["compression_level"]?.jsonPrimitive?.intOrNull ?: 6).coerceIn(0, 9)

        // Path-safety: every source and the destination must clear the guard before any
        // stream is opened (file:// → PathSafetyGuard, content:// → ContentUriSafetyGuard).
        for (src in sources) guardArchivePath(src, tree = true)?.let { return@Tool it }
        guardArchivePath(destination, write = true)?.let { return@Tool it }

        val archiveSources = mutableListOf<ArchiveSource>()
        for (src in sources) {
            val collected = if (isContent(src)) {
                collectContentSources(context, src)
            } else {
                collectFileSources(src, baseDir)
            }
            if (collected.isEmpty()) return@Tool arcErr("source_unreadable", "path" to src)
            archiveSources.addAll(collected)
        }

        // An existing destination is replaced only with overwrite=true, and its old bytes go to
        // the agent trash first (a content:// one is truncated in place).
        val overwriteDestination = obj["overwrite"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
        val replaceCheck = try {
            if (isContent(destination)) {
                streamReplaceCheck(contentDocName(destination), overwriteDestination, { ContentUriResolver.providerSaysEmpty(context, destination) }, { ContentUriSafetyGuard.checkOwnDeleteFloor(destination) }) { ContentUriResolver.openInput(context, destination) }
            } else {
                localReplaceCheck(File(destination.removePrefix("file://")), overwriteDestination)
            }
        } catch (_: SecurityException) {
            return@Tool arcErr("destination_unwritable")
        }
        val replacedToTrash = when (replaceCheck) {
            is ReplaceCheck.Refuse -> return@Tool arcErr(replaceCheck.code, "detail" to replaceCheck.detail)
            is ReplaceCheck.Go -> replaceCheck.keptAt
        }
        val out = openOut(context, destination)
            ?: return@Tool arcErr("destination_unwritable")
        // What reaches the destination is the compressed archive, so that is what the stored size
        // is checked against. Comparing it with the uncompressed source bytes (as before) never
        // matched, and every successful zip reported success=false.
        val archiveOut = CountingOutputStream(out)
        var sourceBytes = 0L
        var entryCount = 0
        return@Tool try {
            ZipOutputStream(archiveOut).use { zos ->
                zos.setLevel(level)
                // Zip64 by default so the 65535-entry zip32 ceiling lifts to ~4 billion.
                runCatching { zos.setMethod(ZipOutputStream.DEFLATED) }
                val seen = HashSet<String>()
                for (s in archiveSources) {
                    var name = s.entryName.replace('\\', '/').trimStart('/')
                    if (name.isEmpty()) name = "entry_$entryCount"
                    // De-dupe collisions so the archive stays valid.
                    var unique = name
                    var n = 1
                    while (!seen.add(unique)) {
                        unique = "$name.$n"; n++
                    }
                    val ins = s.open() ?: return@Tool arcErr("source_unreadable", "path" to name)
                    zos.putNextEntry(ZipEntry(unique))
                    ins.use { input2 ->
                        val buf = ByteArray(8192)
                        var read: Int
                        while (input2.read(buf).also { read = it } >= 0) {
                            zos.write(buf, 0, read)
                            sourceBytes += read
                        }
                    }
                    zos.closeEntry()
                    entryCount++
                }
            }
            // The archive is a FILE (or a content URI) that can be measured after the stream
            // closes. `bytes_written` is our own count of the archive bytes sent to it; the stored
            // size is the residue that can disagree with it.
            val bytesWritten = archiveOut.count
            val storedBytes = runCatching {
                if (isContent(destination)) {
                    context.contentResolver
                        .openAssetFileDescriptor(destination.toUri(), "r")
                        ?.use { it.length }
                } else {
                    val f = java.io.File(destination)
                    if (f.isFile) f.length() else null
                }
            }.getOrNull()
            listOf(UIMessagePart.Text(buildJsonObject {
                put("bytes_written", bytesWritten)
                put("source_bytes", sourceBytes)
                put("entry_count", entryCount)
                if (storedBytes != null && storedBytes >= 0) put("stored_bytes", storedBytes)
                replacedToTrash?.let { put("replaced_to_trash", it.path) }
            }.withEffect(
                // The residue must agree with our own counter; an unmeasurable destination
                // (length unavailable) has no readback, so it dispatches.
                me.rerere.rikkahub.data.ai.tools.readbackEffect(
                    storedBytes?.takeIf { it >= 0 },
                    bytesWritten,
                ),
            ).toString()))
        } catch (e: Throwable) {
            arcErr("zip_failed", "detail" to (e.message ?: e::class.simpleName ?: "unknown"))
        }
    },
)

// ---------- unzip_file ----------

/**
 * Path-traversal check for a zip entry name against a canonical destination root. Shared
 * with the unit test. Returns true when the entry would escape the destination.
 */
internal fun isUnsafeZipEntry(entryName: String): Boolean {
    val normalized = entryName.replace('\\', '/')
    return normalized.startsWith("/") ||
        normalized == ".." ||
        normalized.startsWith("../") ||
        normalized.contains("/../") ||
        normalized.endsWith("/..") ||
        normalized.matches(Regex("^[A-Za-z]:.*"))
}

// ---------- entry-name charset detection (#66: Chinese Windows zips mojibake) ----------

/** What zip tools on Chinese Windows write raw entry-name bytes as, without setting the
 *  UTF-8 general-purpose flag (bit 11). See [detectZipStreamEntryNameCharset]. */
private val GBK_CHARSET: Charset = Charset.forName("GBK")

/**
 * True when [name] shows the JDK zip coder's "substituted" failure mode for a malformed
 * (non-UTF-8) entry name: U+FFFD in place of the undecodable bytes, rather than throwing. See
 * [detectZipStreamEntryNameCharset] / [detectZipFileEntryNameCharset] for the other failure
 * modes those callers catch instead.
 */
internal fun isMalformedZipEntryName(name: String): Boolean = name.contains('\uFFFD')

/**
 * Decide which charset to decode a zip's entry names with, for the streaming
 * ([ZipInputStream]) read path used by [unzipFileTool] and [listZipContentsTool]'s content://
 * branch. Reads names with UTF-8 first -- correct both for ordinary UTF-8 archives and for
 * any entry with the UTF-8 general-purpose flag set, which the JDK zip coder honours per
 * entry regardless of the charset argument here. If a name comes back malformed, retries with
 * GBK: zip tools on Chinese Windows write raw GBK bytes without setting that flag. GBK is not
 * used unconditionally, because Info-ZIP on Linux commonly writes real UTF-8 names *without*
 * setting the flag either, and those would become mojibake if decoded as GBK instead.
 *
 * "Malformed" is checked three ways, because the JDK zip coder's behavior for an invalid name
 * has varied across versions and code paths: it may substitute U+FFFD (see
 * [isMalformedZipEntryName]), throw [IllegalArgumentException], or -- confirmed empirically by
 * the GBK fixture test on the JDK this project builds with -- throw [java.util.zip.ZipException]
 * ("invalid LOC header (bad entry name)"). A [java.util.zip.ZipException] here is not
 * necessarily a charset problem (it also covers genuine corruption), but that is harmless:
 * mis-guessing GBK for a truly corrupt archive just means the real pass below hits the same
 * exception again and reports `invalid_zip` exactly as it did before this change.
 *
 * [openStream] must return a fresh, unconsumed stream on every call: this reads every entry
 * name once (skipping each entry's data via [ZipInputStream.closeEntry]) and never attempts
 * to reset or reuse the stream afterwards.
 */
private fun detectZipStreamEntryNameCharset(openStream: () -> InputStream?): Charset {
    val ins = openStream() ?: return Charsets.UTF_8
    val malformed = try {
        ZipInputStream(BufferedInputStream(ins), Charsets.UTF_8).use { zis ->
            var entry: ZipEntry? = zis.nextEntry
            var bad = false
            while (entry != null) {
                if (isMalformedZipEntryName(entry.name)) bad = true
                zis.closeEntry()
                entry = zis.nextEntry
            }
            bad
        }
    } catch (e: IllegalArgumentException) {
        true
    } catch (e: java.util.zip.ZipException) {
        true
    }
    return if (malformed) GBK_CHARSET else Charsets.UTF_8
}

/** Same decision as [detectZipStreamEntryNameCharset], for the central-directory
 *  ([java.util.zip.ZipFile]) read path used by [listZipContentsTool]'s file:// branch. */
private fun detectZipFileEntryNameCharset(file: File): Charset {
    val malformed = try {
        java.util.zip.ZipFile(file, Charsets.UTF_8).use { zf ->
            zf.entries().asSequence().any { isMalformedZipEntryName(it.name) }
        }
    } catch (e: IllegalArgumentException) {
        true
    } catch (e: java.util.zip.ZipException) {
        true
    }
    return if (malformed) GBK_CHARSET else Charsets.UTF_8
}

fun unzipFileTool(context: Context): Tool = Tool(
    name = "unzip_file",
    description = """
        Extract a .zip archive into a directory. source and destination_dir accept file://
        and content:// URIs. Path-traversal entries (../) are rejected. overwrite defaults
        false. Returns {success, entries_extracted, bytes_written}.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("source", buildJsonObject { put("type", "string") })
                put("destination_dir", buildJsonObject { put("type", "string") })
                put("overwrite", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("source", "destination_dir"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val source = (obj["source"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool arcErr("source is required")).let { AgentWorkspace.expand(it) }
        val destDir = (obj["destination_dir"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool arcErr("destination_dir is required")).let { AgentWorkspace.expand(it) }
        val overwrite = obj["overwrite"]?.jsonPrimitive?.let {
            it.contentOrNull?.toBooleanStrictOrNull()
        } ?: false

        // Guard both the archive source and the extraction destination before opening
        // any stream, so a poisoned source path can't be read and entries can't be
        // written outside a safe destination.
        guardArchivePath(source)?.let { return@Tool it }
        guardArchivePath(destDir, write = true)?.let { return@Tool it }

        val ins = openIn(context, source) ?: return@Tool arcErr("invalid_zip")

        // Cheap probing pass (entry names only, `ins` above is left untouched for the real
        // extraction below): decide whether entry names need GBK instead of UTF-8, see
        // detectZipStreamEntryNameCharset. Any failure here (corrupt archive, read error) is
        // deliberately swallowed in favor of UTF-8 — the real pass below hits the same error
        // and already reports it correctly (invalid_zip / unzip_failed).
        val entryNameCharset = runCatching {
            detectZipStreamEntryNameCharset { openIn(context, source) }
        }.getOrDefault(Charsets.UTF_8)

        // content:// destinations must be a granted tree directory; file:// destinations
        // a plain directory. Both write per-entry via a small writer closure.
        val contentDestTree: DocumentFile? = if (isContent(destDir)) {
            ContentUriResolver.resolve(context, destDir)
                ?: return@Tool listOf(UIMessagePart.Text(ContentUriResolver.notGrantedEnvelope(destDir)))
        } else null
        val fileDestRoot: File? = if (!isContent(destDir)) {
            File(destDir.removePrefix("file://")).also {
                if (!it.exists()) it.mkdirs()
                if (!it.isDirectory) return@Tool arcErr("destination_unwritable")
            }
        } else null

        var extracted = 0
        // Entries whose destination could not be opened. They used to be
        // counted as extracted, so a partial unzip reported complete success.
        var failed = 0
        // Remaining extraction budget — shared across all entries so a lying declared size
        // can't slip a bomb past the per-entry skip. Decremented as bytes are written.
        val budget = longArrayOf(UNZIP_MAX_TOTAL_BYTES)
        return@Tool try {
            ZipInputStream(BufferedInputStream(ins), entryNameCharset).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                if (entry == null) return@Tool arcErr("invalid_zip")
                while (entry != null) {
                    val name = entry.name
                    if (isUnsafeZipEntry(name)) {
                        return@Tool arcErr("unsafe_zip_entry", "entry" to name)
                    }
                    if (extracted >= UNZIP_MAX_ENTRIES) {
                        return@Tool arcErr(
                            "zip_bomb",
                            "detail" to "archive has more than $UNZIP_MAX_ENTRIES entries",
                        )
                    }
                    // Declared (central-directory) size sanity check; -1 means unknown
                    // (streamed) and is enforced by the running budget below instead.
                    if (entry.size > UNZIP_MAX_ENTRY_BYTES) {
                        return@Tool arcErr(
                            "zip_bomb",
                            "entry" to name,
                            "detail" to "declared entry size exceeds $UNZIP_MAX_ENTRY_BYTES bytes",
                        )
                    }
                    if (!entry.isDirectory) {
                        if (fileDestRoot != null) {
                            val target = File(fileDestRoot, name)
                            val canonicalRoot = fileDestRoot.canonicalPath
                            if (!target.canonicalPath.startsWith(canonicalRoot)) {
                                return@Tool arcErr("unsafe_zip_entry", "entry" to name)
                            }
                            // An entry may not land on a credential store or a path that loads
                            // into later prompts (a crafted archive unzipped into files/ could
                            // otherwise plant a settings file or a skill).
                            PathSafetyGuard.checkWrite(target.path)?.let {
                                return@Tool arcErr(it.code, "entry" to name, "detail" to it.detail)
                            }
                            if (target.exists() && !overwrite) {
                                return@Tool arcErr("entry_exists", "entry" to name)
                            }
                            // What the entry replaces goes to the agent trash first; no copy, no replace.
                            if (target.isFile) {
                                try {
                                    AgentTrash.keepBeforeReplace(target)
                                } catch (e: IOException) {
                                    return@Tool arcErr(
                                        "trash_failed",
                                        "entry" to name,
                                        "entries_extracted" to extracted.toString(),
                                        "detail" to "could not keep a copy of the old file, so it was not replaced: ${e.message ?: "IO error"}",
                                    )
                                }
                            }
                            target.parentFile?.mkdirs()
                            target.outputStream().use { os ->
                                copyStreamCapped(zis, os, budget)
                            }
                            extracted++
                        } else if (contentDestTree != null) {
                            // null return == entry already exists and overwrite=false; the
                            // byte total is tracked via the shared budget, not the return.
                            // A negative return means the destination
                            // could not be opened: that entry was NOT written, so it must not be
                            // counted as extracted (0L is a legitimately empty entry).
                            val written = writeEntryToTree(
                                context, contentDestTree, name, overwrite, zis, budget,
                            ) ?: return@Tool arcErr("entry_exists", "entry" to name)
                            if (written == TREE_ENTRY_IS_DIRECTORY) {
                                return@Tool arcErr(
                                    "entry_is_directory",
                                    "entry" to name,
                                    "entries_extracted" to extracted.toString(),
                                    "detail" to "a folder of that name is already there; it was left as it is",
                                )
                            }
                            if (written == TREE_ENTRY_NOT_KEPT) {
                                return@Tool arcErr(
                                    "trash_failed",
                                    "entry" to name,
                                    "entries_extracted" to extracted.toString(),
                                    "detail" to "could not keep a copy of the old file, so it was not replaced",
                                )
                            }
                            if (written < 0L) failed++ else extracted++
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            listOf(UIMessagePart.Text(buildJsonObject {
                put("entries_extracted", extracted)
                put("entries_failed", failed)
                put("bytes_written", UNZIP_MAX_TOTAL_BYTES - budget[0])
            }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(failed == 0, true)).toString()))
        } catch (e: ZipBombException) {
            arcErr("zip_bomb", "detail" to "total extracted size exceeds $UNZIP_MAX_TOTAL_BYTES bytes")
        } catch (e: java.util.zip.ZipException) {
            arcErr("invalid_zip")
        } catch (e: Throwable) {
            arcErr("unzip_failed", "detail" to (e.message ?: e::class.simpleName ?: "unknown"))
        }
    },
)

/** Thrown when an unzip exceeds [UNZIP_MAX_TOTAL_BYTES] mid-stream (lying declared size). */
private class ZipBombException : Exception()

/**
 * Copy [ins] into [os], debiting [budget]\[0] (remaining total bytes) as it goes. Throws
 * [ZipBombException] the moment the running total would exceed the extraction ceiling, so a
 * deflate bomb with a forged declared size is stopped before it fills storage.
 */
private fun copyStreamCapped(ins: InputStream, os: OutputStream, budget: LongArray): Long {
    val buf = ByteArray(8192)
    var total = 0L
    var read: Int
    while (ins.read(buf).also { read = it } >= 0) {
        if (read > budget[0]) throw ZipBombException()
        os.write(buf, 0, read)
        budget[0] -= read
        total += read
    }
    return total
}

/** [writeEntryToTree]: the entry exists, and no copy of it could be kept in the agent trash. */
private const val TREE_ENTRY_NOT_KEPT = -2L

/** [writeEntryToTree]: a folder holds the entry's name; it is never deleted to make room. */
private const val TREE_ENTRY_IS_DIRECTORY = -3L

/**
 * Create the nested path [entryName] under [tree] and stream [zis] into it. Returns the
 * byte count, or null when the entry exists and overwrite is false. An existing entry it
 * replaces goes to the agent trash first ([TREE_ENTRY_NOT_KEPT] when that copy failed).
 */
private fun writeEntryToTree(
    context: Context,
    tree: DocumentFile,
    entryName: String,
    overwrite: Boolean,
    zis: InputStream,
    budget: LongArray,
): Long? {
    val parts = entryName.replace('\\', '/').split('/').filter { it.isNotEmpty() }
    if (parts.isEmpty()) return 0L
    var dir = tree
    for (i in 0 until parts.size - 1) {
        dir = dir.findFile(parts[i]) ?: dir.createDirectory(parts[i]) ?: return 0L
    }
    val fileName = parts.last()
    val existing = dir.findFile(fileName)
    if (existing != null) {
        if (!overwrite) return null
        if (existing.isDirectory) return TREE_ENTRY_IS_DIRECTORY
        val keep = streamReplaceCheck(
            existing.name ?: fileName,
            overwrite = true,
            providerSaysEmpty = { ContentUriResolver.providerSaysEmpty(context, existing.uri.toString()) },
        ) { context.contentResolver.openInputStream(existing.uri) }
        if (keep is ReplaceCheck.Refuse) return TREE_ENTRY_NOT_KEPT
        existing.delete()
    }
    val created = dir.createFile("application/octet-stream", fileName) ?: return 0L
    val os = context.contentResolver.openOutputStream(created.uri) ?: return -1L
    return os.use { copyStreamCapped(zis, it, budget) }
}

// ---------- list_zip_contents ----------

fun listZipContentsTool(context: Context): Tool = Tool(
    name = "list_zip_contents",
    parallelSafe = true,
    description = """
        List the entries of a .zip archive without extracting. source accepts file:// and
        content:// URIs. Returns {entries: [{name, size, compressed_size, is_dir,
        modified_at_unix_ms, crc32}]}.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("source", buildJsonObject { put("type", "string") })
            },
            required = listOf("source"),
        )
    },
    execute = { input ->
        val source = input.jsonObject["source"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool arcErr("source is required")
        // Path-safety parity with every other archive/file tool — this was the one
        // listing path that skipped the guard and read arbitrary paths' metadata.
        guardArchivePath(source)?.let { return@Tool it }
        return@Tool try {
            if (!isContent(source)) {
                // file:// path — ZipFile reads the central directory, so size /
                // compressed_size / crc are exact.
                val f = File(source.removePrefix("file://"))
                if (!f.exists() || !f.isFile) return@Tool arcErr("invalid_zip")
                // Cheap probing pass, see detectZipFileEntryNameCharset. Any failure here
                // (corrupt archive) is deliberately swallowed in favor of UTF-8 — the real
                // read below hits the same error and already reports it correctly.
                val entryNameCharset = runCatching { detectZipFileEntryNameCharset(f) }
                    .getOrDefault(Charsets.UTF_8)
                val entries = buildJsonArray {
                    java.util.zip.ZipFile(f, entryNameCharset).use { zf ->
                        for (e in zf.entries()) {
                            addJsonObject {
                                put("name", e.name)
                                put("size", e.size)
                                put("compressed_size", e.compressedSize)
                                put("is_dir", e.isDirectory)
                                put("modified_at_unix_ms", e.time)
                                put("crc32", e.crc)
                            }
                        }
                    }
                }
                listOf(UIMessagePart.Text(buildJsonObject { put("entries", entries) }.toString()))
            } else {
                // content:// — only a forward stream is available; size / crc populate
                // after the entry's data has been consumed, so drain each entry first.
                val ins = openIn(context, source) ?: return@Tool arcErr("invalid_zip")
                // Cheap probing pass (entry names only, `ins` above is left untouched for the
                // real listing below), see detectZipStreamEntryNameCharset.
                val entryNameCharset = runCatching {
                    detectZipStreamEntryNameCharset { openIn(context, source) }
                }.getOrDefault(Charsets.UTF_8)
                val entries = buildJsonArray {
                    ZipInputStream(BufferedInputStream(ins), entryNameCharset).use { zis ->
                        var entry: ZipEntry? = zis.nextEntry
                        if (entry == null) return@Tool arcErr("invalid_zip")
                        val drain = ByteArray(8192)
                        while (entry != null) {
                            val e = entry
                            while (zis.read(drain) >= 0) { /* consume to populate metadata */ }
                            addJsonObject {
                                put("name", e.name)
                                put("size", e.size)
                                put("compressed_size", e.compressedSize)
                                put("is_dir", e.isDirectory)
                                put("modified_at_unix_ms", e.time)
                                put("crc32", e.crc)
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                }
                listOf(UIMessagePart.Text(buildJsonObject { put("entries", entries) }.toString()))
            }
        } catch (e: java.util.zip.ZipException) {
            arcErr("invalid_zip")
        } catch (e: Throwable) {
            arcErr("list_failed", "detail" to (e.message ?: e::class.simpleName ?: "unknown"))
        }
    },
)
