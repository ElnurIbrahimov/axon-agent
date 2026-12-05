package me.rerere.rikkahub.workflow.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import me.rerere.rikkahub.workflow.db.WorkflowDao
import me.rerere.rikkahub.workflow.db.WorkflowEntity
import me.rerere.rikkahub.workflow.db.WorkflowRunDao
import me.rerere.rikkahub.workflow.db.WorkflowRunEntity
import me.rerere.rikkahub.workflow.model.WorkflowConstants
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import me.rerere.rikkahub.workflow.model.WorkflowJson
import me.rerere.rikkahub.workflow.model.WorkflowRun
import me.rerere.rikkahub.workflow.model.WorkflowRunStatus
import java.time.LocalDate
import java.time.ZoneId

/**
 * Phase 12 — single repository covering workflows + run history. The JSON blob in
 * [WorkflowEntity.definitionJson] is the source of truth — projected columns are derived.
 *
 * Phase-17 stability — the JSON parse is hot. Every Room emission re-fetches all rows; with
 * heavy fire rates and projection-only updates (lastRunAtMs / runsTodayCount) the parser
 * was running thousands of times an hour for ~16KB blobs that hadn't actually changed.
 * The audit measured 100 parses/min for one `@every 60s` workflow with two subscribers.
 *
 * Cache strategy: keyed on `(id, updatedAtMs)`. Projection-only writes don't bump
 * updatedAtMs (Phase 12 deliberately decoupled them from the JSON), so the cache hits.
 * Bounded to 200 entries — far above realistic workflow count and survives normal churn.
 */
