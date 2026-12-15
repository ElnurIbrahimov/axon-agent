package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * A chat he deleted, kept 30 days in "Recently deleted". The conversation row itself is deleted
 * as before; this is a parked copy of its header, and [ChatBinNodeEntity] holds every node row
 * (shown and stashed), so no reader of the live tables needs a deleted filter.
 */
@Entity(tableName = "chat_bin", indices = [Index("deleted_at")])
data class ChatBinEntity(
    @PrimaryKey @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("assistant_id") val assistantId: String,
    @ColumnInfo("assistant_name") val assistantName: String,
    @ColumnInfo("title") val title: String,
    @ColumnInfo("message_count") val messageCount: Int,
    /** The Conversation without its nodes, as JSON. */
    @ColumnInfo("conversation_json") val conversationJson: String,
    /** JSON list of its local files; deleted for good with the entry. */
    @ColumnInfo("file_urls") val fileUrls: String,
    @ColumnInfo("deleted_at") val deletedAt: Long,
    /** [ChatBinReason] wire value. */
    @ColumnInfo("reason") val reason: String,
)

/**
 * A binned chat's message_node row, column for column, except has_pending_tool: that one is
 * worked out again from the messages when the row goes back.
 */
@Entity(tableName = "chat_bin_node", indices = [Index("conversation_id")])
data class ChatBinNodeEntity(
    @PrimaryKey val id: String,
    @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("node_index") val nodeIndex: Int,
    @ColumnInfo("messages") val messages: String,
    @ColumnInfo("select_index") val selectIndex: Int,
    @ColumnInfo("branch_owner") val branchOwner: String? = null,
    @ColumnInfo("branched", defaultValue = "0") val branched: Boolean = false,
)

/**
 * A binned chat's side row from another table (a saved artifact, a research report, a video
 * task, a star, the compaction summary, the Telegram binding), kept with its entry as the row's
 * columns in JSON. The live table loses the row at the delete, so no reader there needs a
 * deleted filter; a restore puts it back, and the row goes for good with the entry.
 */
@Entity(tableName = "chat_bin_link", indices = [Index("conversation_id")])
data class ChatBinLinkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** The bin entry it belongs to. */
    @ColumnInfo("conversation_id") val conversationId: String,
    @ColumnInfo("table_name") val tableName: String,
    /** Column name to value, as SQLite stored it. */
    @ColumnInfo("row_json") val rowJson: String,
)

/** Why a chat went to the bin (shown next to it in "Recently deleted"). */
enum class ChatBinReason(val wire: String) {
    DELETED("deleted"),
    ASSISTANT_DELETED("assistant_deleted"),
    ;

    companion object {
        fun of(wire: String) = entries.firstOrNull { it.wire == wire } ?: DELETED
    }
}

/** One row of the "Recently deleted" list. */
data class ChatBinListRow(
    val conversationId: String,
    val assistantId: String,
    val assistantName: String,
    val title: String,
    val messageCount: Int,
    val deletedAt: Long,
    val reason: String,
)
