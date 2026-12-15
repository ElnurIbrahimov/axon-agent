package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "message_node",
    foreignKeys = [
        ForeignKey(
            entity = ConversationEntity::class,
            parentColumns = ["id"],
            childColumns = ["conversation_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index("conversation_id"),
        // Paged node loads sort by node_index within a conversation.
        Index(value = ["conversation_id", "node_index"]),
        // Stashed versions load apart from the shown chat.
        Index(value = ["conversation_id", "branch_owner"]),
        // "Waiting on you" reads only the flagged rows, never the whole table.
        Index("has_pending_tool"),
    ]
)
data class MessageNodeEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("conversation_id")
    val conversationId: String,
    @ColumnInfo("node_index")
    val nodeIndex: Int,
    @ColumnInfo("messages")
    val messages: String,  // JSON serialized List<UIMessage>
    @ColumnInfo("select_index")
    val selectIndex: Int,
    /** The version (message id) whose stashed later messages this row is; null = shown in the chat. */
    @ColumnInfo("branch_owner")
    val branchOwner: String? = null,
    /** Every version of this node owns its later messages (set by an edit or a regenerate). */
    @ColumnInfo("branched", defaultValue = "0")
    val branched: Boolean = false,
    /**
     * [messages] hold a tool call still waiting on him (the serialized Pending state). Derived
     * from [messages] whenever a row is built, so every write keeps it in step.
     */
    @ColumnInfo("has_pending_tool", defaultValue = "0")
    val hasPendingTool: Boolean = messages.contains(me.rerere.rikkahub.service.PENDING_TOOL_JSON_MARKER),
)