class WorkflowRepository(
    private val workflowDao: WorkflowDao,
    private val workflowRunDao: WorkflowRunDao,
) {

    data class Loaded(val entity: WorkflowEntity, val definition: WorkflowDefinition)

    /** (id, updatedAtMs) → parsed definition. */
    private val parseCache = androidx.collection.LruCache<String, Pair<Long, WorkflowDefinition>>(200)

    private fun parseCached(row: WorkflowEntity): WorkflowDefinition? {
        val cached = parseCache.get(row.id)
        if (cached != null && cached.first == row.updatedAtMs) return cached.second
        val parsed = WorkflowJson.parseStored(row.definitionJson) ?: return null
        parseCache.put(row.id, row.updatedAtMs to parsed)
        return parsed
    }

    /**
     * The on/off switch lives on the row ([setEnabled] writes only the column), so a reader
     * takes it from there rather than from the JSON.
     */
    private fun loaded(row: WorkflowEntity): Loaded? =
        parseCached(row)?.let { Loaded(row, it.copy(enabled = row.enabled)) }

    fun observeAll(): Flow<List<Loaded>> = workflowDao.observeAll().map { rows ->
        rows.mapNotNull { row -> loaded(row) }
    }

    fun observeById(id: String): Flow<Loaded?> = workflowDao.observeById(id).map { row ->
        row?.let { loaded(it) }
    }

    suspend fun listAll(): List<Loaded> =
        workflowDao.listAll().mapNotNull { row -> loaded(row) }

    suspend fun listEnabled(): List<Loaded> =
        workflowDao.listEnabled().mapNotNull { row -> loaded(row) }

    suspend fun getById(id: String): Loaded? = workflowDao.getById(id)?.let { row -> loaded(row) }

    /** Insert or replace a workflow. Updates [definitionJson] from the canonical encoder. */
    suspend fun upsert(definition: WorkflowDefinition) {
        val entity = WorkflowEntity(
            id = definition.id,
            name = definition.name,
            description = definition.description,
            enabled = definition.enabled,
            definitionJson = WorkflowJson.encode(definition),
            createdAtMs = definition.createdAtMs,
            updatedAtMs = definition.updatedAtMs,
        )
        workflowDao.upsert(mergedForUpsert(entity, definition, workflowDao.getById(definition.id)))
    }

    /**
     * An edit of an existing workflow keeps the row's on/off switch (turned through [setEnabled],
     * never through an edit, whose JSON may still say `enabled: true`), its creation time and its
     * run stats. A fresh create takes everything from [entity].
     */
    private fun mergedForUpsert(entity: WorkflowEntity, definition: WorkflowDefinition, existing: WorkflowEntity?): WorkflowEntity {
        if (existing == null) return entity
        return entity.copy(
            enabled = existing.enabled,
            definitionJson = if (definition.enabled == existing.enabled) entity.definitionJson
            else WorkflowJson.encode(definition.copy(enabled = existing.enabled)),
            createdAtMs = existing.createdAtMs,    // creation time is immutable
            lastRunAtMs = existing.lastRunAtMs,
            lastRunStatus = existing.lastRunStatus,
            lastRunError = existing.lastRunError,
            runsTodayCount = existing.runsTodayCount,
            runsTodayDate = existing.runsTodayDate,
        )
    }

    suspend fun setEnabled(id: String, enabled: Boolean) {
        workflowDao.setEnabled(id, enabled, System.currentTimeMillis())
    }

    /** Delete the workflow row and its run history. */
    suspend fun deleteCascading(id: String): Boolean {
        workflowRunDao.deleteAllFor(id)
        val deleted = workflowDao.deleteById(id) > 0
        // Drop the per-workflow lock from the engine so its in-memory map can't grow
        // unbounded across LLM-driven create/delete churn. Resolved lazily because the
        // engine and repository have a circular DI relationship.
        if (deleted) {
            parseCache.remove(id)
            runCatching { engineRef?.forgetWorkflow(id) }
        }
        return deleted
    }

    @Volatile private var engineRef: me.rerere.rikkahub.workflow.execution.WorkflowEngine? = null
    /**
     * Set by the DI module after both singletons exist — workaround for the circular
     * Engine-needs-Repo / Repo-needs-Engine dependency. The repository owns delete; it has
     * to notify the engine to drop in-memory caches.
     */
    fun bindEngine(engine: me.rerere.rikkahub.workflow.execution.WorkflowEngine) {
        engineRef = engine
    }

    /**
     * Record a fire — write a [WorkflowRunEntity] history row, update the projected
     * last-run columns + daily counter on the workflow, and trim history to
     * [WorkflowConstants.MAX_RUNS_HISTORY] rows.
     *
     * Used by SKIPPED_* and non-started outcomes. A real action run writes its row at fire
     * START via [beginFire] so a process kill is visible.
     */
    suspend fun recordFire(
        workflowId: String,
        firedAtMs: Long,
        status: WorkflowRunStatus,
        durationMs: Long,
        errorMessage: String?,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ) {
        val truncatedErr = errorMessage?.take(WorkflowConstants.MAX_ERROR_LENGTH)
        workflowRunDao.insert(WorkflowRunEntity(
            workflowId = workflowId,
            firedAtMs = firedAtMs,
            status = status.name,
            durationMs = durationMs,
            errorMessage = truncatedErr,
        ))
        applyProjection(workflowId, firedAtMs, status, truncatedErr, zoneId)
        workflowRunDao.trim(workflowId, WorkflowConstants.MAX_RUNS_HISTORY)
    }

    /**
     * Insert the RUNNING history row BEFORE the action sequence
     * runs, so a kill/crash mid-run leaves a visible, sweepable row instead of nothing.
     * Returns the row id the finish/boot-recovery path updates.
     */
    suspend fun beginFire(workflowId: String, firedAtMs: Long): Long =
        workflowRunDao.insert(
            WorkflowRunEntity(
                workflowId = workflowId,
                firedAtMs = firedAtMs,
                status = WorkflowRunStatus.RUNNING.name,
                durationMs = 0L,
                errorMessage = null,
            ),
        )

    /**
     * Close a begun run: update the row in place, then update the
     * projected workflow columns + daily counter and trim history like [recordFire].
     */
    suspend fun finishFire(
        rowId: Long,
        workflowId: String,
        firedAtMs: Long,
        status: WorkflowRunStatus,
        durationMs: Long,
        errorMessage: String?,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ) {
        val truncatedErr = errorMessage?.take(WorkflowConstants.MAX_ERROR_LENGTH)
        workflowRunDao.updateOutcome(
            rowId = rowId,
            status = status.name,
            durationMs = durationMs,
            errorMessage = truncatedErr,
        )
        applyProjection(workflowId, firedAtMs, status, truncatedErr, zoneId)
        workflowRunDao.trim(workflowId, WorkflowConstants.MAX_RUNS_HISTORY)
    }

    /**
     * Boot sweep for runs a killed process left RUNNING. They are
     * marked FAILED with a process_lost reason (never counted toward the daily cap: only
     * SUCCESS/FAILED count, and this is recorded as FAILED - same as a crashed run).
     */
    suspend fun recoverOrphanedRuns(keep: List<Long> = emptyList()): Int =
        if (keep.isEmpty()) {
            workflowRunDao.failAllRunning(
                status = WorkflowRunStatus.FAILED.name,
                errorMessage = "process_lost: the app was killed before this run finished",
            )
        } else {
            workflowRunDao.failAllRunningExcept(
                status = WorkflowRunStatus.FAILED.name,
                errorMessage = "process_lost: the app was killed before this run finished",
                keep = keep,
            )
        }

    suspend fun isRunning(rowId: Long): Boolean = workflowRunDao.countRunning(rowId) > 0

    /** Phase 3 - a run that died inside a step that may already have acted is not repeated. */
    suspend fun closeInterruptedRun(rowId: Long, step: Int) =
        workflowRunDao.failRunning(
            rowId = rowId,
            status = WorkflowRunStatus.FAILED.name,
            errorMessage = "process_lost: stopped during step $step, which may already have run; not repeated",
        )

    /** A run whose app was closed too long to finish it on time is closed, not resumed late. */
    suspend fun closeLateRun(rowId: Long) =
        workflowRunDao.failRunning(
            rowId = rowId,
            status = WorkflowRunStatus.FAILED.name,
            errorMessage = "process_lost: the app was closed too long to finish it on time; not resumed",
        )

    private suspend fun applyProjection(
        workflowId: String,
        firedAtMs: Long,
        status: WorkflowRunStatus,
        truncatedErr: String?,
        zoneId: ZoneId,
    ) {
        // Daily-cap counter: only counted if the fire was real (SUCCESS or FAILED). Skip
        // statuses don't count, per spec.
        val countsTowardCap = status == WorkflowRunStatus.SUCCESS || status == WorkflowRunStatus.FAILED
        val today = LocalDate.now(zoneId).toString()  // "yyyy-MM-dd"
        val current = workflowDao.getById(workflowId)
        val newCount = when {
            current == null -> if (countsTowardCap) 1 else 0
            current.runsTodayDate != today -> if (countsTowardCap) 1 else 0  // rolled over
            else -> current.runsTodayCount + (if (countsTowardCap) 1 else 0)
        }
        workflowDao.recordFire(
            id = workflowId,
            firedAtMs = firedAtMs,
            status = status.name,
            errorMessage = truncatedErr,
            runsTodayCount = newCount,
            runsTodayDate = today,
        )
    }

    /**
     * Most-recent SUCCESS/FAILED fire — used by the cooldown gate. The projected
     * `lastRunAtMs` column is bumped on every attempt (including skips) so it can't be
     * used here without breaking cooldown semantics.
     */
    suspend fun countRealRunsSince(sinceMs: Long): Int = workflowRunDao.countRealRunsSince(sinceMs)

    suspend fun lastActualFireAtMs(workflowId: String): Long? =
        workflowRunDao.lastActualFireAtMs(workflowId)

    suspend fun lastRuns(workflowId: String, limit: Int = 20): List<WorkflowRun> =
        workflowRunDao.lastN(workflowId, limit).map { row ->
            WorkflowRun(
                rowId = row.rowId,
                workflowId = row.workflowId,
                firedAtMs = row.firedAtMs,
                status = runCatching { WorkflowRunStatus.valueOf(row.status) }
                    .getOrDefault(WorkflowRunStatus.FAILED),
                durationMs = row.durationMs,
                errorMessage = row.errorMessage,
            )
        }
}
