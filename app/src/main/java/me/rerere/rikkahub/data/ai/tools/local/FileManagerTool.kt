package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffect
import android.content.Context
import android.os.Build
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import me.rerere.rikkahub.BuildConfig
import java.util.Base64 as JBase64
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.CredentialPaths
import me.rerere.rikkahub.data.files.FileFolders
import java.io.File
import java.io.IOException
import java.security.MessageDigest

// ---------- content:// support (Phase 25) ----------

/**
 * Description suffix appended to every file-manager tool's [Tool.description] so the LLM
 * knows the tools accept content:// URIs from any SAF-granted DocumentsProvider.
 */
internal const val CONTENT_URI_DESC =
    " Path supports file:// and content:// (USB / SD / Downloads / cloud / shared media via SAF grant or share intent)."

/** Render a DocumentFile entry into the same JSON shape as a [File] entry, plus is_content_uri. */
internal fun documentEntryJson(doc: DocumentFile) = buildJsonObject {
    put("path", doc.uri.toString())
    put("name", doc.name ?: "")
    put("size_bytes", if (doc.isDirectory) 0L else doc.length())
    put("modified_at_ms", doc.lastModified())
    put("is_directory", doc.isDirectory)
    doc.type?.let { put("mime", it) }
    put("is_content_uri", true)
}

/**
 * Resolve the app [Context] for content:// routing. The file-manager tool factories take
 * no Context (so the pure-JVM file:// unit tests need no Android context); content:// ops
 * resolve it lazily from Koin at execute time, after the DI graph has settled.
 */
internal fun fmContext(): Context =
    org.koin.java.KoinJavaComponent.getKoin().get(Context::class)

// ---------- Error helpers ----------

internal fun fmErrEnvelope(code: String, detail: String): String =
    buildJsonObject {
        put("error", code)
        put("detail", detail)
    }.toString()

internal fun fmTextPart(s: String) = listOf(UIMessagePart.Text(s))

/** The refusal when a file tool's target exists and overwrite was not passed. */
internal const val FM_REPLACE_REFUSAL =
    "Already exists. Use a new name; only replace it if the owner asked (overwrite=true keeps the old file in the trash for 7 days)."

internal fun trashFailedDetail(e: IOException) =
    "could not keep a copy of the old file, so nothing was replaced: ${e.message ?: "IO error"}"

/**
 * An overwrite's old destination, already moved aside to [backup], goes to the agent trash under
 * its own [name] instead of being deleted. Returns where it landed, or null when it could not be
 * moved: then it stays beside the destination as [backup], so nothing is lost.
 */
internal fun trashReplaced(backup: File, name: String): File? {
    val landed = AgentTrash.moveIn(backup) ?: return null
    val named = File(landed.parentFile, name)
    return if (landed.renameTo(named)) named else landed
}

/**
 * Path-safety floor for EGRESS tools (telegram send_photo / send_document, ssh_upload):
 * each reads an arbitrary local file to ship it off-device, so traversal and
 * credential-store paths are refused before any other work. Returns the refusal envelope
 * (same shape as the file tools), or null when the path is acceptable.
 */
internal fun egressPathRefusal(path: String): List<UIMessagePart.Text>? =
    PathSafetyGuard.check(path)?.let { violation ->
        listOf(UIMessagePart.Text(fmErrEnvelope(violation.code, violation.detail)))
    }

/**
 * [egressPathRefusal] for a tool that WRITES a local file it fetched (ssh_download): also refuses
 * the paths that load into later prompts (see [PathSafetyGuard.checkWrite]).
 */
internal fun localWritePathRefusal(path: String): List<UIMessagePart.Text>? =
    PathSafetyGuard.checkWrite(path)?.let { violation ->
        listOf(UIMessagePart.Text(fmErrEnvelope(violation.code, violation.detail)))
    }

// ---------- Shared read helpers (file:// and content:// paths) ----------

/**
 * Read up to [maxBytes] from [stream], looping until the budget or EOF. A single read()
 * returns whatever is currently buffered — for pipe-backed content:// providers (Drive,
 * Dropbox, share intents) that is often one 8-64 KB chunk, which silently truncates the
 * result while reporting it as complete.
 */
internal fun readUpTo(stream: java.io.InputStream, maxBytes: Int): ByteArray {
    val buf = ByteArray(maxBytes)
    var off = 0
    while (off < maxBytes) {
        val n = stream.read(buf, off, maxBytes - off)
        if (n < 0) break
        off += n
    }
    return if (off <= 0) ByteArray(0) else buf.copyOf(off)
}

/**
 * Control-byte count for the binary sniff. Bytes are masked to unsigned first: Kotlin
 * Byte is signed, so an unmasked `b < 0x09` counts every byte >= 0x80 as non-printable
 * and misclassifies all UTF-8 multibyte text (CJK, Cyrillic, accented Latin) as binary.
 */
internal fun countNonPrintable(sample: List<Byte>): Int = sample.count { b ->
    val ub = b.toInt() and 0xFF
    ub < 0x09 || (ub in 0x0E..0x1F && ub != 0x1B)
}

// ---------- PathSafetyGuard ----------

/**
 * Lightweight path-safety guard for file manager tools.
 *
 * We deliberately do NOT reuse HardlineCommandGuard (which is string-matching
 * on shell commands) — this guard is path-canonical and type-safe.
 */
object PathSafetyGuard {

    /** Prefixes that are permanently blocked — system-owned, never user data. */
    private val SYSTEM_PREFIXES = listOf(
        "/system",
        "/system_ext",
        "/vendor",
        "/proc",
        "/dev",
        "/sys",
        "/apex",
    )

    /** Our own app sandbox, allowed even inside /data/data. Derived from the real
     *  applicationId (not hardcoded) so it stays correct across forks/renames and
     *  upstream merges; both canonical-path forms are covered. */
    private val OWN_APP_PREFIXES = listOf(
        "/data/data/${BuildConfig.APPLICATION_ID}",
        "/data/user/0/${BuildConfig.APPLICATION_ID}",
    )

    /**
     * Credential-store segments (relative to the app sandbox) that are off-limits to file
     * tools even inside our own sandbox. The list is shared with the web file route via
     * [CredentialPaths], which covers `browser-profile/` (WebView cookies +
     * localStorage) and `known_hosts`; `web_auth_salt`, `mcp/`, `cost/` and
     * `model_metadata.json` come along from the same source. Workspace and user media stay
     * fully allowed.
     */
    private val DENIED_SANDBOX_SEGMENTS = CredentialPaths.DENIED_SEGMENTS

