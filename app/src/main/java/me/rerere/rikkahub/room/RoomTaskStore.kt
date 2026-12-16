package me.rerere.rikkahub.room

import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.dao.RoomTaskDao
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import kotlin.uuid.Uuid

/**
 * The board's rules, in one place.
 *
 * Every mutation is a conditional UPDATE in [RoomTaskDao] whose row count is the verdict, so two
 * members woken in the same round cannot both win a claim. Nothing here trusts a read-then-write.
 *
 * Truncation rather than rejection for the free-text fields: a model that writes a 400-character
 * task title is being careless, not hostile, and failing the tool call teaches it nothing while
 * costing a turn. The caps keep the board cheap to render back into a prompt.
 */
class RoomTaskStore(
    private val dao: RoomTaskDao,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { Uuid.random().toString() },
) {

    /** Live rows first, then finished ones; the prompt renderer trims further. */
    fun board(conversationId: String): Flow<List<RoomTaskEntity>> = dao.boardFlow(conversationId)

    /**
     * The board as it actually stands: expired leases are returned to the pool first, so a task
     * abandoned by a dead member reads as `open` instead of `claimed` forever.
     */
    suspend fun read(conversationId: String): List<RoomTaskEntity> =
        dao.expireThenRead(conversationId, nowMs())

    /**
     * The full id for what a member wrote: a full id, or a short one ("a1b2c3", "#a1b2c3") that
     * matches exactly one row on this board. Anything else comes back as written (and then
     * matches nothing).
     */
    suspend fun resolveId(conversationId: String, raw: String): String {
        val written = raw.trim()
        val key = written.removePrefix("#").replace("-", "").lowercase()
        // A short id is the shown hex (6 characters; 4 at least): "1" or "2" is a list number.
        if (key.length < SHORT_ID_MIN || key.length >= 32 || key.any { it !in HEX }) return written
        val matches = read(conversationId).filter { it.id.replace("-", "").lowercase().startsWith(key) }
        return if (matches.size == 1) matches[0].id else written
    }

    /** One row, expired-lease included, for the delegation seam. */
    suspend fun find(taskId: String): RoomTaskEntity? = dao.byId(taskId)

    /** @return the new task id, or null when the title is blank (nothing to record). */
    suspend fun add(
        conversationId: String,
        title: String,
        detail: String? = null,
        createdBy: String? = null,
        roundId: String? = null,
    ): String? {
        val cleanTitle = title.trim().take(TITLE_MAX)
        if (cleanTitle.isEmpty()) return null
        val now = nowMs()
        val id = newId()
        dao.upsert(
            RoomTaskEntity(
                id = id,
                conversationId = conversationId,
                roundId = roundId,
                title = cleanTitle,
                detail = detail?.trim()?.take(DETAIL_MAX)?.takeIf { it.isNotEmpty() },
                ownerMember = null,
                status = RoomTaskEntity.Status.OPEN.wire,
                createdBy = createdBy,
                createdAtMs = now,
                updatedAtMs = now,
            ),
        )
        return id
    }

    /** @return true when this member now owns the task; false when someone else does. */
    suspend fun claim(taskId: String, member: String, leaseMs: Long = LEASE_MS): Boolean {
        val now = nowMs()
        return dao.claim(taskId, member, now, now + leaseMs) == 1
    }

    /** Only the owner can close or park its own task - the DAO filters on `owner_member`. */
    /**
     * Claims a task FOR a worker run, in one statement.
     *
     * Returns false when somebody already holds it, exactly like [claim]. The difference is the run
     * id: a delegated task always names the run that owns it, which is what lets [settleRun] refuse
     * a late answer from a run that was already superseded.
     *
     * [leaseMs] must outlast the run (B7): an expired lease drops the run id, and [settleRun] then
     * refuses the run's result. A helper may work up to 30 minutes; the board's own lease is 10.
     */
    suspend fun claimForRun(taskId: String, member: String, runId: String, leaseMs: Long = LEASE_MS): Boolean {
        val now = nowMs()
        return dao.claimForRun(taskId, member, runId, now, now + leaseMs) == 1
    }

    suspend fun complete(taskId: String, member: String, result: String): Boolean =
        dao.complete(taskId, member, result.trim().take(RESULT_MAX), nowMs()) == 1

    suspend fun block(taskId: String, member: String, reason: String): Boolean =
        dao.block(taskId, member, reason.trim().take(REASON_MAX), nowMs()) == 1

    /**
     * A team task's item that cannot start this step, whoever holds it: blocked with [reason], so
     * the task counts a stall and asks the owner instead of skipping it again and again.
     */
    suspend fun blockUnstartable(taskId: String, reason: String): Boolean =
        dao.blockUnstartable(taskId, reason.trim().take(REASON_MAX), nowMs()) == 1

    suspend fun release(taskId: String): Boolean = dao.release(taskId, nowMs()) == 1

    suspend fun drop(taskId: String): Boolean = dao.drop(taskId, nowMs()) == 1

    /** Records which sub-agent run is executing this task (room phase 5); only a claimed task. */
    suspend fun attachRun(taskId: String, runId: String): Boolean =
        dao.attachRun(taskId, runId, nowMs()) == 1

    /**
     * B7: starts a run on work [member] already holds with no run yet, its lease stretched to
     * [leaseMs] so it outlasts the run. False when the task is anyone else's, closed, or has a run.
     */
    suspend fun attachRunToOwnClaim(taskId: String, member: String, runId: String, leaseMs: Long = LEASE_MS): Boolean {
        val now = nowMs()
        return dao.attachRunToOwnClaim(taskId, member, runId, now, now + leaseMs) == 1
    }

    /**
     * Adopts a finished delegated run. `status` is `done` with the run's result, or `blocked` with
     * its error - a failed run is work that still needs doing, never a silent pass.
     */
    suspend fun settleRun(taskId: String, runId: String, ok: Boolean, text: String?): Boolean {
        val trimmed = text?.trim()?.take(RESULT_MAX)?.takeIf { it.isNotEmpty() }
        return if (ok) {
            dao.settleRun(
                id = taskId,
                runId = runId,
                status = RoomTaskEntity.Status.DONE.wire,
                result = trimmed ?: "done",
                blockedOn = null,
                now = nowMs(),
            ) == 1
        } else {
            dao.settleRun(
                id = taskId,
                runId = runId,
                status = RoomTaskEntity.Status.BLOCKED.wire,
                result = null,
                blockedOn = trimmed?.take(REASON_MAX) ?: "the delegated run failed",
                now = nowMs(),
            ) == 1
        }
    }

    /** Tasks currently held by a running delegation, so the dispatcher never dispatches twice. */
    suspend fun withRun(): List<RoomTaskEntity> = dao.withRun()

    /**
     * Owner names for a board, resolved once. Unknown ids (a deleted assistant) read as "unassigned"
     * rather than leaking a UUID into the prompt.
     */
    fun ownerNames(tasks: List<RoomTaskEntity>, names: Map<Uuid, String>): Map<String, String> =
        tasks.mapNotNull { it.ownerMember }.distinct().associateWith { raw ->
            val id = runCatching { Uuid.parse(raw) }.getOrNull()
            id?.let { names[it] }?.takeIf { it.isNotBlank() } ?: UNKNOWN_OWNER
        }

    companion object {
        /** A claim that outlives this is a claim nobody is working on. */
        const val LEASE_MS: Long = 10 * 60_000L
        const val TITLE_MAX = 160
        const val DETAIL_MAX = 800
        const val RESULT_MAX = 600
        const val REASON_MAX = 200
        const val UNKNOWN_OWNER = "unassigned"
        private const val SHORT_ID_MIN = 4
        private const val HEX = "0123456789abcdef"
    }
}
