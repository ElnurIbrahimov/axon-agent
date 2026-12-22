package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Phase 25 — bridges the file-manager tools to `content://` URIs from any DocumentsProvider
 * (USB / SD / Downloads / Drive / Dropbox / OneDrive / share-intent MediaStore reads).
 *
 * Security model: the OS-level SAF tree-grant is the gate. [ContentUriSafetyGuard] does
 * structural validation ONLY — no authority allowlist. Access is attempted via the
 * tree-grant path first; on `SecurityException` it falls through to direct-URI access
 * (which is how MediaStore share-intent URIs and LLM-passed URIs with their own grant flag
 * work).
 */
object ContentUriSafetyGuard {

    data class Violation(val code: String, val detail: String)

    /** True when [raw] is a content:// URI (the routing trigger for file-manager tools). */
    fun isContentUri(raw: String?): Boolean = raw != null && raw.startsWith("content://")

    /**
     * Structural validation: non-empty `content://` scheme, non-empty authority, non-empty
     * path. Returns null when ok, a [Violation] otherwise. Deliberately NO authority
     * allowlist — the OS grant model is the security boundary.
     *
     * Pure string parsing (no `android.net.Uri`) so it is unit-testable on the JVM.
     */
    fun check(raw: String?): Violation? {
        if (raw.isNullOrBlank()) {
            return Violation("path_blocked", "content URI must not be empty.")
        }
        if (!raw.startsWith("content://")) {
            return Violation("path_blocked", "URI scheme must be content://.")
        }
        val afterScheme = raw.removePrefix("content://")
        val slash = afterScheme.indexOf('/')
        val authority = if (slash < 0) afterScheme else afterScheme.substring(0, slash)
        if (authority.isBlank()) {
            return Violation("path_blocked", "content URI has no authority.")
        }
        val path = if (slash < 0) "" else afterScheme.substring(slash)
        if (path.isBlank() || path == "/") {
            return Violation("path_blocked", "content URI has no path.")
        }
        return null
    }

    /**
     * The app's own FileProvider authority — `<applicationId>.fileprovider` per the
     * manifest; kept next to the guard so every content:// consumer can compose it.
     */
    val OWN_FILE_PROVIDER_AUTHORITY: String = "${me.rerere.rikkahub.BuildConfig.APPLICATION_ID}.fileprovider"

    /** The app's own documents provider (WorkspaceDocumentsProvider): every workspace's files folder. */
    val OWN_DOCUMENTS_AUTHORITY: String = "${me.rerere.rikkahub.BuildConfig.APPLICATION_ID}.documents"

    /** Where the app's own FileProvider serves each root from (res/xml/file_paths.xml). */
    @android.annotation.SuppressLint("SdCardPath")
    private fun ownProviderRoot(root: String): String? {
        val appId = me.rerere.rikkahub.BuildConfig.APPLICATION_ID
        val app = "/data/user/0/$appId"
        return when (root) {
            "upload" -> "$app/files"
            "cache" -> "$app/cache"
            "photos" -> "$app/cache/photos"
            "recordings" -> "$app/cache/recordings"
            "external" -> "/storage/emulated/0"
            "external_files" -> "/storage/emulated/0/Android/data/$appId/files"
            else -> null
        }
    }

    /** Percent-decoded as android.net.Uri does it ('+' stays '+'); null when an escape is broken. */
    private fun decode(part: String): String? = try {
        java.net.URLDecoder.decode(part.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        null
    }

    /**
     * [raw]'s authority and its still encoded path (without the leading '/'), split where Android
     * splits them: the authority ends at the first '/' or '\', the path at '?' or '#'. Android also
     * decodes the authority and drops a "user@" in front of it before it looks the provider up.
     */
    private fun split(raw: String?): Pair<String, String>? {
        if (raw == null || !raw.startsWith("content://")) return null
        val body = raw.removePrefix("content://").takeWhile { it != '?' && it != '#' }
        val authority = body.takeWhile { it != '/' && it != '\\' }
        return (decode(authority) ?: authority).substringAfterLast('@') to body.drop(authority.length + 1)
    }

    /**
     * The real path behind an address of the app's own FileProvider, or null when [raw] is not one
     * or names a root the provider does not serve. The provider splits the root off at the first
     * '/' of the encoded path and decodes both parts, so this does too.
     */
    fun ownProviderPath(raw: String?, ownAuthority: String = OWN_FILE_PROVIDER_AUTHORITY): String? {
        val (authority, path) = split(raw) ?: return null
        if (!authority.equals(ownAuthority, ignoreCase = true)) return null
        val base = decode(path.substringBefore('/'))?.let { ownProviderRoot(it) } ?: return null
        val file = decode(path.substringAfter('/', "")) ?: return null
        return "$base/$file"
    }

    /**
     * The path rules for an address of the app's own providers. Same-UID access bypasses URI
     * grants, so `content://<pkg>.fileprovider/upload/...` reaches the whole sandbox. The address
     * becomes the real path behind it and passes the guard its normal spelling passes:
     * [PathSafetyGuard.checkWrite] when the tool [write]s, moves away, deletes or extracts into it,
     * [PathSafetyGuard.check] when it only reads. The credential list runs first, on the decoded
     * address itself. The app's own documents provider is never written through: its files have a
     * workspace path and their own tools.
     *
     * Pure string logic up to [PathSafetyGuard.canonicalize], so it is unit-testable on the JVM.
     */
    fun checkOwnProvider(raw: String?, ownAuthority: String, write: Boolean): Violation? {
        val (authority, path) = split(raw) ?: return null
        if (write && authority.equals(OWN_DOCUMENTS_AUTHORITY, ignoreCase = true)) {
            return Violation(
                "path_protected",
                "Workspace files are not changed through this address; use the workspace path with the " +
                    "workspace tools (workspace_write_file, workspace_edit_file, workspace_shell).",
            )
        }
        if (!authority.equals(ownAuthority, ignoreCase = true)) return null
        if (me.rerere.rikkahub.data.files.CredentialPaths.isDeniedRelativePath(decode(path).orEmpty())) {
            return Violation(
                "path_blocked",
                "App credential stores and databases cannot be accessed by file tools.",
            )
        }
        val file = ownProviderPath(raw, ownAuthority)
            ?: return Violation("path_blocked", "The app serves no file at this address. Use the file's normal path.")
        return (if (write) PathSafetyGuard.checkWrite(file) else PathSafetyGuard.check(file))
            ?.let { Violation(it.code, it.detail) }
    }

    /** [PathSafetyGuard.checkDeleteFloor] for one of the app's own addresses; null for any other. */
    fun checkOwnDeleteFloor(raw: String, moveSource: Boolean = false): PathSafetyGuard.Violation? =
        ownProviderPath(raw)?.let { PathSafetyGuard.checkDeleteFloor(it, moveSource = moveSource) }
}

/**
 * Resolves a `content://` URI to a [DocumentFile] for read / write / list operations and
 * exposes stream-copy primitives the file tools + archive tools share.
 */
object ContentUriResolver {

