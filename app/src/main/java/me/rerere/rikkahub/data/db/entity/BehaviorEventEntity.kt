package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** v63 - one mined say-do event; [dedupeKey] keeps a re-mined event from counting twice. */
@Entity(
    tableName = "behavior_event",
    indices = [
        Index(value = ["dedupe_key"], unique = true),
        Index(value = ["kind", "at_ms"]),
    ],
)
data class BehaviorEventEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "dedupe_key")
    val dedupeKey: String,
    @ColumnInfo(name = "kind")
    val kind: String,
    @ColumnInfo(name = "at_ms")
    val atMs: Long,
    @ColumnInfo(name = "source_conversation_id")
    val sourceConversationId: String? = null,
    @ColumnInfo(name = "chat_type")
    val chatType: String? = null,
    @ColumnInfo(name = "model_id")
    val modelId: String? = null,
    @ColumnInfo(name = "subject")
    val subject: String? = null,
    @ColumnInfo(name = "features_json")
    val featuresJson: String? = null,
    @ColumnInfo(name = "excerpt")
    val excerpt: String? = null,
)
