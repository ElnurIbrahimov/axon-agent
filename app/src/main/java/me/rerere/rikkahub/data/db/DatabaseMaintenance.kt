package me.rerere.rikkahub.data.db

import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private const val TAG = "DatabaseMaintenance"

/**
 * The heavy daily work: VACUUM when the free list is large, and the memory upkeep (duplicate
 * suggestions, the conflict scan, the weekly check-up), whose scans grow with the square of
 * the pool. Both used to run a few seconds after every app start; now only while the phone
 * is charging and idle.
 */
class DatabaseMaintenanceWorker(
    appContext: android.content.Context,
    params: androidx.work.WorkerParameters,
) : androidx.work.CoroutineWorker(appContext, params), org.koin.core.component.KoinComponent {

    override suspend fun doWork(): Result {
        me.rerere.rikkahub.bootRestoreGate.await()
        // The notification history keeps 3 days; pruned first so the VACUUM below can reclaim it.
        try {
            val pruned = getKoin().get<me.rerere.rikkahub.data.notifications.NotificationHistoryStore>().prune()
            if (pruned > 0) Log.i(TAG, "pruned $pruned notification history rows")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "notification history prune failed", e)
        }
        // Paid media calls older than 90 days (the caps count today only); before the VACUUM too.
        try {
            val pruned = me.rerere.rikkahub.data.ai.media.pruneMediaLedger(getKoin().get<AppDatabase>().mediaLedgerDao())
            if (pruned > 0) Log.i(TAG, "pruned $pruned media ledger rows")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "media ledger prune failed", e)
        }
        DatabaseMaintenance.compactIfNeeded(getKoin().get())
        try {
            getKoin().get<me.rerere.rikkahub.service.ChatService>().runDailyMemoryUpkeep()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "daily memory upkeep failed", e)
        }
        // The launch sweep empties the agent trash too, but the Telegram service can keep the
        // process alive for weeks; the daily run keeps its 7 days honest.
        try {
            me.rerere.rikkahub.data.ai.tools.local.AgentTrash.purgeExpired()
        } catch (e: Exception) {
            Log.w(TAG, "agent trash purge failed", e)
        }
        // Finished sub-agent child chats older than 14 days (pinned and running ones stay).
        try {
            me.rerere.rikkahub.subagent.pruneFinishedSubAgentChats(
                conversations = getKoin().get(),
                chatService = getKoin().get(),
                registry = getKoin().get(),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "sub-agent chat retention failed", e)
        }
        // "Recently deleted" chats past their 30 days (the launch sweep does the same).
        try {
            getKoin().get<me.rerere.rikkahub.service.ChatService>().pruneChatBin()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "chat bin prune failed", e)
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "database_maintenance_daily"

        internal fun request(): androidx.work.PeriodicWorkRequest =
            androidx.work.PeriodicWorkRequestBuilder<DatabaseMaintenanceWorker>(24, java.util.concurrent.TimeUnit.HOURS)
                .setConstraints(
                    androidx.work.Constraints.Builder()
                        .setRequiresCharging(true)
                        .setRequiresDeviceIdle(true)
                        .build(),
                )
                .build()

        /** Keeps an existing schedule (re-enqueueing every launch would restart its 24 h period). */
        fun schedule(context: android.content.Context) {
            androidx.work.WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                androidx.work.ExistingPeriodicWorkPolicy.KEEP,
                request(),
            )
        }
    }
}

/**
 * 2026-10-03 perf round - periodic on-disk maintenance for the main AppDatabase.
 *
 * The WAL otherwise only checkpoints inside backup snapshots, so between snapshots a
 * busy chat can grow the WAL without bound. Once every [DEFAULT_INTERVAL_MS] this runs
 * a TRUNCATE checkpoint (folds the WAL back into the DB and shrinks it to zero) plus
 * SQLite's own `PRAGMA optimize` (refresh planner statistics). Best-effort: failures
 * are logged and simply retried on the next boot window.
 */
object DatabaseMaintenance {

    const val DEFAULT_INTERVAL_MS = 24L * 60 * 60 * 1000

    /** Revision rows older than this survive only as the newest 50. */
    internal const val REVISION_RETENTION_MS = 180L * 24 * 60 * 60 * 1000

    /** Orphan-entity prune grace for in-flight attaches. */
    internal const val ORPHAN_PRUNE_GRACE_MS = 5L * 60 * 1000