    /** True if the OS holds a persisted tree-URI permission covering [uri]. */
    private fun hasTreeGrant(context: Context, uri: Uri): Boolean = runCatching {
        val target = uri.toString()
        context.contentResolver.persistedUriPermissions.any { perm ->
            val held = perm.uri.toString()
            target == held || target.startsWith(held)
        }
    }.getOrDefault(false)

    /**
     * Resolve [raw] to a [DocumentFile]. Tries the tree-grant path first (covers
     * SAF-granted USB / SD / Downloads / cloud trees), then falls through to
     * `DocumentFile.fromSingleUri` for MediaStore / share-intent / self-granted URIs.
     * Returns null when neither path can reach it.
     */
    fun resolve(context: Context, raw: String): DocumentFile? {
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
        // Tree-document URIs (granted trees + their children).
        val asTree = runCatching {
            if (hasTreeGrant(context, uri)) DocumentFile.fromTreeUri(context, uri) else null
        }.getOrNull()
        if (asTree != null && asTree.exists()) return asTree
        // Single-document URIs (MediaStore share intents, LLM-passed self-granted URIs).
        return runCatching { DocumentFile.fromSingleUri(context, uri) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
    }

    /** Open an InputStream for a content:// URI. Throws SecurityException when ungranted. */
    fun openInput(context: Context, raw: String) =
        context.contentResolver.openInputStream(Uri.parse(raw))

    /**
     * Open an OutputStream for a content:// URI. Throws SecurityException when ungranted. Mode
     * "wt": on many providers (Android 10+) plain "w" does not truncate, so a shorter write left
     * the old tail behind. "w" only when the provider does not support "wt".
     */
    fun openOutput(context: Context, raw: String): java.io.OutputStream? {
        val uri = Uri.parse(raw)
        return try {
            context.contentResolver.openOutputStream(uri, "wt")
        } catch (_: IllegalArgumentException) {
            context.contentResolver.openOutputStream(uri, "w")
        } catch (_: UnsupportedOperationException) {
            context.contentResolver.openOutputStream(uri, "w")
        }
    }

    /**
     * The provider's own answer that [raw] is missing (no row) or holds 0 bytes. False for any
     * other answer: a size above 0, no size, no cursor, or an error. Never guesses "empty".
     */
    fun providerSaysEmpty(context: Context, raw: String): Boolean =
        runCatching { sizeIsZeroOrMissing(context, raw.toUri()) }
            .onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }
            .getOrDefault(false)

    private fun sizeIsZeroOrMissing(context: Context, uri: Uri): Boolean {
        val cursor = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
            ?: return false
        cursor.use { c ->
            if (!c.moveToFirst()) return true
            val column = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
            return column >= 0 && !c.isNull(column) && c.getLong(column) == 0L
        }
    }

    /**
     * Standard "directory not granted" error envelope JSON for a content:// URI the
     * resolver couldn't reach. [raw] is the offending URI.
     */
    fun notGrantedEnvelope(raw: String): String {
        val authority = authorityOf(raw) ?: "unknown"
        return buildJsonObject {
            put("error", "directory_not_granted")
            put("detail", "call grant_directory_access first")
            put("authority", authority)
        }.toString()
    }

    /** Extract the authority from a content:// URI by pure string parsing (JVM-safe). */
    internal fun authorityOf(raw: String): String? {
        if (!raw.startsWith("content://")) return null
        val afterScheme = raw.removePrefix("content://")
        val slash = afterScheme.indexOf('/')
        val authority = if (slash < 0) afterScheme else afterScheme.substring(0, slash)
        return authority.ifBlank { null }
    }
}