    /**
     * True when a sandbox-relative path (e.g. `files/datastore/settings.preferences_pb`)
     * points at a credential store. Pure string logic so it runs in every unit-test env.
     */
    internal fun isDeniedSandboxRelativePath(relative: String): Boolean =
        CredentialPaths.isDeniedRelativePath(relative)

    data class Violation(val code: String, val detail: String)

    /**
     * Resolves a raw path to its canonical, '/'-separated form, symlinks included. On the phone
     * this is [File.canonicalPath]. A Windows test host resolves an absolute POSIX path against
     * the current drive ("/system" becomes "D:/system"), so the system-prefix and other-app rules
     * could never be exercised there; tests swap this for an Android-style resolver instead.
     */
    @Volatile
    internal var canonicalize: (String) -> String = { File(it).canonicalPath.replace('\\', '/') }

    /**
     * Check [raw] for safety. Returns null on success, a [Violation] otherwise.
     *
     * Callers must convert to a structured error envelope via [fmErrEnvelope].
     */
    fun check(raw: String?, sandboxRoots: List<String> = OWN_APP_PREFIXES): Violation? {
        if (raw.isNullOrEmpty()) {
            return Violation("path_blocked", "Path must not be empty.")
        }
        if (raw.contains('\u0000')) {
            return Violation("path_blocked", "Path must not contain null bytes.")
        }

        val canonical = try {
            canonicalize(raw)
        } catch (_: IOException) {
            return Violation("path_blocked", "Path could not be resolved.")
        }

        // System-owned prefixes
        for (prefix in SYSTEM_PREFIXES) {
            if (canonical == prefix || canonical.startsWith("$prefix/")) {
                return Violation(
                    "path_blocked",
                    "Paths under $prefix are read-only system storage and cannot be accessed by this tool."
                )
            }
        }

        // /data/data/<other-package> — allow only our own app sandbox
        if (canonical.startsWith("/data/data/")) {
            val isOwn = OWN_APP_PREFIXES.any { own ->
                canonical == own || canonical.startsWith("$own/")
            }
            if (!isOwn) {
                return Violation(
                    "path_blocked",
                    "Paths inside other apps' private sandboxes (/data/data/<other>) cannot be accessed."
                )
            }
        }

        // Own-sandbox credential stores stay off-limits (see DENIED_SANDBOX_SEGMENTS).
        for (own in sandboxRoots.map { it.replace('\\', '/') }) {
            val relative = when {
                canonical == own -> ""
                canonical.startsWith("$own/") -> canonical.removePrefix("$own/")
                else -> null
            } ?: continue
            if (isDeniedSandboxRelativePath(relative)) {
                return Violation(
                    "path_blocked",
                    "App credential stores and databases cannot be accessed by file tools."
                )
            }
            break
        }

        // Path traversal: if the canonical form starts with a system prefix that the
        // raw path did NOT explicitly name, the caller tried to escape via ".."
        // (already caught by the prefix checks above since we work on canonical form).
        // Additionally, catch traversal that might land in a blocked prefix when the
        // raw path contained ".." that resolved to something else unexpected.
        val rawNorm = raw.replace('\\', '/')
        if (rawNorm.contains("/../") || rawNorm.endsWith("/..") ||
            rawNorm == ".." || rawNorm.startsWith("../")) {
            return Violation("path_blocked", "Path traversal sequences ('..') are not allowed.")
        }

        return null
    }

    /**
     * True for a sandbox-relative path whose contents end up in later prompts: the skill store
     * (enabled skills load into every system prompt), Forge's staged skills, a workspace's Linux
     * root (its `/root/.agents/AGENTS.md` and its binaries) and any `AGENTS.md` inside a
     * workspace. The generic file tools can read these but never change them: a web page that
     * talked the model into one write would otherwise plant instructions in every future chat,
     * past the skill-install approval that asks even in YOLO mode.
     */
    internal fun isPromptLoadedRelativePath(relative: String): Boolean {
        val segments = relative.split('/').filter { it.isNotEmpty() }
        if (segments.size < 2 || segments[0] != "files") return false
        return when (segments[1]) {
            "skills", "forge" -> true
            "workspaces" -> segments.getOrNull(3) == "linux" ||
                segments.any { it.equals("AGENTS.md", ignoreCase = true) }
            else -> false
        }
    }

    private fun sandboxRelative(canonical: String, sandboxRoots: List<String>): String? {
        for (own in sandboxRoots.map { it.replace('\\', '/') }) {
            if (canonical == own) return ""
            if (canonical.startsWith("$own/")) return canonical.removePrefix("$own/")
        }
        return null
    }

    private fun promptLoadedViolation() = Violation(
        "path_protected",
        "Skills, staged Forge skills, workspace AGENTS.md files and the workspace Linux root " +
            "load into future prompts, so file tools cannot change them. Install or replace a " +
            "skill with skill_install_from_text / skill_install_from_url; they ask for approval.",
    )

    /**
     * [check] plus the write-only rule: a path that loads into later prompts may be read but not
     * written, moved, deleted or extracted into (see [isPromptLoadedRelativePath]).
     */
    fun checkWrite(raw: String?, sandboxRoots: List<String> = OWN_APP_PREFIXES): Violation? {
        check(raw, sandboxRoots)?.let { return it }
        val canonical = try {
            canonicalize(raw!!)
        } catch (_: IOException) {
            return Violation("path_blocked", "Path could not be resolved.")
        }
        val relative = sandboxRelative(canonical, sandboxRoots) ?: return null
        return if (isPromptLoadedRelativePath(relative)) promptLoadedViolation() else null
    }

    /** [checkWrite] for [raw] and everything under it (recursive delete, move source). */
    fun checkTreeWrite(raw: String?, sandboxRoots: List<String> = OWN_APP_PREFIXES, maxEntries: Int = MAX_TREE_ENTRIES): Violation? {
        checkTree(raw, sandboxRoots, maxEntries)?.let { return it }
        checkWrite(raw, sandboxRoots)?.let { return it }
        val root = File(raw!!)
        if (!root.isDirectory) return null
        var seen = 0
        for (entry in root.walkTopDown()) {
            if (++seen > maxEntries) return treeTooLarge(maxEntries)
            checkWrite(entry.path, sandboxRoots)?.let { v ->
                return Violation(v.code, "It contains a protected path. ${v.detail}")
            }
        }
        return null
    }

