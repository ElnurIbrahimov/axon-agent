package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/** v63 - a built self-model text per scope; [inputsHash] says when it needs a rebuild. */
@Entity(tableName = "self_model")
data class SelfModelEntity(
    @PrimaryKey
    @ColumnInfo(name = "scope")
    val scope: String,
    @ColumnInfo(name = "text")
    val text: String,
    @ColumnInfo(name = "inputs_hash")
    val inputsHash: String,
    @ColumnInfo(name = "built_at")
    val builtAt: Long,
    @ColumnInfo(name = "lessons_json")
    val lessonsJson: String? = null,
)
