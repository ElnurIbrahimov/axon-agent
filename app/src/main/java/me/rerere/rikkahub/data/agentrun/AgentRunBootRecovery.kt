package me.rerere.rikkahub.data.agentrun

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import me.rerere.rikkahub.data.db.dao.ResearchRunDao

private const val TAG = "AgentRunBootRecovery"

/**
 * Phase 24 — cross-pillar boot-recovery sweep for the unified `agent_runs` ledger.
 *
 * Run once per process start from [me.rerere.rikkahub.AxonApp.onCreate], after Koin
 * init. The ledger is the source of truth for "which autonomous runs were mid-flight when
 * the process died": any row still in `running` / `awaiting_approval` / `queued` that
 * hasn't been touched in [AgentRunDefaults.STRANDED_THRESHOLD_MS] is stranded — the
 * process that owned it is gone (a live run updates its row well within 30 minutes).
 *
 * Stranded rows are flipped to [AgentRunStatus.process_lost] and a SINGLE aggregate
 * notification is posted (no per-row storm) — mirrors the Phase 9.5 cron stranded-row
 * sweep, generalised across all five autonomous paths.
 *
 * Best-effort throughout: a stuck or slow app start is worse than a skipped recovery
 * sweep, so failures are logged and never thrown.
 */
class AgentRunBootRecovery(
    private val repository: AgentRunRepository,
    /**
     * Aggregate-notification sink. Defaults to a real Android notification; injectable so
     * the sweep logic can be unit-tested on the JVM without a [Context]. Called at most
     * once per [runRecovery] invocation, only when at least one row was flipped.
     */
    private val notifyStranded: (List<AgentRun>) -> Unit = {},
    /**
     * Wall-clock captured at process start (construction time in production, where the
     * instance is built once per process in AxonApp.onCreate). Phase 8.5: a `running`
     * row last touched before this instant belongs to a dead process and is flipped
     * regardless of age.
     */
    private val processStartMs: Long = System.currentTimeMillis(),
    /**
     * `research_runs` is a separate table with no other boot owner; a
     * process death mid-research left 'running' rows that nothing could ever finish. The
     * sweep flips every such row to failed/interrupted. Nullable so the class stays
     * constructible without the DAO (existing tests pass only the first three params).
     */
    private val researchRunDao: ResearchRunDao? = null,
) {

    /** Convenience constructor for production wiring — posts a real Android notification. */
    constructor(
        context: Context,
        repository: AgentRunRepository,
        researchRunDao: ResearchRunDao? = null,
        /**
         * The wall clock captured in AxonApp.onCreate, not this object's
         * construction time. Koin `single` is lazy: deriving the stamp here made it later than
         * the real start, so a live run created before the first recovery call looked like it
         * belonged to a dead process and was flipped to process_lost.
         */
        processStartMs: Long = System.currentTimeMillis(),
    ) : this(
        repository = repository,
        notifyStranded = { stranded -> postAggregateNotification(context, stranded) },
        processStartMs = processStartMs,
        researchRunDao = researchRunDao,
    )

    /**
     * Walk the ledger, flip stranded rows to `process_lost`, fire one aggregate
     * notification if anything was flipped. Returns the count flipped (useful for tests).
     */
    suspend fun runRecovery(): Int {
        return runCatching {
            // Phase 8.5 - two-tier sweep. (a) Any in-flight row untouched for longer
            // than STRANDED_THRESHOLD_MS is stranded (the original age rule). (b) A
            // `running` row last touched BEFORE this process started can never be
            // resumed - the process that owned it is gone and `running` is not a
            // resumable state - so it is flipped regardless of age, closing the
            // crash-and-reopen window the 30-minute gate used to leave open.
            // `queued` / `awaiting_approval` rows stay on the age gate: both are
            // legitimately adopted after a restart (executor pickup / user approval),
            // so a fresh-looking one may still be resumed this boot.
            val nowMs = System.currentTimeMillis()
            // Research rows are swept independently of the ledger gate -
            // nothing can be running before the first frame, so every 'running' row here
            // is stale. Runs even when the ledger has nothing to flip.
            // Research still running in this process (the sweep can run long after start) is
            // not a leftover.
            runCatching {
                // A run the system paused waits for its rerun (R6.D7).
                val paused = researchRunDao?.pausedRunIds(nowMs - me.rerere.rikkahub.data.ai.research.ResearchCheckpointStore.SWEEP_AFTER_MS).orEmpty()
                researchRunDao?.markRunningInterrupted(
                    nowMs,
                    keep = me.rerere.rikkahub.data.ai.research.ResearchLive.liveRunIds().toList() + paused,
                )
            }
                .onFailure { logSafe { Log.w(TAG, "research running sweep failed", it) } }
            // Finished research is not aged out: it stays until the owner deletes it.
            // Incognito research is no longer recorded; rows an incognito chat left before that
            // go too (only chats that are still incognito; nothing else is touched).
            runCatching { researchRunDao?.deleteForIncognitoConversations() }
                .onFailure { logSafe { Log.w(TAG, "incognito research purge failed", it) } }
            val cutoff = nowMs - AgentRunDefaults.STRANDED_THRESHOLD_MS
            // A run parked for the owner's approval waits up to the approval's own 24 h: at the
            // 30-minute stranded age it was reported as a crash while the card still worked.
            val approvalCutoff = nowMs - me.rerere.rikkahub.service.APPROVAL_TTL_MS
            val stranded = repository.findInFlight().filter { run ->
                val ageCutoff = if (run.status == AgentRunStatus.awaiting_approval.name) approvalCutoff else cutoff
                !me.rerere.rikkahub.service.LiveWork.isLive(me.rerere.rikkahub.service.LiveWork.Kind.LEDGER_RUN, run.id) &&
                    (run.updatedAtMs < ageCutoff ||
                        (run.status == AgentRunStatus.running.name && run.updatedAtMs < processStartMs))
            }
            if (stranded.isEmpty()) {
                logSafe { Log.i(TAG, "runRecovery: no stranded runs") }
                return@runCatching 0
            }
            val flipped = repository.markAllProcessLost(stranded.map { it.id })
            logSafe { Log.w(TAG, "runRecovery: flipped $flipped stranded run(s) to process_lost") }
            if (flipped > 0) {
                runCatching { notifyStranded(stranded) }
                    .onFailure { logSafe { Log.w(TAG, "notifyStranded failed", it) } }
            }
            flipped
        }.onFailure { logSafe { Log.w(TAG, "runRecovery failed", it) } }
            .getOrDefault(0)
    }

    companion object {
        const val CHANNEL_ID = "rikkahub_agent_run_recovery"

        /** Fixed id so subsequent boots replace, not stack, the aggregate notification. */
        private const val AGGREGATE_NOTIF_ID = Int.MAX_VALUE - 101

        /**
         * One notification for the whole sweep, summarised by kind — never one per row.
         * Fixed notification id so a subsequent boot replaces the prior aggregate rather
         * than stacking them.
         */
        private fun postAggregateNotification(context: Context, stranded: List<AgentRun>) {
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_ID,
                            "Autonomous run recovery",
                            NotificationManager.IMPORTANCE_DEFAULT,
                        )
                    )
                }
                val byKind = stranded.groupingBy { AgentRunKind.fromWire(it.kind)?.wire ?: it.kind }
                    .eachCount()
                val breakdown = byKind.entries.joinToString(", ") { "${it.value} ${it.key}" }
                val title = if (stranded.size == 1) {
                    "An autonomous run was interrupted"
                } else {
                    "${stranded.size} autonomous runs were interrupted"
                }
                val text = "The app was killed mid-run ($breakdown). " +
                    "If this keeps happening, check the battery whitelist and foreground service settings."
                val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setAutoCancel(true)
                try {
                    NotificationManagerCompat.from(context).notify(AGGREGATE_NOTIF_ID, builder.build())
                } catch (_: SecurityException) {
                    // POST_NOTIFICATIONS not granted - the in-app runs screen still shows these.
                }
            }.onFailure {
                // POST_NOTIFICATIONS not granted, or notifications restricted — non-fatal.
                logSafe { Log.w(TAG, "postAggregateNotification failed", it) }
            }
        }
    }
}

/**
 * Run a [android.util.Log] call inside a guard so JVM unit tests — where `android.util.Log`
 * is an unmocked stub that throws — don't crash before the code under test can return.
 * Mirrors `WorkflowActionRunner.logSafe`.
 */
private inline fun logSafe(block: () -> Unit) {
    runCatching { block() }
}
