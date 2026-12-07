package me.rerere.rikkahub.data.agentrun

import android.util.Log
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.uuid.Uuid
import me.rerere.rikkahub.utils.cancellableCatching
import me.rerere.rikkahub.utils.escapeLikeWildcards

private const val TAG = "AgentRunRepository"

/**
 * Phase 24 — single shared writer/reader for the unified `agent_runs` ledger.
 *
 * All five autonomous paths (cron, workflow, sub-agent, Telegram, external automation)
 * write through this one repository. Every mutating method serialises through a single
 * [Mutex] so two concurrent runs transitioning at the same time can't last-writer-win
 * each other's `status` / `last_error` fields — each transition is read-modify-write
 * under the lock.
 *
 * Write throughput is comfortably within budget: the absolute peak is a workflow burst at
 * roughly ten writes/sec, far below what a serialised Room writer handles.
 *
 * Every public method is best-effort: ledger failures are logged, never thrown. The
 * ledger is observability infrastructure — a write failure here must never break the
 * domain run it is shadowing.
 */
class AgentRunRepository(private val dao: AgentRunDao) {

    private val writeMutex = Mutex()

    /**
     * Open a new ledger row. Returns the generated row id (a UUID string). The row starts
     * in [AgentRunStatus.running] with `started_at_ms` set — callers that need a distinct
     * `queued` phase should call [setStatus] afterwards, but for the five v1 paths the run
     * is already executing by the time the row is opened.
     *
     * On failure a fallback UUID is still returned so callers can keep a stable handle and
     * later [setStatus] / [markTerminal] calls simply no-op against a missing row.
     */
    suspend fun open(
        kind: AgentRunKind,
        domainId: String,
        parentRunId: String? = null,
        metadata: JsonObject? = null,
        status: AgentRunStatus = AgentRunStatus.running,
    ): String {
        val id = Uuid.random().toString()
        val now = System.currentTimeMillis()
        val started = if (status == AgentRunStatus.queued || status == AgentRunStatus.awaiting_approval) null else now
        val row = AgentRun(
            id = id,
            kind = kind.wire,
            domainId = domainId,
            parentRunId = parentRunId,
            status = status.name,
            createdAtMs = now,
            updatedAtMs = now,
            startedAtMs = started,
            finishedAtMs = null,
            lastError = null,
            metadataJson = boundMetadata(metadata),
        )
        runCatching {
            writeMutex.withLock {
                dao.insert(row)
                dao.purgeOldest(AgentRunDefaults.RETENTION_CAP)
            }
        }.onFailure { logSafe { Log.w(TAG, "open($kind, $domainId) failed", it) } }
        // Live until terminal: the launch sweep never treats this process's own runs as stranded.
        me.rerere.rikkahub.service.LiveWork.register(me.rerere.rikkahub.service.LiveWork.Kind.LEDGER_RUN, id)
        return id
    }

    /**
     * Move a row to a non-terminal status (e.g. `running`, `awaiting_approval`). Read-
     * modify-write under the lock. No-ops if the row is unknown or already terminal.
     */
    suspend fun setStatus(id: String, status: AgentRunStatus, lastError: String? = null) {
        runCatching {
            writeMutex.withLock {
                val existing = dao.getById(id) ?: return@withLock
                val current = AgentRunStatus.fromName(existing.status)
                if (current.isTerminal) return@withLock
                val now = System.currentTimeMillis()
                dao.update(
                    existing.copy(
                        status = status.name,
                        updatedAtMs = now,
                        startedAtMs = existing.startedAtMs ?: if (status == AgentRunStatus.running) now else null,
                        lastError = lastError?.take(LAST_ERROR_MAX) ?: existing.lastError,
                    )
                )
            }
        }.onFailure { logSafe { Log.w(TAG, "setStatus($id, $status) failed", it) } }
    }

