package me.rerere.rikkahub.utils

/**
 * Whether a stream another app shared to Axon may be opened and copied into a chat.
 *
 * Shared items are copied into files/upload/, which the web file route serves, the file tools
 * read without the credential deny list, and cloud sync uploads. A share of
 * `file:///data/user/0/<this app>/databases/…` or of this app's own FileProvider (backups hold
 * SSH secrets) was copied there too: a confused deputy reading Axon's private files for whoever
 * sent the intent. Only another app's `content://` provider is accepted. Android blocks
 * `file://` between apps since 7.0, so a real share never needs it.
 */
internal fun isSafeIncomingShareUri(raw: String, ownApplicationId: String): Boolean {
    // An unparseable share is simply refused (the caller logs every refusal).
    val uri = try {
        java.net.URI(raw)
    } catch (_: java.net.URISyntaxException) {
        return false
    }
    if (!uri.scheme.equals("content", ignoreCase = true)) return false
    val authority = uri.rawAuthority?.lowercase() ?: return false
    val own = ownApplicationId.lowercase()
    return authority != own && !authority.startsWith("$own.")
}
