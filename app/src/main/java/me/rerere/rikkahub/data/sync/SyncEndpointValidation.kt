package me.rerere.rikkahub.data.sync

/** Maximum remote backup archives kept by the retention sweep on WebDAV and S3. */
internal const val MAX_REMOTE_BACKUPS = 5

/**
 * Sync endpoints must carry an explicit scheme: a bare "host/path" is neither valid http
 * nor https and used to produce confusing transport errors mid-upload. HTTP stays allowed
 * (self-hosted LAN servers) but syncs log a cleartext warning.
 */
internal fun validateSyncEndpoint(url: String): String? = when {
    url.isBlank() -> "Sync server URL is empty"
    !url.startsWith("http://") && !url.startsWith("https://") ->
        "Sync server URL must start with http:// or https://"
    else -> null
}
