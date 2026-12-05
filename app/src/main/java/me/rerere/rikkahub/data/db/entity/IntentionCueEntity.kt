package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** v63 - the cue that should bring a commitment back to mind (one per commitment). */
@Entity(
    tableName = "intention_cue",
    indices = [Index(value = ["state"])],
)
data class IntentionCueEntity(
    @PrimaryKey
    @ColumnInfo(name = "commitment_id")
    val commitmentId: String,
    @ColumnInfo(name = "cue_type")
    val cueType: String,
    @ColumnInfo(name = "cue_json")
    val cueJson: String,
    @ColumnInfo(name = "state")
    val state: String,
    /** explicit / implicit / tool. */
    @ColumnInfo(name = "origin")
    val origin: String,
    @ColumnInfo(name = "armed_at")
    val armedAt: Long? = null,
    @ColumnInfo(name = "fired_at")
    val firedAt: Long? = null,
    @ColumnInfo(name = "fire_count", defaultValue = "0")
    val fireCount: Int = 0,
    @ColumnInfo(name = "last_exposure_at")
    val lastExposureAt: Long? = null,
    @ColumnInfo(name = "exposures", defaultValue = "0")
    val exposures: Int = 0,
    @ColumnInfo(name = "expires_at")
    val expiresAt: Long? = null,
    @ColumnInfo(name = "meta_json")
    val metaJson: String? = null,
    @ColumnInfo(name = "created_at")
    val createdAt: Long,
    @ColumnInfo(name = "updated_at")
    val updatedAt: Long,
)