    /**
     * Shared storage itself or one of its standard top folders, in canonical form and ignoring
     * case (shared storage folds case): the trees the shell floor ([HardlineCommandGuard]) refuses
     * to delete. Files and folders inside them stay deletable.
     */
    private val SHARED_STORAGE_TREE = Regex(
        "^/(?:sdcard|mnt/sdcard|storage/emulated/[0-9]+|storage/self/primary)" +
            "(?:/(?:dcim|pictures|movies|music|documents|download|downloads|android))?$",
        RegexOption.IGNORE_CASE,
    )

    /** The folders shared storage sits in, and the root: deleting one deletes all of it. */
    private val SHARED_STORAGE_PARENT = Regex("^/(?:storage|storage/emulated|storage/self|mnt)?$", RegexOption.IGNORE_CASE)

    /** App folders whose files chats point at, and both trash bins: nothing in them is the agent's to delete. */
    private val PROTECTED_APP_FOLDERS = setOf(
        FileFolders.UPLOAD,
        FileFolders.IMAGES,
        FileFolders.VIDEOS,
        FileFolders.CHAT_TRASH,
        AgentTrash.DIR,
    )

    /**
     * The no-recovery floor for deleting [raw] or moving it away (delete_file, batch_delete, a
     * move's source, a destination an overwrite replaces): shared storage and its standard
     * folders (every photo is under DCIM) and any folder holding them, the app's chat attachments
     * and trash bins, the agent's home folder itself, and the folders holding those. With
     * [moveSource], an item inside the agent trash may be moved out: that is how a delete is undone.
     */
    fun checkDeleteFloor(raw: String?, sandboxRoots: List<String> = OWN_APP_PREFIXES, moveSource: Boolean = false): Violation? {
        if (raw.isNullOrEmpty()) return null
        val canonical = try {
            canonicalize(raw).trimEnd('/').ifEmpty { "/" }
        } catch (_: IOException) {
            return Violation("path_blocked", "Path could not be resolved.")
        }
        if (SHARED_STORAGE_TREE.matches(canonical) || SHARED_STORAGE_PARENT.matches(canonical)) {
            return Violation(
                "path_protected",
                "Shared storage and its main folders (DCIM, Pictures, Download, Documents, Movies, " +
                    "Music, Android) cannot be deleted or moved by file tools. Pick the files or " +
                    "folders inside them instead.",
            )
        }
        val relative = sandboxRelative(canonical, sandboxRoots) ?: return null
        val segments = relative.split('/').filter { it.isNotEmpty() }
        val folder = segments.getOrNull(1)
        val isProtected = when {
            segments.isEmpty() -> true
            segments[0] != "files" -> false
            folder == null -> true
            folder == FileFolders.AGENT_HOME -> segments.size == 2
            folder == AgentTrash.DIR && moveSource -> segments.size == 2
            else -> folder in PROTECTED_APP_FOLDERS
        }
        if (!isProtected) return null
        return Violation(
            "path_protected",
            "Chat attachments, the trash bins and the agent's home folder itself belong to the app; " +
                "file tools cannot delete or move them.",
        )
    }

    /** Most entries a recursive file operation may walk before it is refused. */
    const val MAX_TREE_ENTRIES = 50_000

    private fun treeTooLarge(maxEntries: Int) =
        Violation("tree_too_large", "The folder holds more than $maxEntries entries; pick a narrower path.")

    /**
     * [check] for [raw] and for everything under it. A recursive copy, move, delete or zip acts
     * on every entry, so a folder that contains a credential store (or a symlink into one) is
     * refused as a whole, even though the folder itself is an ordinary path.
     */
    fun checkTree(raw: String?, sandboxRoots: List<String> = OWN_APP_PREFIXES, maxEntries: Int = MAX_TREE_ENTRIES): Violation? {
        check(raw, sandboxRoots)?.let { return it }
        val root = File(raw!!)
        if (!root.isDirectory) return null
        var seen = 0
        for (entry in root.walkTopDown()) {
            if (++seen > maxEntries) return treeTooLarge(maxEntries)
            check(entry.path, sandboxRoots)?.let { v ->
                return Violation(v.code, "It contains a protected path. ${v.detail}")
            }
        }
        return null
    }

    /**
     * A copy or move of [src] to [dst]: the source tree, and every path it would land on. Copying
     * a crafted folder into the app's files/ could otherwise plant a settings file.
     */
    fun checkCopy(src: File, dst: File, sandboxRoots: List<String> = OWN_APP_PREFIXES, maxEntries: Int = MAX_TREE_ENTRIES): Violation? {
        checkTree(src.path, sandboxRoots, maxEntries)?.let { return it }
        checkWrite(dst.path, sandboxRoots)?.let { return it }
        if (!src.isDirectory) return null
        var seen = 0
        for (entry in src.walkTopDown()) {
            if (++seen > maxEntries) return treeTooLarge(maxEntries)
            checkWrite(File(dst, entry.relativeTo(src).path).path, sandboxRoots)?.let { v ->
                return Violation(v.code, "The copy would write a protected path. ${v.detail}")
            }
        }
        return null
    }
}

// ---------- Scoped-storage gate ----------

/**
 * Read-side tools (list_files / find_files / read_file) need MANAGE_EXTERNAL_STORAGE
 * to see files the app didn't create itself when the path is under shared storage
 * (/storage/emulated/...). Without it, File.listFiles() silently strips foreign
 * files even though stat() and own-creation reads still work.
 *
 * Returns null when access is OK; otherwise an envelope string the caller can
 * return verbatim. Paths outside shared storage (app-private, /sdcard/Android/...
 * which is also app-scoped) bypass the gate so they keep working without the
 * special permission.
 */
internal fun allFilesAccessGuard(rawPath: String): String? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
    // Path-shape check first so JVM unit tests on /tmp paths never call
    // Environment.isExternalStorageManager() (which is a stub-jar method that
    // throws on standard `:app:testDebugUnitTest`).
    val canonical = try { PathSafetyGuard.canonicalize(rawPath) } catch (_: IOException) { rawPath }
    val isSharedStorage = canonical.startsWith("/storage/emulated/") ||
        canonical.startsWith("/sdcard/") ||
        canonical.startsWith("/storage/self/")
    if (!isSharedStorage) return null
    val granted = try { Environment.isExternalStorageManager() } catch (_: Throwable) { false }
    if (granted) return null
    return buildJsonObject {
        put("error", "permission_denied")
        put(
            "detail",
            "All files access is required to enumerate or read files in shared storage. " +
                "Open Settings → Apps → Axon Agent → Permissions → All files access, or have " +
                "the user re-toggle the Files tool on the assistant Local Tools page to be " +
                "prompted."
        )
        put("settings_action", "android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION")
    }.toString()
}

