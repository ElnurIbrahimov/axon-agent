package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.utils.JsonInstant

@Dao
interface WorkspaceDAO {
    @Query("SELECT * FROM workspaces ORDER BY updated_at DESC")
    fun listFlow(): Flow<List<WorkspaceEntity>>

    @Query("SELECT * FROM workspaces WHERE id = :id")
    suspend fun getById(id: String): WorkspaceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(workspace: WorkspaceEntity)

    @Query("SELECT * FROM workspaces")
    suspend fun getAll(): List<WorkspaceEntity>

    @Query("UPDATE workspaces SET shell_status = :shellStatus, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long): Int

    @Query("UPDATE workspaces SET shell_compatibility_mode = :enabled, updated_at = :updatedAt WHERE id = :id")
    suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long): Int

    @Query("DELETE FROM workspaces WHERE id = :id")
    suspend fun deleteById(id: String): Int

    /** Write the override map and nothing else. */
    @Query("UPDATE workspaces SET tool_approvals = :json, updated_at = :updatedAt WHERE id = :id")
    suspend fun setToolApprovals(id: String, json: String, updatedAt: Long): Int

    /**
     * The override map is a JSON blob, so setting one entry is a
     * read-modify-write. Done outside a transaction it raced a rename / shell-mode toggle (both
     * of which used to be written back as a whole row) and a second toggle: the loser's change
     * vanished, and a just-set `needsApproval=true` could revert to the default, silently
     * un-gating a workspace write. Re-reading inside the transaction and writing only the column
     * closes both.
     */
    @Transaction
    suspend fun mergeToolApproval(
        id: String,
        toolName: String,
        needsApproval: Boolean,
        updatedAt: Long,
    ): Boolean {
        val current = getById(id) ?: return false
        val overrides = current.toolApprovalOverrides() + (toolName to needsApproval)
        return setToolApprovals(id, JsonInstant.encodeToString(overrides), updatedAt) > 0
    }
}