    /**
     * Research round - live progress: refresh a run's metadata while it is still running
     * (e.g. the current pipeline stage). Bounded like [open]; no-op on unknown/terminal
     * rows so a late progress write can't resurrect a finished run.
     */
    suspend fun updateMetadata(id: String, metadata: JsonObject?) {
        runCatching {
            writeMutex.withLock {
                val existing = dao.getById(id) ?: return@withLock
                if (AgentRunStatus.fromName(existing.status).isTerminal) return@withLock
                dao.update(
                    existing.copy(
                        metadataJson = boundMetadata(metadata),
                        updatedAtMs = System.currentTimeMillis(),
                    )
                )
            }
        }.onFailure { logSafe { Log.w(TAG, "updateMetadata($id) failed", it) } }
    }

    /**
     * Merge extra metadata into a live row without dropping the
     * keys other features wrote (sub-agent label / parent ids survive the token stamp).
     * No-op on unknown/terminal rows, like [updateMetadata].
     */
    suspend fun mergeMetadata(id: String, extra: JsonObject) {
        runCatching {
            writeMutex.withLock {
                val existing = dao.getById(id) ?: return@withLock
                if (AgentRunStatus.fromName(existing.status).isTerminal) return@withLock
                val base = runCatching {
                    existing.metadataJson?.takeIf { it.isNotBlank() }?.let {
                        me.rerere.rikkahub.utils.JsonInstant.parseToJsonElement(it).jsonObject
                    }
                }.getOrNull() ?: JsonObject(emptyMap())
                dao.update(
                    existing.copy(
                        metadataJson = boundMetadata(JsonObject(base + extra)),
                        updatedAtMs = System.currentTimeMillis(),
                    )
                )
            }
        }.onFailure { logSafe { Log.w(TAG, "mergeMetadata($id) failed", it) } }
    }

    /**
     * Move a row to a terminal status. Idempotent — if the row is already terminal the
     * call is a no-op so a process-lost row can't be overwritten by a late terminal write
     * from a coroutine that survived.
     *
     * A terminal write on the cancellation path must still land.
     * `runCatching` used to swallow the CancellationException its own `withLock` could throw,
     * so `/stop` left the row `running` until boot recovery relabelled it `process_lost`
     * (the bug SubAgentEngine documents at its own call site). The write now runs
     * NonCancellable: cancellation is deferred past the update instead of deleting it, and
     * only real failures are logged.
     */
    suspend fun markTerminal(id: String, status: AgentRunStatus, lastError: String? = null) {
        if (!status.isTerminal) {
            logSafe { Log.w(TAG, "markTerminal($id) called with non-terminal status $status — ignoring") }
            return
        }
        me.rerere.rikkahub.service.LiveWork.unregister(me.rerere.rikkahub.service.LiveWork.Kind.LEDGER_RUN, id)
        withContext(NonCancellable) {
            try {
                writeMutex.withLock {
                    val existing = dao.getById(id) ?: return@withLock
                    if (AgentRunStatus.fromName(existing.status).isTerminal) return@withLock
                    val now = System.currentTimeMillis()
                    dao.update(
                        existing.copy(
                            status = status.name,
                            updatedAtMs = now,
                            finishedAtMs = now,
                            lastError = lastError?.take(LAST_ERROR_MAX) ?: existing.lastError,
                        )
                    )
                }
            } catch (t: Throwable) {
                logSafe { Log.w(TAG, "markTerminal($id, $status) failed", t) }
            }
        }
    }

    fun observeRecent(limit: Int = 50): Flow<List<AgentRun>> = dao.observeRecent(limit)

    /** Live in-flight rows (queued / awaiting_approval / running) for the run board. */
    fun observeInFlight(): Flow<List<AgentRun>> = dao.observeInFlight()

    suspend fun getRecent(limit: Int = 50): List<AgentRun> =
        runCatching { dao.getRecent(limit) }.getOrDefault(emptyList())

    /**
     * One kind's rows touched since [sinceMs], or null when the read failed (logged): a caller
     * summing a budget from them must tell "none today" from "unknown".
     */
    suspend fun getByKindSince(kind: AgentRunKind, sinceMs: Long): List<AgentRun>? =
        cancellableCatching { dao.getByKindSince(kind.wire, sinceMs) }
            .onFailure { logSafe { Log.w(TAG, "kind query failed", it) } }
            .getOrNull()

    /** Brief round - search arm for the unified search page (kind/domain/error/metadata). */
    suspend fun search(query: String, limit: Int = 30): List<AgentRun> =
        runCatching { dao.search(escapeLikeWildcards(query), limit) }.getOrDefault(emptyList())