// ---------- MIME helper ----------

private fun mimeFromExtension(name: String): String? {
    val ext = name.substringAfterLast('.', "").lowercase().ifEmpty { return null }
    return try {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    } catch (_: Exception) {
        null
    }
}

// ---------- Glob matching ----------

/**
 * Minimal glob → regex conversion supporting '*', '**', and '?'.
 * '**' matches any path segment chain (including '/').
 * '*' matches any character except '/'.
 * '?' matches any single character except '/'.
 */
internal fun globToRegex(pattern: String): Regex {
    val sb = StringBuilder("^")
    var i = 0
    while (i < pattern.length) {
        when {
            pattern[i] == '*' && i + 1 < pattern.length && pattern[i + 1] == '*' -> {
                sb.append(".*")
                i += 2
                if (i < pattern.length && pattern[i] == '/') i++ // skip trailing slash after **
            }
            pattern[i] == '*' -> {
                sb.append("[^/]*")
                i++
            }
            pattern[i] == '?' -> {
                sb.append("[^/]")
                i++
            }
            else -> {
                sb.append(Regex.escape(pattern[i].toString()))
                i++
            }
        }
    }
    sb.append("$")
    return Regex(sb.toString())
}

// ---------- File entry builder ----------

private fun fileEntryJson(f: File) = buildJsonObject {
    put("path", f.absolutePath)
    put("name", f.name)
    put("size_bytes", if (f.isDirectory) 0L else f.length())
    put("modified_at_ms", f.lastModified())
    put("is_directory", f.isDirectory)
    mimeFromExtension(f.name)?.let { put("mime", it) }
}

// ============================================================
//  TOOL FACTORIES
// ============================================================

// ---------- list_files ----------

fun listFilesTool(): Tool = Tool(
    name = "list_files",
    description = """
        List files and directories at the given path. Optionally filter by glob pattern
        (e.g. *.mp3, **/*.pdf). recursive defaults false. limit caps results (default 50,
        max 500). Returns {files: [{path, name, size_bytes, modified_at_ms, is_directory,
        mime?}], truncated}.
    """.trimIndent().replace("\n", " ") + CONTENT_URI_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string") })
                put("pattern", buildJsonObject { put("type", "string") })
                put("recursive", buildJsonObject { put("type", "boolean") })
                put("limit", buildJsonObject {
                    put("type", "integer"); put("minimum", 1); put("maximum", 500)
                })
            },
            required = listOf("path"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val rawArg = obj["path"]?.jsonPrimitive?.contentOrNull
        if (ContentUriSafetyGuard.isContentUri(rawArg)) {
            return@Tool listFilesContent(fmContext(), rawArg!!, obj)
        }
        val rawPath = rawArg?.let(AgentWorkspace::expand)
        PathSafetyGuard.check(rawPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        allFilesAccessGuard(rawPath!!)?.let { return@Tool fmTextPart(it) }
        val dir = File(rawPath)
        if (!dir.exists()) return@Tool fmTextPart(fmErrEnvelope("not_found", "Path does not exist: $rawPath"))
        if (!dir.isDirectory) return@Tool fmTextPart(fmErrEnvelope("not_a_directory", "Path is not a directory: $rawPath"))

        val pattern = obj["pattern"]?.jsonPrimitive?.contentOrNull
        val patternRegex = pattern?.let { globToRegex(it) }
        val recursive = obj["recursive"]?.jsonPrimitive?.booleanOrNull ?: false
        val limit = (obj["limit"]?.jsonPrimitive?.intOrNull ?: 50).coerceIn(1, 500)

        val collected = mutableListOf<File>()
        var truncated = false

        fun collect(d: File) {
            val entries = try { d.listFiles() ?: emptyArray() } catch (_: SecurityException) { emptyArray() }
            for (f in entries) {
                if (collected.size >= limit) { truncated = true; return }
                val matches = patternRegex == null || patternRegex.matches(f.name)
                if (matches) collected.add(f)
                if (recursive && f.isDirectory) collect(f)
            }
        }
        collect(dir)

        fmTextPart(buildJsonObject {
            put("files", buildJsonArray { collected.forEach { add(fileEntryJson(it)) } })
            put("truncated", truncated)
        }.toString())
    },
)

// ---------- read_file ----------

/** A document file larger than this is not parsed (Telegram's own cap is 20 MB). */
private const val MAX_DOCUMENT_PARSE_BYTES = 50L * 1024 * 1024

/** The parser for a file on disk: by its extension, else a PDF by its `%PDF-` header. */
internal fun readDocumentKind(file: File): me.rerere.rikkahub.data.ai.transformers.DocumentKind? {
    me.rerere.rikkahub.data.ai.transformers.documentKindOf(null, file.name)?.let { return it }
    if (file.name.contains('.')) return null
    val head = try {
        file.inputStream().use { readUpTo(it, 5) }
    } catch (e: IOException) {
        android.util.Log.w("read_file", "header sniff failed", e)
        return null
    }
    return if (head.decodeToString() == "%PDF-") me.rerere.rikkahub.data.ai.transformers.DocumentKind.PDF else null
}

/** [file]'s text through the attachment parsers, capped like an attachment (200K characters). */
private suspend fun readDocumentAsText(file: File, kind: me.rerere.rikkahub.data.ai.transformers.DocumentKind): String {
    if (file.length() > MAX_DOCUMENT_PARSE_BYTES) {
        return fmErrEnvelope("too_large", "Documents over ${MAX_DOCUMENT_PARSE_BYTES / 1024 / 1024} MB are not parsed.")
    }
    val text = try {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            me.rerere.rikkahub.data.ai.transformers.DocumentText.parse(file, kind, file.name)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("read_file", "document parse failed", e)
        // A refusal (too large, a zip bomb, a DOCTYPE) says why; a damaged file names the error kind.
        val reason = (e as? me.rerere.document.DocumentUnreadableException)?.message ?: e.javaClass.simpleName
        return fmErrEnvelope("parse_failed", "Could not read this ${kind.name.lowercase()} file: $reason")
    } catch (e: OutOfMemoryError) {
        // Z1-B minor: a small file that inflates past memory (a zip bomb in a .docx) must not crash the app.
        android.util.Log.w("read_file", "document too complex to parse", e)
        return fmErrEnvelope("file_too_complex", "This ${kind.name.lowercase()} file expands too far to read here.")
    }
    val capped = me.rerere.rikkahub.data.ai.transformers.capDocumentText(text)
    return buildJsonObject {
        put("content", capped)
        put("document", if (kind == me.rerere.rikkahub.data.ai.transformers.DocumentKind.LEGACY_OFFICE) "legacy_office" else kind.name.lowercase())
        // The parsers cut very long documents themselves and end the text with a "[truncated:" note.
        put("truncated", capped.length != text.length || text.contains("\n[truncated: the document text is longer than"))
        put("chars", text.length)
    }.toString()
}

