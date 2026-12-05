package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * v65 - an approval he pinned on something he owns (a scheduled job), so it may act while he
 * is away. [mac] is an HMAC over the other fields with a key that never leaves the phone, so a
 * restored or planted row fails the check.
 */
@Entity(tableName = "pinned_grants")
data class PinnedGrantEntity(
    @PrimaryKey val id: String,
    /** "job" for a scheduled job. */
    @ColumnInfo("owner_kind") val ownerKind: String,
    @ColumnInfo("owner_id") val ownerId: String,
    /** "exact" (one exact call) or "read" (a personal read). */
    @ColumnInfo("kind") val kind: String,
    @ColumnInfo("tool") val tool: String,
    /** The exact call's canonical arguments; null for a read pin. */
    @ColumnInfo("args_canonical") val argsCanonical: String? = null,
    /** The owner's content hash when pinned; any edit changes it and voids the pin. */
    @ColumnInfo("content_hash") val contentHash: String,
    @ColumnInfo("created_at_ms") val createdAtMs: Long,
    @ColumnInfo("mac") val mac: String,
)

/**
 * v65 - a posted notification, kept 3 days so the history survives a restart. Never in a
 * backup archive (DatabaseBackup.PRIVATE_LOG_TABLES).
 */
@Entity(tableName = "notification_history", indices = [Index("post_time_ms"), Index("key")])
data class NotificationHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo("key") val key: String,
    @ColumnInfo("package_name") val packageName: String,
    @ColumnInfo("label") val label: String,
    @ColumnInfo("title") val title: String,
    @ColumnInfo("text") val text: String,
    @ColumnInfo("sub_text") val subText: String,
    @ColumnInfo("post_time_ms") val postTimeMs: Long,
    /** JSON array of the action buttons' titles. */
    @ColumnInfo("action_titles") val actionTitles: String,
)

/** v65 - one paid media call (image, video, music), counted per day for the spending view and cap. */
@Entity(tableName = "media_ledger", indices = [Index("day")])
data class MediaLedgerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo("conversation_id") val conversationId: String? = null,
    @ColumnInfo("kind") val kind: String,
    @ColumnInfo("service") val service: String,
    @ColumnInfo("count") val count: Int,
    /** Local day, yyyy-MM-dd. */
    @ColumnInfo("day") val day: String,
    @ColumnInfo("at_ms") val atMs: Long,
)
