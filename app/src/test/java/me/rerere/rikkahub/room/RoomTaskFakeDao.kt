package me.rerere.rikkahub.room

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.data.db.dao.RoomTaskDao
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity

/**
 * audit/2026-10-29 room-3 - an in-memory [RoomTaskDao] with the SQL's CONDITIONAL semantics.
 *
 * Shared by `RoomTaskStoreTest` and `RoomToolsTest` so both layers are driven by the same rules.
 * The conditions are the point: a fake that returned 1 unconditionally would let the store and the
 * tools pass while the real SQL allowed two members to claim one task.
 */
internal class RoomTaskFakeDao : RoomTaskDao {

    val rows = linkedMapOf<String, RoomTaskEntity>()

    override suspend fun deleteForConversation(conversationId: String) {
        rows.values.removeAll { it.conversationId == conversationId }
    }
    private val revision = MutableStateFlow(0)

    override fun boardFlow(conversationId: String): Flow<List<RoomTaskEntity>> =
        revision.map { boardOnce(conversationId) }

    override suspend fun boardOnce(conversationId: String): List<RoomTaskEntity> {
        revision.value += 1
        return rows.values
            .filter { it.conversationId == conversationId }
            .sortedWith(
                compareBy(
                    { it.status in setOf("done", "dropped") },
                    { it.createdAtMs },
                ),
            )
    }

    override suspend fun byId(id: String): RoomTaskEntity? = rows[id]

    override suspend fun upsert(row: RoomTaskEntity) {
        rows[row.id] = row
    }

    override suspend fun claim(id: String, member: String, now: Long, leaseUntil: Long): Int {
        val row = rows[id] ?: return 0
        if (row.status !in setOf("open", "blocked")) return 0
        if (row.leaseUntilMs != null && row.leaseUntilMs >= now) return 0
        rows[id] = row.copy(
            status = "claimed",
            ownerMember = member,
            runId = null,
            claimedAtMs = now,
            leaseUntilMs = leaseUntil,
            attempts = row.attempts + 1,
            updatedAtMs = now,
        )
        return 1
    }

    override suspend fun claimForRun(
        id: String,
        member: String,
        runId: String,
        now: Long,
        leaseUntil: Long,
    ): Int {
        val row = rows[id] ?: return 0
        if (row.status !in setOf("open", "blocked")) return 0
        if (row.leaseUntilMs != null && row.leaseUntilMs >= now) return 0
        rows[id] = row.copy(
            status = "claimed",
            ownerMember = member,
            runId = runId,
            claimedAtMs = now,
            leaseUntilMs = leaseUntil,
            attempts = row.attempts + 1,
            updatedAtMs = now,
        )
        return 1
    }

    override suspend fun complete(id: String, member: String, result: String, now: Long): Int {
        val row = rows[id] ?: return 0
        if (row.status != "claimed" || row.ownerMember != member) return 0
        rows[id] = row.copy(status = "done", result = result, leaseUntilMs = null, updatedAtMs = now)
        return 1
    }

    override suspend fun block(id: String, member: String, reason: String, now: Long): Int {
        val row = rows[id] ?: return 0
        if (row.status != "claimed" || row.ownerMember != member) return 0
        rows[id] = row.copy(status = "blocked", blockedOn = reason, leaseUntilMs = null, updatedAtMs = now)
        return 1
    }

    override suspend fun blockUnstartable(id: String, reason: String, now: Long): Int {
        val row = rows[id] ?: return 0
        if (row.status !in setOf("open", "claimed") || row.runId != null) return 0
        rows[id] = row.copy(
            status = "blocked",
            blockedOn = reason,
            ownerMember = null,
            leaseUntilMs = null,
            updatedAtMs = now,
        )
        return 1
    }

    override suspend fun release(id: String, now: Long): Int {
        val row = rows[id] ?: return 0
        if (row.status != "claimed") return 0
        rows[id] = row.copy(
            status = "open",
            ownerMember = null,
            runId = null,
            claimedAtMs = null,
            leaseUntilMs = null,
            updatedAtMs = now,
        )
        return 1
    }

    override suspend fun drop(id: String, now: Long): Int {
        val row = rows[id] ?: return 0
        if (row.status !in setOf("open", "claimed", "blocked")) return 0
        rows[id] = row.copy(status = "dropped", runId = null, leaseUntilMs = null, updatedAtMs = now)
        return 1
    }

    override suspend fun expireLeases(now: Long): Int {
        var expired = 0
        rows.forEach { (id, row) ->
            val lease = row.leaseUntilMs
            if (row.status == "claimed" && lease != null && lease < now) {
                rows[id] = row.copy(
                    status = "open",
                    ownerMember = null,
                    runId = null,
                    claimedAtMs = null,
                    leaseUntilMs = null,
                    updatedAtMs = now,
                )
                expired++
            }
        }
        return expired
    }

    override suspend fun withRun(): List<RoomTaskEntity> =
        rows.values.filter { it.runId != null && it.status == "claimed" }

    override suspend fun settleRun(
        id: String,
        runId: String,
        status: String,
        result: String?,
        blockedOn: String?,
        now: Long,
    ): Int {
        val row = rows[id] ?: return 0
        if (row.runId != runId || row.status != "claimed") return 0
        rows[id] = row.copy(
            status = status,
            result = result,
            blockedOn = blockedOn,
            leaseUntilMs = null,
            updatedAtMs = now,
        )
        return 1
    }

    override suspend fun attachRun(id: String, runId: String, now: Long): Int {
        val row = rows[id] ?: return 0
        if (row.status != "claimed") return 0
        rows[id] = row.copy(runId = runId, updatedAtMs = now)
        return 1
    }

    override suspend fun attachRunToOwnClaim(id: String, member: String, runId: String, now: Long, leaseUntil: Long): Int {
        val row = rows[id] ?: return 0
        if (row.status != "claimed" || row.ownerMember != member || row.runId != null) return 0
        rows[id] = row.copy(runId = runId, leaseUntilMs = leaseUntil, updatedAtMs = now)
        return 1
    }
}
