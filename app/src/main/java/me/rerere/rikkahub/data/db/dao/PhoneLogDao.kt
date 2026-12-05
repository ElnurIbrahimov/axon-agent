package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import me.rerere.rikkahub.data.db.entity.AppUsageDayEntity
import me.rerere.rikkahub.data.db.entity.KnownPlaceEntity
import me.rerere.rikkahub.data.db.entity.ObservationCoverageEntity
import me.rerere.rikkahub.data.db.entity.PlaceVisitEntity

/** v63 - the private day logs (app usage, place visits, known places, coverage). Days are yyyy-MM-dd. */
@Dao
interface PhoneLogDao {

    // app_usage_day

    @Upsert
    suspend fun upsertUsage(row: AppUsageDayEntity)

    @Query("SELECT * FROM app_usage_day WHERE day = :day AND package = :packageName")
    suspend fun getUsage(day: String, packageName: String): AppUsageDayEntity?

    @Query("SELECT * FROM app_usage_day WHERE day = :day ORDER BY foreground_ms DESC")
    suspend fun usageForDay(day: String): List<AppUsageDayEntity>

    @Query("DELETE FROM app_usage_day WHERE day = :day AND package = :packageName")
    suspend fun deleteUsage(day: String, packageName: String)

    @Query("DELETE FROM app_usage_day WHERE day < :day")
    suspend fun deleteUsageBefore(day: String): Int

    // place_visit

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertVisit(row: PlaceVisitEntity): Long

    @Update
    suspend fun updateVisit(row: PlaceVisitEntity)

    @Query("SELECT * FROM place_visit WHERE id = :id")
    suspend fun getVisit(id: Long): PlaceVisitEntity?

    @Query("SELECT * FROM place_visit WHERE day = :day ORDER BY arrived_at ASC")
    suspend fun visitsForDay(day: String): List<PlaceVisitEntity>

    @Query("DELETE FROM place_visit WHERE id = :id")
    suspend fun deleteVisit(id: Long)

    @Query("DELETE FROM place_visit WHERE day < :day")
    suspend fun deleteVisitsBefore(day: String): Int

    /** The owner forgot this place: its visits go with it. */
    @Query("DELETE FROM place_visit WHERE place_key = :placeKey")
    suspend fun deleteVisitsForPlace(placeKey: String): Int

    /** The owner renamed this place: its logged visits read the new name too. */
    @Query("UPDATE place_visit SET label = :label WHERE place_key = :placeKey")
    suspend fun relabelVisits(placeKey: String, label: String): Int

    // known_place

    @Upsert
    suspend fun upsertPlace(row: KnownPlaceEntity)

    @Query("SELECT * FROM known_place WHERE place_key = :placeKey")
    suspend fun getPlace(placeKey: String): KnownPlaceEntity?

    @Query("SELECT * FROM known_place ORDER BY visits DESC")
    suspend fun allPlaces(): List<KnownPlaceEntity>

    @Query("DELETE FROM known_place WHERE place_key = :placeKey")
    suspend fun deletePlace(placeKey: String)

    /** Retention: places he never named and has not been to since [beforeMs]. */
    @Query("DELETE FROM known_place WHERE named_by_owner = 0 AND (last_seen_at IS NULL OR last_seen_at < :beforeMs)")
    suspend fun deleteStalePlaces(beforeMs: Long): Int

    // observation_coverage

    @Upsert
    suspend fun upsertCoverage(row: ObservationCoverageEntity)

    @Query("SELECT * FROM observation_coverage WHERE day = :day")
    suspend fun coverageForDay(day: String): List<ObservationCoverageEntity>

    @Query("DELETE FROM observation_coverage WHERE day = :day AND channel = :channel")
    suspend fun deleteCoverage(day: String, channel: String)

    @Query("DELETE FROM observation_coverage WHERE day < :day")
    suspend fun deleteCoverageBefore(day: String): Int
}