    suspend fun getByDomainId(kind: AgentRunKind, domainId: String, limit: Int = 100): List<AgentRun> =
        runCatching { dao.getByDomainId(kind.wire, domainId, limit) }.getOrDefault(emptyList())

    suspend fun getChildren(parentRunId: String): List<AgentRun> =
        runCatching { dao.getChildren(parentRunId) }.getOrDefault(emptyList())

    /**
     * Close the ledger row a parked owner opened, by its domain key.
     * The cron TTL sweep only knows the domain run id, so it resolves the fire's slot and
     * closes any still-open ledger row for that `jobId:scheduledAtMs`. Terminal rows are
     * untouched (markTerminal already no-ops on them).
     */
    suspend fun closeByDomain(
        kind: AgentRunKind,
        domainId: String,
        status: AgentRunStatus,
        lastError: String? = null,
    ) {
        val rows = getByDomainId(kind, domainId, limit = 5)
        rows.firstOrNull { !AgentRunStatus.fromName(it.status).isTerminal }
            ?.let { markTerminal(it.id, status, lastError) }
    }

    /** In-flight rows untouched since [beforeMs] — for boot recovery. */
    suspend fun getStranded(beforeMs: Long): List<AgentRun> =
        runCatching { dao.findStranded(beforeMs) }.getOrDefault(emptyList())

    /** Phase 8.5 - every currently in-flight row (queued / awaiting_approval / running). */
    suspend fun findInFlight(): List<AgentRun> =
        runCatching { dao.findInFlight() }.getOrDefault(emptyList())

    suspend fun getById(id: String): AgentRun? =
        runCatching { dao.getById(id) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()

    suspend fun count(): Int = runCatching { dao.count() }.getOrDefault(0)

    suspend fun countByStatusSince(status: AgentRunStatus, sinceMs: Long): Int =
        runCatching { dao.countByStatusSince(status.name, sinceMs) }.getOrDefault(0)

    /**
     * Flip every supplied row to [AgentRunStatus.process_lost] under the lock. Used by
     * [AgentRunBootRecovery]; returns the count actually flipped (rows that turned terminal
     * between the scan and the flip are skipped).
     */
    suspend fun markAllProcessLost(ids: List<String>): Int {
        if (ids.isEmpty()) return 0
        var flipped = 0
        runCatching {
            writeMutex.withLock {
                val now = System.currentTimeMillis()
                for (id in ids) {
                    val existing = dao.getById(id) ?: continue
                    if (AgentRunStatus.fromName(existing.status).isTerminal) continue
                    dao.update(
                        existing.copy(
                            status = AgentRunStatus.process_lost.name,
                            updatedAtMs = now,
                            finishedAtMs = now,
                            lastError = existing.lastError ?: "process killed mid-run",
                        )
                    )
                    flipped++
                }
            }
        }.onFailure { logSafe { Log.w(TAG, "markAllProcessLost failed", it) } }
        return flipped
    }

    private fun boundMetadata(metadata: JsonObject?): String? {
        if (metadata == null) return null
        val encoded = runCatching { metadata.toString() }.getOrNull() ?: return null
        // 4 KB cap so a runaway writer can't bloat the table. If it's over, drop it rather
        // than store a truncated-and-now-invalid JSON blob.
        return if (encoded.toByteArray(Charsets.UTF_8).size <= AgentRunDefaults.METADATA_MAX_BYTES) {
            encoded
        } else {
            logSafe { Log.w(TAG, "metadata_json over ${AgentRunDefaults.METADATA_MAX_BYTES} bytes — dropping") }
            null
        }
    }

    companion object {
        /** `last_error` column is kept short — full detail lives in the domain table. */
        private const val LAST_ERROR_MAX = 500
    }
}

/**
 * Run a [android.util.Log] call inside a guard so JVM unit tests — where `android.util.Log`
 * is an unmocked stub that throws — don't crash the code under test. Mirrors
 * `WorkflowActionRunner.logSafe`.
 */
private inline fun logSafe(block: () -> Unit) {
    runCatching { block() }
}
