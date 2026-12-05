package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// Every conversation list query is "WHERE assistant_id = ? ORDER BY is_pinned DESC, update_at
// DESC", and the unfiltered list is the same minus the WHERE, so the two composites below cover
// both without a sort step. SQLite walks an ASC index backwards for an all-DESC ORDER BY, so no
// per-column direction is needed.
@Entity(
    indices = [
        Index(value = ["assistant_id", "is_pinned", "update_at"]),
        Index(value = ["is_pinned", "update_at"]),
        // Folder / unfiled paging reads
        // `WHERE folder_id = ? ORDER BY is_pinned, update_at` and scanned the whole table
        // without this. Added via Migration_46_47.
        Index(value = ["folder_id"]),
        // Global recency reads (`ORDER BY update_at DESC` across all
        // assistants: Life Timeline, recentRewrite scan, default chat order) scanned +
        // temp-sorted the whole table without a leading update_at index. Hand-written
        // Migration_48_49 mirrors this exact index.
        Index(value = ["update_at"]),
    ]
)
data class ConversationEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("assistant_id", defaultValue = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
    val assistantId: String,
    @ColumnInfo("title")
    val title: String,
    @ColumnInfo("nodes")
    val nodes: String,
    @ColumnInfo("create_at")
    val createAt: Long,
    @ColumnInfo("update_at")
    val updateAt: Long,
    @ColumnInfo("suggestions", defaultValue = "[]")
    val chatSuggestions: String,
    @ColumnInfo("is_pinned", defaultValue = "0")
    val isPinned: Boolean,
    // Ephemeral (incognito) conversation: persisted locally, excluded
    // from every fan-out surface (extraction, drafts, notifications, backups).
    @ColumnInfo("is_ephemeral", defaultValue = "0")
    val isEphemeral: Boolean = false,
    @ColumnInfo("custom_system_prompt", defaultValue = "")
    val customSystemPrompt: String = "",
    @ColumnInfo("mode_injection_ids", defaultValue = "[]")
    val modeInjectionIds: String = "[]",
    @ColumnInfo("lorebook_ids", defaultValue = "[]")
    val lorebookIds: String = "[]",
    @ColumnInfo("workspace_cwd", defaultValue = "")
    val workspaceCwd: String = "",
    @ColumnInfo("folder_id", defaultValue = "")
    val folderId: String = "",
    @ColumnInfo("chat_model_id", defaultValue = "")
    val chatModelId: String = "",
    /** SOTA round (v37) - per-conversation memory override: "" = inherit the assistant's
     *  enableMemory, "1"/"0" = pinned for this conversation only. */
    @ColumnInfo("memory_enabled", defaultValue = "")
    val memoryEnabled: String = "",
    @ColumnInfo("wallpaper", defaultValue = "")
    val wallpaper: String = "",
    // audit/rooms (P1) - group membership. `participants` is a JSON array of assistant ids
    // (empty = 1:1); `room_mode` is RoomMode.wire; `room_host_id` empty means assistant_id.
    @ColumnInfo("participants", defaultValue = "[]")
    val participants: String = "[]",
    @ColumnInfo("room_mode", defaultValue = "")
    val roomMode: String = "",
    @ColumnInfo("room_host_id", defaultValue = "")
    val roomHostId: String = "",
    /** When the last reply finished (epoch ms); 0 = never recorded. */
    @ColumnInfo("reply_done_at", defaultValue = "0")
    val replyDoneAt: Long = 0,
    /** When the chat was last opened (epoch ms); 0 = never recorded. */
    @ColumnInfo("last_read_at", defaultValue = "0")
    val lastReadAt: Long = 0,
    /** v59 - a room's own settings as JSON (RoomConfig): voices, per-room models, budget, spend. */
    @ColumnInfo("room_config", defaultValue = "{}")
    val roomConfig: String = "{}",
)
