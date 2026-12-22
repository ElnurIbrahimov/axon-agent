package me.rerere.rikkahub.data.provider

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import java.io.FileNotFoundException
import me.rerere.rikkahub.data.ai.tools.local.ContentUriSafetyGuard
import me.rerere.rikkahub.data.ai.tools.local.PathSafetyGuard
import me.rerere.rikkahub.data.files.CredentialPaths

/**
 * 2026-10-11 security round (P3-3) - the app's FileProvider deliberately serves the
 * filesDir root by name (OpenFileTool shares arbitrary sandbox files by design), which
 * left the credential stores one mis-shared URI away from exposure. This subclass denies
 * reads/writes of every path [CredentialPaths] already denies to the other surfaces (web
 * file route, content resolver, agent file tools), at the single point every content://
 * access must pass: [openFile].
 *
 * The provider URI path carries the configured root name plus the relative path (e.g.
 * `/upload/datastore/settings.preferences_pb`); [CredentialPaths.isDeniedRelativePath]
 * matches segments at any depth, so vetting the path covers every root without resolving
 * the file. Deny semantics stay shared with the other surfaces on purpose - one list.
 *
 * It is also the last line for files that load into later prompts (skills, staged Forge skills, a
 * workspace's AGENTS.md and Linux root): readable here, never opened for writing or deleted, by the
 * same [PathSafetyGuard.checkWrite] every file tool asks before it gets this far.
 */
class GuardedFileProvider : FileProvider() {

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (CredentialPaths.isDeniedRelativePath(uri.path.orEmpty())) {
            throw FileNotFoundException("credential store")
        }
        if ('w' in mode) writeRefusal(uri.toString())?.let { throw FileNotFoundException(it) }
        return super.openFile(uri, mode) ?: throw FileNotFoundException("no descriptor")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        writeRefusal(uri.toString())?.let { throw SecurityException(it) }
        return super.delete(uri, selection, selectionArgs)
    }

    internal companion object {
        /** Why [address] may not be changed through this provider; null when it may. */
        fun writeRefusal(address: String): String? {
            val path = ContentUriSafetyGuard.ownProviderPath(address) ?: return "The app serves no file at this address."
            return PathSafetyGuard.checkWrite(path)?.detail
        }
    }
}
