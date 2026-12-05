package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

// v63 - the private day logs. All four tables are emptied in backup archives
// (DatabaseBackup.PRIVATE_LOG_TABLES); only the live database keeps them.

/** One app's foreground time on one day. */
@Entity(tableName = "app_usage_day", primaryKeys = ["day", "package"])
data class AppUsageDayEntity(
    @ColumnInfo(name = "day")
    val day: String,
    @ColumnInfo(name = "package")
    val packageName: String,
    @ColumnInfo(name = "foreground_ms")
    val foregroundMs: Long,
    @ColumnInfo(name = "launches")
    val launches: Int,
    @ColumnInfo(name = "first_at")
    val firstAt: Long? = null,
    @ColumnInfo(name = "last_at")
    val lastAt: Long? = null,
)

/** One stay at a place. Visits only, never a GPS trail. */
@Entity(
    tableName = "place_visit",
    indices = [Index(value = ["day"]), Index(value = ["place_key"])],
)
data class PlaceVisitEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "id")
    val id: Long = 0,
    @ColumnInfo(name = "day")
    val day: String,
    /** lat/lng rounded to 3 decimals (about 110 m). */
    @ColumnInfo(name = "place_key")
    val placeKey: String,
    @ColumnInfo(name = "label")
    val label: String? = null,
    @ColumnInfo(name = "arrived_at")
    val arrivedAt: Long,
    @ColumnInfo(name = "left_at")
    val leftAt: Long? = null,
    /** fused / geofence. */
    @ColumnInfo(name = "source")
    val source: String,
)

/** A place seen before, with the owner's name for it when he gave one. */
@Entity(tableName = "known_place")
data class KnownPlaceEntity(
    @PrimaryKey
    @ColumnInfo(name = "place_key")
    val placeKey: String,
    @ColumnInfo(name = "label")
    val label: String? = null,
    @ColumnInfo(name = "named_by_owner", defaultValue = "0")
    val namedByOwner: Boolean = false,
    @ColumnInfo(name = "lat")
    val lat: Double,
    @ColumnInfo(name = "lng")
    val lng: Double,
    @ColumnInfo(name = "visits", defaultValue = "0")
    val visits: Int = 0,
    @ColumnInfo(name = "last_seen_at")
    val lastSeenAt: Long? = null,
)

/** How many minutes of a day one log channel actually saw, so gaps are not read as "nothing happened". */
@Entity(tableName = "observation_coverage", primaryKeys = ["day", "channel"])
data class ObservationCoverageEntity(
    @ColumnInfo(name = "day")
    val day: String,
    @ColumnInfo(name = "channel")
    val channel: String,
    @ColumnInfo(name = "covered_minutes")
    val coveredMinutes: Int,
    @ColumnInfo(name = "gap_note")
    val gapNote: String? = null,
)
