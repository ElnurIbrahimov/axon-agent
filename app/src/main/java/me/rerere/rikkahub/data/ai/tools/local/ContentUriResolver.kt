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

    /**
     * own-FileProvider credential guard. The app's own FileProvider
     * (res/xml/file_paths.xml) serves the app sandbox, and same-UID access bypasses URI
     * grants, so a tool-fed URI such as `content://<pkg>.fileprovider/upload/datastore/x`
     * can reach files that the file:// branch of the path guard refuses. Applies the
     * shared credential deny-list (CredentialPaths) to the decoded relative path.
     *
     * Pure string logic (URLDecoder is JVM) so it is unit-testable on the JVM.
     */
    fun checkOwnProvider(raw: String?, ownAuthority: String): Violation? {
        if (raw.isNullOrBlank() || !raw.startsWith("content://")) return null
        val afterScheme = raw.removePrefix("content://")
        val slash = afterScheme.indexOf('/')
        val authority = if (slash < 0) afterScheme else afterScheme.substring(0, slash)
        if (!authority.equals(ownAuthority, ignoreCase = true)) return null
        val pathPart = if (slash < 0) "" else afterScheme.substring(slash + 1)
        if (pathPart.isBlank()) return null
        // FileProvider percent-encodes path segments; decode before matching so an
        // encoded segment cannot slip past the deny-list.
        val decoded = runCatching { java.net.URLDecoder.decode(pathPart, "UTF-8") }.getOrDefault(pathPart)
        return if (me.rerere.rikkahub.data.files.CredentialPaths.isDeniedRelativePath(decoded)) {
            Violation(
                "path_blocked",
                "App credential stores and databases cannot be accessed by file tools.",
            )
        } else {
            null
        }
    }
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
