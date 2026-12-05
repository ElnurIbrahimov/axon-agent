package me.rerere.rikkahub.data.provider

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import java.io.FileNotFoundException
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
 */
class GuardedFileProvider : FileProvider() {

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (CredentialPaths.isDeniedRelativePath(uri.path.orEmpty())) {
            throw FileNotFoundException("credential store")
        }
        return super.openFile(uri, mode) ?: throw FileNotFoundException("no descriptor")
    }
}
