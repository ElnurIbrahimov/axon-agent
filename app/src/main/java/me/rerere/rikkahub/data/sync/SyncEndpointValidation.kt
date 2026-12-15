package me.rerere.rikkahub.data.sync

import me.rerere.rikkahub.data.ai.net.hostIsBlockedLiteral
import me.rerere.rikkahub.data.ai.net.isIpLiteral
import me.rerere.rikkahub.data.ai.net.isLanName
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Maximum remote backup archives kept by the retention sweep on WebDAV and S3. */
internal const val MAX_REMOTE_BACKUPS = 5

/**
 * Sync endpoints must carry an explicit scheme: a bare "host/path" is neither valid http
 * nor https and used to produce confusing transport errors mid-upload. Plain http sends the
 * server login unprotected, so it is refused for a server on the internet; a server on his own
 * network ([isLanSyncHost]) keeps working as it is. Checked on every connection, so a saved
 * server that is refused fails each backup with this message (the off-phone note shows it too).
 */
internal fun validateSyncEndpoint(url: String): String? = when {
    url.isBlank() -> "Sync server URL is empty"
    url.startsWith("https://") -> null
    !url.startsWith("http://") -> "Sync server URL must start with http:// or https://"
    !isLanSyncHost(url) ->
        "Plain http:// is refused for a server on the internet: your server login would travel " +
            "unprotected. Change this server's address to https:// in its WebDAV or S3 settings on the Backup page."
    else -> null
}

/** A server on the internet reached over plain http: Axon does not connect to it, and its settings say so. */
internal fun isPublicHttpSyncEndpoint(url: String): Boolean = url.startsWith("http://") && !isLanSyncHost(url)

/**
 * Whether an http:// sync URL points into his own network: a private, link-local or loopback
 * address, or a name only a local network answers (`.local`, `.lan`, a single label). A public
 * name that happens to resolve to a private address does not count; his IP address does.
 */
internal fun isLanSyncHost(url: String): Boolean {
    val host = url.toHttpUrlOrNull()?.host ?: return false
    return if (isIpLiteral(host)) hostIsBlockedLiteral(host) else isLanName(host)
}
