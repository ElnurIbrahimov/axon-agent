package me.rerere.rikkahub.utils

import androidx.core.net.toUri

/**
 * Whether a stream another app shared to Axon may be opened and copied into a chat.
 *
 * Shared items are copied into files/upload/, which the web file route serves, the file tools
 * read without the credential deny list, and cloud sync uploads. A share of
 * `file:///data/user/0/<this app>/databases/…` or of this app's own FileProvider (backups hold
 * SSH secrets) was copied there too: a confused deputy reading Axon's private files for whoever
 * sent the intent. Only another app's `content://` provider is accepted. Android blocks
 * `file://` between apps since 7.0, so a real share never needs it.
 *
 * The address is read the way ContentResolver reads it ([android.net.Uri], decoded authority).
 * An authority with a user id in front (`content://0@<this app>.fileprovider/…`) is refused
 * outright: Android opens it as that user's provider of the same name, so it reached Axon's
 * own FileProvider while a plain string compare saw "another app".
 */
internal fun isSafeIncomingShareUri(raw: String, ownApplicationId: String): Boolean {
    // Uri.parse never throws; an address it cannot read has no content scheme or no authority and
    // is refused below (the caller logs every refusal).
    val uri = raw.toUri()
    if (!uri.scheme.equals("content", ignoreCase = true)) return false
    val authority = uri.authority?.lowercase()?.takeIf { it.isNotBlank() } ?: return false
    if ('@' in authority) return false
    val own = ownApplicationId.lowercase()
    return authority != own && !authority.startsWith("$own.")
}
