package me.rerere.rikkahub.data.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Zip entry name for the archive manifest written by [BackupManager.createBackup]. */
const val BACKUP_MANIFEST_ENTRY = "manifest.json"

/** One conversation listed inside a backup, enough for the restore browser to render a row. */
@Serializable
data class BackupConversationRef(
    val id: String,
    val title: String = "",
    val assistantId: String = "",
    val updateAt: Long = 0L,
    val messageCount: Int = 0,
)

/**
 * Archive manifest. Written by the exporting app so the restore browser can list contents
 * without extracting the database; older archives simply have no manifest entry and the
 * browser falls back to reading the staged database.
 */
@Serializable
data class BackupManifest(
    val formatVersion: Int = 1,
    val createdAtEpochMs: Long = 0L,
    val appVersion: String = "",
    val includesDatabase: Boolean = false,
    val includesFiles: Boolean = false,
    val includesWorkspace: Boolean = false,
    val includesCredentials: Boolean = false,
    val conversationCount: Int = 0,
    val assistantCount: Int = 0,
    val conversations: List<BackupConversationRef> = emptyList(),
    /** Files left out because restore would refuse their names (e.g. a backslash). */
    val skippedFiles: List<String> = emptyList(),
)

/** Decodes a manifest; returns null for missing/garbage payloads (callers fall back). */
internal fun decodeBackupManifest(json: Json, bytes: ByteArray): BackupManifest? =
    runCatching { json.decodeFromString<BackupManifest>(bytes.decodeToString()) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()

/**
 * A backup whose database was written by a newer app build. Thrown
 * by [BackupManager.stageRestore] BEFORE Room opens the staged copy, so the user sees a real
 * explanation ("update Axon Agent") instead of Room's raw downgrade exception text.
 */
class NewerBackupSchemaException(
    val backupSchemaVersion: Int,
    val backupAppVersion: String?,
) : IllegalStateException(
    buildString {
        append("This backup was created by a newer version of Axon Agent")
        if (!backupAppVersion.isNullOrBlank()) append(" (app ").append(backupAppVersion).append(')')
        append(" and uses database schema v").append(backupSchemaVersion)
        append("; this app supports up to v")
        append(me.rerere.rikkahub.data.db.DATABASE_SCHEMA_VERSION)
        append(". Update Axon Agent, then restore the backup again.")
    },
)