    /** Only VACUUM when the free list is at least this large. */
    internal const val VACUUM_MIN_FREE_BYTES = 8L * 1024 * 1024

    internal fun isDue(
        lastRunMs: Long,
        nowMs: Long,
        intervalMs: Long = DEFAULT_INTERVAL_MS,
    ): Boolean = nowMs - lastRunMs >= intervalMs

    /**
     * @return true when maintenance ran, false when skipped (not due) or failed.
     */
    suspend fun runIfDue(
        database: AppDatabase,
        markerFile: File,
        nowMs: Long = System.currentTimeMillis(),
        intervalMs: Long = DEFAULT_INTERVAL_MS,
    ): Boolean = withContext(Dispatchers.IO) {
        val lastRunMs = runCatching { markerFile.readText().trim().toLong() }.getOrDefault(0L)
        if (!isDue(lastRunMs, nowMs, intervalMs)) return@withContext false
        runCatching {
            val db = database.openHelper.writableDatabase
            // wal_checkpoint returns (busy, log, checkpointed);
            // busy != 0 means another connection held the WAL and NOTHING was checkpointed -
            // do not advance the 24h marker on a skipped run (it retries next launch).
            val busy = db.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            }
            if (busy != 0) {
                Log.w(TAG, "runIfDue: wal_checkpoint busy=$busy; deferring the marker")
                return@runCatching false
            }
            db.query("PRAGMA optimize").use { it.moveToFirst() }
            // Collect memory entities that lost
            // every link (deletes/consolidation drop links but never the entity rows).
            // Isolated best-effort: a failure here must not skip the marker below.
            runCatching {
                // 5-minute grace: a row mid-attach (entity created, link not
                // yet inserted) must not be collected by a concurrently starting prune.
                val pruned = database.memoryDao()
                    .pruneOrphanEntities(nowMs - ORPHAN_PRUNE_GRACE_MS)
                if (pruned > 0) Log.i(TAG, "runIfDue: pruned $pruned orphan memory entities")
            }.onFailure { Log.w(TAG, "runIfDue: orphan-entity prune failed", it) }
            // F10 - entity keys written before the current normalisation ("İlqar" was "i lqar").
            runCatching {
                val changed = database.withTransaction { me.rerere.rikkahub.data.repository.rekeyEntities(database.memoryDao()) }
                if (changed > 0) Log.i(TAG, "runIfDue: re-keyed $changed memory entities")
            }.onFailure { Log.w(TAG, "runIfDue: entity re-key failed", it) }
            // Revision-trail retention: newest 50 per memory + 180 days.
            runCatching {
                val revisions = database.memoryDao()
                    .pruneRevisions(nowMs - REVISION_RETENTION_MS)
                if (revisions > 0) Log.i(TAG, "runIfDue: pruned $revisions old memory revisions")
            }.onFailure { Log.w(TAG, "runIfDue: revision prune failed", it) }
            markerFile.parentFile?.mkdirs()
            markerFile.writeText(nowMs.toString())
            true
        }.onFailure { Log.w(TAG, "runIfDue failed", it) }.getOrDefault(false)
    }

    /**
     * Freelist accounting + a conditional VACUUM: the file is compacted only when deleted data
     * left a large free list. VACUUM rewrites the whole database, so it runs in
     * [DatabaseMaintenanceWorker] (charging and idle), not at app start. True when it ran.
     */
    suspend fun compactIfNeeded(database: AppDatabase): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val db = database.openHelper.writableDatabase
            val pageSize = db.query("PRAGMA page_size").use { if (it.moveToFirst()) it.getInt(0) else 4096 }
            val pages = db.query("PRAGMA page_count").use { if (it.moveToFirst()) it.getInt(0) else 0 }
            val freePages = db.query("PRAGMA freelist_count").use { if (it.moveToFirst()) it.getInt(0) else 0 }
            val freeBytes = freePages.toLong() * pageSize
            Log.i(TAG, "compactIfNeeded: freelist $freePages/$pages pages (~${freeBytes / 1024} KiB free)")
            if (freeBytes < VACUUM_MIN_FREE_BYTES) return@runCatching false
            db.execSQL("VACUUM")
            Log.i(TAG, "compactIfNeeded: VACUUM ran (~${freeBytes / 1024} KiB reclaimed)")
            true
        }.onFailure { Log.w(TAG, "compactIfNeeded: vacuum pass failed", it) }.getOrDefault(false)
    }
}
