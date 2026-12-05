package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** v63 - one hidden forecast about a day, scored (Brier) once the day is over. */
@Entity(
    tableName = "forecast",
    indices = [Index(value = ["target_day"]), Index(value = ["area", "status"])],
)
data class ForecastEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "made_at")
    val madeAt: Long,
    @ColumnInfo(name = "target_day")
    val targetDay: String,
    @ColumnInfo(name = "area")
    val area: String,
    @ColumnInfo(name = "type")
    val type: String,
    @ColumnInfo(name = "params_json")
    val paramsJson: String,
    @ColumnInfo(name = "statement")
    val statement: String,
    @ColumnInfo(name = "probability")
    val probability: Double,
    @ColumnInfo(name = "baseline")
    val baseline: Double? = null,
    @ColumnInfo(name = "based_on")
    val basedOn: String? = null,
    /** open / hit / miss / abstained / invalid. */
    @ColumnInfo(name = "status")
    val status: String,
    @ColumnInfo(name = "outcome")
    val outcome: Double? = null,
    @ColumnInfo(name = "brier")
    val brier: Double? = null,
    @ColumnInfo(name = "scored_at")
    val scoredAt: Long? = null,
    @ColumnInfo(name = "evidence_note")
    val evidenceNote: String? = null,
    @ColumnInfo(name = "model_id")
    val modelId: String? = null,
)