private const val DEFAULT_READ_BYTES = 65536
private const val MAX_READ_BYTES = 1048576

fun readFileTool(): Tool = Tool(
    name = "read_file",
    description = """
        Read the content of a file. max_bytes defaults to 65536, max 1048576 (1 MB).
        encoding defaults UTF-8 with BOM detection. For binary files returns base64 with
        "binary": true. Returns {content, truncated, bytes_read, encoding} or
        {content_base64, binary: true, bytes_read, truncated}. A PDF, Word (.docx),
        PowerPoint (.pptx), Excel (.xlsx) or EPUB file returns its text instead
        ({content, document, truncated}; Excel as one Markdown table per sheet; at most
        200K characters).
    """.trimIndent().replace("\n", " ") + CONTENT_URI_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string") })
                put("max_bytes", buildJsonObject {
                    put("type", "integer"); put("minimum", 1); put("maximum", MAX_READ_BYTES)
                })
                put("encoding", buildJsonObject { put("type", "string") })
            },
            required = listOf("path"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val rawArg = obj["path"]?.jsonPrimitive?.contentOrNull
        if (ContentUriSafetyGuard.isContentUri(rawArg)) {
            return@Tool readFileContent(fmContext(), rawArg!!, obj)
        }
        val rawPath = rawArg?.let(AgentWorkspace::expand)
        PathSafetyGuard.check(rawPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        allFilesAccessGuard(rawPath!!)?.let { return@Tool fmTextPart(it) }
        val file = File(rawPath)
        if (!file.exists()) return@Tool fmTextPart(fmErrEnvelope("not_found", "File not found: $rawPath"))
        if (file.isDirectory) return@Tool fmTextPart(fmErrEnvelope("is_directory", "Path is a directory, not a file."))
        readDocumentKind(file)?.let { kind -> return@Tool fmTextPart(readDocumentAsText(file, kind)) }

        val maxBytes = (obj["max_bytes"]?.jsonPrimitive?.intOrNull ?: DEFAULT_READ_BYTES)
            .coerceIn(1, MAX_READ_BYTES)
        val encodingHint = obj["encoding"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }

        val bytes = try {
            file.inputStream().use { readUpTo(it, maxBytes) }
        } catch (e: SecurityException) {
            return@Tool fmTextPart(fmErrEnvelope("permission_denied", e.message ?: "Permission denied"))
        } catch (e: IOException) {
            return@Tool fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error"))
        }

        val truncated = file.length() > maxBytes

        // BOM detection + binary sniff
        val isBom = bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        val charset = when {
            encodingHint != null -> runCatching { charset(encodingHint) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
            isBom -> Charsets.UTF_8
            else -> Charsets.UTF_8
        } ?: Charsets.UTF_8

        // Heuristic binary check: if >15% of the first 512 bytes are non-printable, treat as binary
        val sample = bytes.take(minOf(512, bytes.size))
        val nonPrintable = countNonPrintable(sample)
        val isBinary = sample.isNotEmpty() && (nonPrintable.toDouble() / sample.size) > 0.15

        if (isBinary) {
            fmTextPart(buildJsonObject {
                put("content_base64", JBase64.getEncoder().encodeToString(bytes))
                put("binary", true)
                put("bytes_read", bytes.size)
                put("truncated", truncated)
            }.toString())
        } else {
            val startOffset = if (isBom) 3 else 0
            val text = String(bytes, startOffset, bytes.size - startOffset, charset)
            fmTextPart(buildJsonObject {
                put("content", text)
                put("truncated", truncated)
                put("bytes_read", bytes.size)
                put("encoding", charset.name())
            }.toString())
        }
    },
)

// ---------- write_binary_file ----------

fun writeBinaryFileTool(): Tool = Tool(
    name = "write_binary_file",
    description = """
        Write a binary blob (base64-encoded) to a file path. overwrite defaults false
        (returns error if file already exists). Returns {success, path, bytes_written}.
    """.trimIndent().replace("\n", " ") + CONTENT_URI_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string") })
                put("base64_content", buildJsonObject { put("type", "string") })
                put("overwrite", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("path", "base64_content"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val rawArg = obj["path"]?.jsonPrimitive?.contentOrNull
        if (ContentUriSafetyGuard.isContentUri(rawArg)) {
            return@Tool writeBinaryFileContent(fmContext(), rawArg!!, obj)
        }
        val rawPath = rawArg?.let(AgentWorkspace::expand)
        PathSafetyGuard.checkWrite(rawPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        val file = File(rawPath!!)
        val overwrite = obj["overwrite"]?.jsonPrimitive?.booleanOrNull ?: false
        if (file.exists() && !overwrite) {
            return@Tool fmTextPart(fmErrEnvelope("file_exists", FM_REPLACE_REFUSAL))
        }
        val b64 = obj["base64_content"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool fmTextPart(fmErrEnvelope("missing_content", "base64_content is required"))
        val bytes = try {
            JBase64.getDecoder().decode(b64)
        } catch (_: IllegalArgumentException) {
            return@Tool fmTextPart(fmErrEnvelope("bad_base64", "base64_content is not valid base64"))
        }
        // The old file goes to the agent trash before anything replaces it; no copy, no replace.
        val replacedToTrash = try {
            if (file.isFile) AgentTrash.keepBeforeReplace(file) else null
        } catch (e: IOException) {
            return@Tool fmTextPart(fmErrEnvelope("trash_failed", trashFailedDetail(e)))
        }
        try {
            file.parentFile?.mkdirs()
            file.writeBytes(bytes)
        } catch (e: SecurityException) {
            return@Tool fmTextPart(fmErrEnvelope("permission_denied", e.message ?: "Permission denied"))
        } catch (e: IOException) {
            return@Tool fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error writing file"))
        }
        fmTextPart(buildJsonObject {
            put("success", true)
            put("path", file.absolutePath)
            put("bytes_written", bytes.size)
            replacedToTrash?.let { put("replaced_to_trash", it.path) }
        }.toString())
    },
)

// ---------- delete_file ----------

fun deleteFileTool(): Tool = Tool(
    name = "delete_file",
    description = """
        Delete a file or directory. For non-empty directories, recursive must be true. A local
        path goes to the agent trash for 7 days (move it back out to undo); shared-storage roots,
        their main folders and chat attachments are refused.
        Returns {success, path, deleted_count, trash_path}.
    """.trimIndent().replace("\n", " ") + CONTENT_URI_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string") })
                put("recursive", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("path"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val rawArg = obj["path"]?.jsonPrimitive?.contentOrNull
        if (ContentUriSafetyGuard.isContentUri(rawArg)) {
            return@Tool deleteFileContent(fmContext(), rawArg!!, obj)
        }
        val rawPath = rawArg?.let(AgentWorkspace::expand)
        PathSafetyGuard.checkTreeWrite(rawPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        PathSafetyGuard.checkDeleteFloor(rawPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        val file = File(rawPath!!)
        if (!file.exists()) return@Tool fmTextPart(fmErrEnvelope("not_found", "Path does not exist: $rawPath"))

        val recursive = obj["recursive"]?.jsonPrimitive?.booleanOrNull ?: false
        if (file.isDirectory && !file.listFiles().isNullOrEmpty() && !recursive) {
            return@Tool fmTextPart(fmErrEnvelope("not_empty", "Directory is not empty. Pass recursive=true to delete it and its contents."))
        }

        // Into the agent trash, not gone: the launch sweep empties it after AgentTrash.KEEP_MS.
        val count = file.walkTopDown().count()
        val landed = try {
            AgentTrash.moveIn(file)
        } catch (e: SecurityException) {
            return@Tool fmTextPart(fmErrEnvelope("permission_denied", e.message ?: "Permission denied"))
        } ?: return@Tool fmTextPart(
            fmErrEnvelope("delete_failed", "Could not move $rawPath to the agent trash, so nothing was deleted."),
        )
        // If the top-level path still exists, the original was copied to the trash but only
        // partly removed — don't report success.
        if (file.exists()) {
            val removed = count - file.walkTopDown().count()
            return@Tool fmTextPart(buildJsonObject {
                put("error", if (removed > 0) "partial_delete" else "delete_failed")
                put("detail", "Path could not be fully deleted: $rawPath (a full copy is in the agent trash)")
                put("path", rawPath)
                put("deleted_count", removed)
                put("trash_path", landed.path)
            }.withEffect(
                // Some files went, the target did not: not verified.
                if (removed > 0) me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
                else me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN,
            ).toString())
        }
        fmTextPart(buildJsonObject {
            put("path", rawPath)
            put("deleted_count", count)
            put("trash_path", landed.path)
            put("kept_days", AgentTrash.KEEP_MS / (24 * 60 * 60 * 1000))
            // The existence re-check above IS the readback: the target is
            // gone, so this is verified rather than "the call returned".
        }.withEffect(me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED).toString())
    },
)

// ---------- move_file ----------

fun moveFileTool(): Tool = Tool(
    name = "move_file",
    description = """
        Move or rename a file or directory. overwrite defaults false.
        Returns {success, from, to}.
    """.trimIndent().replace("\n", " ") + CONTENT_URI_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("src", buildJsonObject { put("type", "string") })
                put("dst", buildJsonObject { put("type", "string") })
                put("overwrite", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("src", "dst"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val rawSrcArg = obj["src"]?.jsonPrimitive?.contentOrNull
        val rawDstArg = obj["dst"]?.jsonPrimitive?.contentOrNull
        if (ContentUriSafetyGuard.isContentUri(rawSrcArg) || ContentUriSafetyGuard.isContentUri(rawDstArg)) {
            return@Tool moveOrCopyContent(fmContext(), rawSrcArg, rawDstArg, obj, deleteSrc = true)
        }
        val rawSrc = rawSrcArg?.let(AgentWorkspace::expand)
        val rawDst = rawDstArg?.let(AgentWorkspace::expand)
        PathSafetyGuard.checkTreeWrite(rawSrc)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
        PathSafetyGuard.checkDeleteFloor(rawSrc, moveSource = true)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
        PathSafetyGuard.checkWrite(rawDst)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
        val src = File(rawSrc!!)
        val dst = File(rawDst!!)
        if (!src.exists()) return@Tool fmTextPart(fmErrEnvelope("not_found", "Source does not exist: $rawSrc"))
        // A folder copy or move reaches every entry under it and every path it lands on.
        PathSafetyGuard.checkCopy(src, dst)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
        val overwrite = obj["overwrite"]?.jsonPrimitive?.booleanOrNull ?: false
        if (dst.exists() && !overwrite) {
            return@Tool fmTextPart(fmErrEnvelope("destination_exists", FM_REPLACE_REFUSAL))
        }
        // An overwrite deletes what it replaces.
        if (dst.exists()) {
            PathSafetyGuard.checkDeleteFloor(rawDst)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
        }
        var replacedToTrash: File? = null
        try {
            dst.parentFile?.mkdirs()
            if (!dst.exists()) {
                // No destination to protect: rename directly, copy+delete across filesystems.
                if (!src.renameTo(dst)) {
                    src.copyRecursively(dst, overwrite = false)
                    src.deleteRecursively()
                }
            } else {
                // Overwriting: never drop the old dst until the new content is in place,
                // so a failed move can't lose the destination. Rename src to a temp sibling
                // and swap; the old dst goes to the agent trash only AFTER the new one lands.
                val backup = File(dst.parentFile, "${dst.name}.rkmv-old-${System.nanoTime()}")
                if (dst.renameTo(backup)) {
                    if (src.renameTo(dst)) {
                        replacedToTrash = trashReplaced(backup, dst.name)
                    } else {
                        // Same-filesystem rename of src failed; fall back to a verified copy
                        // into a temp, then swap. Restore the backup if anything fails.
                        val tmp = File(dst.parentFile, "${dst.name}.rkmv-new-${System.nanoTime()}")
                        try {
                            src.copyRecursively(tmp, overwrite = false)
                            if (!tmp.renameTo(dst)) {
                                tmp.deleteRecursively()
                                backup.renameTo(dst)
                                return@Tool fmTextPart(fmErrEnvelope("io_error", "Failed to place moved file at destination."))
                            }
                            src.deleteRecursively()
                            replacedToTrash = trashReplaced(backup, dst.name)
                        } catch (e: IOException) {
                            tmp.deleteRecursively()
                            backup.renameTo(dst)
                            return@Tool fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error"))
                        }
                    }
                } else {
                    // Couldn't move the old dst aside (e.g. cross-fs): copy src to a temp
                    // beside dst first. Only AFTER the copy lands do we move the old dst to a
                    // backup, swap the temp into place, and drop the backup. The old dst is
                    // never deleted before the replacement bytes exist, so a failed swap
                    // leaves the original destination intact (restored from the backup).
                    val tmp = File(dst.parentFile, "${dst.name}.rkmv-new-${System.nanoTime()}")
                    val backup = File(dst.parentFile, "${dst.name}.rkmv-old-${System.nanoTime()}")
                    try {
                        src.copyRecursively(tmp, overwrite = false)
                        if (!dst.renameTo(backup)) {
                            tmp.deleteRecursively()
                            return@Tool fmTextPart(fmErrEnvelope("io_error", "Failed to place moved file at destination."))
                        }
                        if (!tmp.renameTo(dst)) {
                            tmp.deleteRecursively()
                            backup.renameTo(dst)
                            return@Tool fmTextPart(fmErrEnvelope("io_error", "Failed to place moved file at destination."))
                        }
                        replacedToTrash = trashReplaced(backup, dst.name)
                        src.deleteRecursively()
                    } catch (e: IOException) {
                        tmp.deleteRecursively()
                        if (!dst.exists()) backup.renameTo(dst) else if (backup.exists()) trashReplaced(backup, dst.name)
                        return@Tool fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error"))
                    }
                }
            }
        } catch (e: SecurityException) {
            return@Tool fmTextPart(fmErrEnvelope("permission_denied", e.message ?: "Permission denied"))
        } catch (e: IOException) {
            return@Tool fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error"))
        }
        fmTextPart(buildJsonObject {
            put("from", src.absolutePath)
            put("to", dst.absolutePath)
            replacedToTrash?.let { put("replaced_to_trash", it.path) }
            // Readback: destination present AND source gone. A rename that
            // half-applied leaves the source in place, which is not a move.
        }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(dst.exists() && !src.exists(), true)).toString())
    },
)

// ---------- copy_file ----------

fun copyFileTool(): Tool = Tool(
    name = "copy_file",
    description = """
        Copy a file or directory to a new location. overwrite defaults false.
        Returns {success, from, to, bytes_copied}.
    """.trimIndent().replace("\n", " ") + CONTENT_URI_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("src", buildJsonObject { put("type", "string") })
                put("dst", buildJsonObject { put("type", "string") })
                put("overwrite", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("src", "dst"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val rawSrcArg = obj["src"]?.jsonPrimitive?.contentOrNull
        val rawDstArg = obj["dst"]?.jsonPrimitive?.contentOrNull
        if (ContentUriSafetyGuard.isContentUri(rawSrcArg) || ContentUriSafetyGuard.isContentUri(rawDstArg)) {
            return@Tool moveOrCopyContent(fmContext(), rawSrcArg, rawDstArg, obj, deleteSrc = false)
        }
        val rawSrc = rawSrcArg?.let(AgentWorkspace::expand)
        val rawDst = rawDstArg?.let(AgentWorkspace::expand)
        PathSafetyGuard.check(rawSrc)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
        PathSafetyGuard.checkWrite(rawDst)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
        val src = File(rawSrc!!)
        val dst = File(rawDst!!)
        if (!src.exists()) return@Tool fmTextPart(fmErrEnvelope("not_found", "Source does not exist: $rawSrc"))
        // A folder copy or move reaches every entry under it and every path it lands on.
        PathSafetyGuard.checkCopy(src, dst)?.let { v -> return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail)) }
        val overwrite = obj["overwrite"]?.jsonPrimitive?.booleanOrNull ?: false
        if (dst.exists() && !overwrite) {
            return@Tool fmTextPart(fmErrEnvelope("destination_exists", FM_REPLACE_REFUSAL))
        }
        // What the copy replaces goes to the agent trash first; no copy, no replace.
        val replacedToTrash = try {
            if (dst.exists() && overwrite) AgentTrash.keepBeforeReplace(dst) else null
        } catch (e: IOException) {
            return@Tool fmTextPart(fmErrEnvelope("trash_failed", trashFailedDetail(e)))
        }
        var bytesCopied = 0L
        try {
            dst.parentFile?.mkdirs()
            if (src.isDirectory) {
                src.walkTopDown().forEach { f ->
                    val rel = f.relativeTo(src)
                    val target = File(dst, rel.path)
                    if (f.isDirectory) target.mkdirs()
                    else {
                        f.copyTo(target, overwrite = overwrite)
                        bytesCopied += f.length()
                    }
                }
            } else {
                src.copyTo(dst, overwrite = overwrite)
                bytesCopied = src.length()
            }
        } catch (e: SecurityException) {
            return@Tool fmTextPart(fmErrEnvelope("permission_denied", e.message ?: "Permission denied"))
        } catch (e: IOException) {
            return@Tool fmTextPart(fmErrEnvelope("io_error", e.message ?: "IO error"))
        }
        fmTextPart(buildJsonObject {
            put("from", src.absolutePath)
            put("to", dst.absolutePath)
            put("bytes_copied", bytesCopied)
            replacedToTrash?.let { put("replaced_to_trash", it.path) }
            // Readback: the copy exists at the size we wrote. copyTo can
            // finish without throwing and still leave a short file.
        }.withEffect(
            if (dst.exists() && dst.length() == bytesCopied) {
                me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
            } else {
                me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
            },
        ).toString())
    },
)

// ---------- create_directory ----------

fun createDirectoryTool(): Tool = Tool(
    name = "create_directory",
    description = """
        Create a directory (and any intermediate directories, like mkdir -p).
        Returns {success, path, created} where created=false if it already existed.
        For a content:// parent tree, pass the parent tree URI as path and the new
        directory name as name.
    """.trimIndent().replace("\n", " ") + CONTENT_URI_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string") })
                put("name", buildJsonObject {
                    put("type", "string")
                    put("description", "New directory name to create under a content:// parent tree")
                })
            },
            required = listOf("path"),
        )
    },
    execute = { input ->
        val rawArg = input.jsonObject["path"]?.jsonPrimitive?.contentOrNull
        if (ContentUriSafetyGuard.isContentUri(rawArg)) {
            return@Tool createDirectoryContent(fmContext(), rawArg!!, input.jsonObject)
        }
        val rawPath = rawArg?.let(AgentWorkspace::expand)
        PathSafetyGuard.checkWrite(rawPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        val dir = File(rawPath!!)
        val alreadyExisted = dir.exists()
        try {
            val ok = dir.mkdirs()
            // mkdirs() returns false both when the dir already existed and when creation
            // failed; only the latter (path still isn't a directory) is an error.
            if (!ok && !dir.isDirectory) {
                return@Tool fmTextPart(fmErrEnvelope("mkdir_failed", "Failed to create directory: $rawPath"))
            }
        } catch (e: SecurityException) {
            return@Tool fmTextPart(fmErrEnvelope("permission_denied", e.message ?: "Permission denied"))
        }
        fmTextPart(buildJsonObject {
            put("path", dir.absolutePath)
            put("created", !alreadyExisted)
            // Readback: the path is a directory now. `created=false` is a
            // legitimate success (it already existed) and is reported, not hidden.
        }.withEffect(me.rerere.rikkahub.data.ai.tools.readbackEffect(dir.isDirectory, true)).toString())
    },
)

// ---------- file_info ----------

fun fileInfoTool(): Tool = Tool(
    name = "file_info",
    description = """
        Stat a single path. include_hash=true computes SHA-256 (slow for large files).
        Returns {path, exists, size_bytes?, modified_at_ms?, is_directory?, mime?, sha256?}.
    """.trimIndent().replace("\n", " ") + CONTENT_URI_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string") })
                put("include_hash", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("path"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val rawArg = obj["path"]?.jsonPrimitive?.contentOrNull
        if (ContentUriSafetyGuard.isContentUri(rawArg)) {
            return@Tool fileInfoContent(fmContext(), rawArg!!, obj)
        }
        val rawPath = rawArg?.let(AgentWorkspace::expand)
        PathSafetyGuard.check(rawPath)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        val file = File(rawPath!!)
        if (!file.exists()) {
            return@Tool fmTextPart(buildJsonObject {
                put("path", rawPath)
                put("exists", false)
            }.toString())
        }
        val includeHash = obj["include_hash"]?.jsonPrimitive?.booleanOrNull ?: false
        fmTextPart(buildJsonObject {
            put("path", file.absolutePath)
            put("exists", true)
            put("size_bytes", file.length())
            put("modified_at_ms", file.lastModified())
            put("is_directory", file.isDirectory)
            mimeFromExtension(file.name)?.let { put("mime", it) }
            if (includeHash && !file.isDirectory) {
                val sha256 = try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.inputStream().use { s ->
                        val buf = ByteArray(8192)
                        var n: Int
                        while (s.read(buf).also { n = it } >= 0) digest.update(buf, 0, n)
                    }
                    digest.digest().joinToString("") { "%02x".format(it) }
                } catch (_: Exception) { null }
                sha256?.let { put("sha256", it) }
            }
        }.toString())
    },
)

// ---------- find_files ----------

private const val FIND_VISIT_CAP = 10_000

fun findFilesTool(): Tool = Tool(
    name = "find_files",
    description = """
        Search for files by name substring or glob under a root directory.
        query is matched against the filename (not the full path). recursive defaults true.
        limit caps results (default 50, max 500). Visits at most 10,000 entries to avoid OOM.
        Returns same shape as list_files.
    """.trimIndent().replace("\n", " ") + CONTENT_URI_DESC,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("root", buildJsonObject { put("type", "string") })
                put("query", buildJsonObject { put("type", "string") })
                put("recursive", buildJsonObject { put("type", "boolean") })
                put("limit", buildJsonObject {
                    put("type", "integer"); put("minimum", 1); put("maximum", 500)
                })
            },
            required = listOf("root", "query"),
        )
    },
    execute = { input ->
        val obj = input.jsonObject
        val rawRootArg = obj["root"]?.jsonPrimitive?.contentOrNull
        if (ContentUriSafetyGuard.isContentUri(rawRootArg)) {
            return@Tool findFilesContent(fmContext(), rawRootArg!!, obj)
        }
        val rawRoot = rawRootArg?.let(AgentWorkspace::expand)
        PathSafetyGuard.check(rawRoot)?.let { v ->
            return@Tool fmTextPart(fmErrEnvelope(v.code, v.detail))
        }
        allFilesAccessGuard(rawRoot!!)?.let { return@Tool fmTextPart(it) }
        val rootDir = File(rawRoot)
        if (!rootDir.exists()) return@Tool fmTextPart(fmErrEnvelope("not_found", "Root does not exist: $rawRoot"))
        if (!rootDir.isDirectory) return@Tool fmTextPart(fmErrEnvelope("not_a_directory", "Root is not a directory."))

        val query = obj["query"]?.jsonPrimitive?.contentOrNull
            ?: return@Tool fmTextPart(fmErrEnvelope("missing_query", "query is required"))
        val recursive = obj["recursive"]?.jsonPrimitive?.booleanOrNull ?: true
        val limit = (obj["limit"]?.jsonPrimitive?.intOrNull ?: 50).coerceIn(1, 500)

        // Determine match mode: if query contains glob chars, use glob; otherwise substring
        val isGlob = query.contains('*') || query.contains('?')
        val patternRegex = if (isGlob) globToRegex(query) else null

        val collected = mutableListOf<File>()
        var visited = 0
        var truncated = false

        fun walk(d: File) {
            val entries = try { d.listFiles() ?: emptyArray() } catch (_: SecurityException) { emptyArray() }
            for (f in entries) {
                if (visited >= FIND_VISIT_CAP || collected.size >= limit) {
                    truncated = true
                    return
                }
                visited++
                val matches = if (patternRegex != null) patternRegex.matches(f.name)
                              else f.name.contains(query, ignoreCase = true)
                if (matches) collected.add(f)
                if (recursive && f.isDirectory) walk(f)
            }
        }
        walk(rootDir)

        fmTextPart(buildJsonObject {
            put("files", buildJsonArray { collected.forEach { add(fileEntryJson(it)) } })
            put("truncated", truncated)
        }.toString())
    },
)
