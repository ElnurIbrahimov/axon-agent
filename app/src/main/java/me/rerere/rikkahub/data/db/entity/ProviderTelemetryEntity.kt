package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * SOTA round (v37) - one provider-attempt latency sample (TTFT / total / outcome).
 *
 * Local-only diagnostic data: pruned by DatabaseMaintenance after 90 days, never backed
 * up, never carries message content, never leaves the device.
 */
@Entity(indices = [Index(value = ["ts"])])
data class ProviderTelemetryEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    @ColumnInfo("ts")
    val ts: Long,
    @ColumnInfo("provider")
    val provider: String,
    @ColumnInfo("model")
    val model: String,
    @ColumnInfo("ttft_ms")
    val ttftMs: Long? = null,
    @ColumnInfo("total_ms")
    val totalMs: Long? = null,
    @ColumnInfo("outcome")
    val outcome: String,
    @ColumnInfo("error_kind")
    val errorKind: String? = null,
    @ColumnInfo("source")
    val source: String,
)
