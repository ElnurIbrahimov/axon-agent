package me.rerere.rikkahub.data.sync

/**
 * UI-0.3 - "what changes" preview shown before a whole-archive restore is applied:
 * counts of what the archive contains vs what is new on this device. Built from
 * [BackupBrowser.inspect] so the preview and the browser agree on every number.
 */
data class RestorePreview(
    val createdAtEpochMs: Long,
    val hasDatabase: Boolean,
    val conversationsTotal: Int,
    val conversationsNew: Int,
    val assistantsTotal: Int,
    val assistantsNew: Int,
)

/** The backup browser's "Included" line. */
data class BrowseIncluded(val conversations: Int, val assistants: Int, val files: Boolean, val credentials: Boolean)

/**
 * The "Included" line counts what the browser read, the same source as its list (an older copy's
 * manifest says 0 chats while its database holds them); files and keys come from the manifest.
 * Null without a manifest.
 */
fun includedOf(info: BackupBrowser.ArchiveInfo): BrowseIncluded? = info.manifest?.let { manifest ->
    BrowseIncluded(
        conversations = info.conversations.size,
        assistants = info.assistants.size,
        files = manifest.includesFiles,
        credentials = manifest.includesCredentials,
    )
}

/** Pure projection of an inspected archive into the restore-preview counts. */
fun previewOf(info: BackupBrowser.ArchiveInfo): RestorePreview = RestorePreview(
    createdAtEpochMs = info.createdAtEpochMs,
    hasDatabase = info.hasDatabase,
    conversationsTotal = info.conversations.size,
    conversationsNew = info.conversations.count { !it.exists },
    assistantsTotal = info.assistants.size,
    assistantsNew = info.assistants.count { !it.exists },
)
