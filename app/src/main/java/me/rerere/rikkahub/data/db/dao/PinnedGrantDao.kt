package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import me.rerere.rikkahub.data.db.entity.PinnedGrantEntity

/** Pinned approvals (v65). Rows are only trusted after their MAC checks out. */
@Dao
interface PinnedGrantDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(row: PinnedGrantEntity)

    @Query("SELECT * FROM pinned_grants WHERE owner_kind = :ownerKind AND owner_id = :ownerId ORDER BY created_at_ms")
    suspend fun forOwner(ownerKind: String, ownerId: String): List<PinnedGrantEntity>

    @Query("DELETE FROM pinned_grants WHERE id = :id")
    suspend fun delete(id: String): Int

    @Query("DELETE FROM pinned_grants WHERE owner_kind = :ownerKind AND owner_id = :ownerId")
    suspend fun deleteForOwner(ownerKind: String, ownerId: String): Int

    @Query("SELECT * FROM pinned_grants ORDER BY owner_id, created_at_ms")
    suspend fun all(): List<PinnedGrantEntity>

    @Query("DELETE FROM pinned_grants")
    suspend fun deleteAll(): Int
}
