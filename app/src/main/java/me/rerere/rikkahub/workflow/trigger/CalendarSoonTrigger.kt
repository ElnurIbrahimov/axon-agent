package me.rerere.rikkahub.workflow.trigger

import android.content.Context
import android.provider.CalendarContract
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.tools.local.hasCalendarReadPermission
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/** One upcoming calendar event, the unit the due-scan reasons over. */
internal data class CalendarSoonEvent(val eventId: Long, val beginMs: Long, val title: String)

/**
 * Pure due-scan: the earliest event starting inside (now, now + minutes]
 * that has not fired yet. [alreadyFired] holds "eventId@beginMs" keys.
 */
internal fun calendarEventDue(
    events: List<CalendarSoonEvent>,
    nowMs: Long,
    minutesBefore: Int,
    alreadyFired: Set<String>,
    lateGraceMs: Long = 0L,
): CalendarSoonEvent? {
    val windowEnd = nowMs + minutesBefore.coerceIn(1, 120) * 60_000L
    return events
        .filter { it.beginMs in (nowMs + 1 - lateGraceMs)..windowEnd && "${it.eventId}@${it.beginMs}" !in alreadyFired }
        .minByOrNull { it.beginMs }
}

/** How far past the start a late wake-up (Doze, a busy device) still fires the event. */
internal const val CALENDAR_LATE_GRACE_MS = 5L * 60_000L

/** How far past its own window a scan looks: one scan interval plus slack. */
internal const val CALENDAR_SCAN_LOOKAHEAD_MS = 17L * 60_000L

/**
 * The delay until the next unfired event's fire time (its start minus [minutesBefore]), when
 * that time falls before the next scan could see it; null when there is none. The 15-minute
 * scan alone missed any event whose window opened and closed between two scans: about a third
 * of events with 10 minutes before.
 */
internal fun calendarNextWakeDelay(
    events: List<CalendarSoonEvent>,
    nowMs: Long,
    minutesBefore: Int,
    alreadyFired: Set<String>,
): Long? {
    val before = minutesBefore.coerceIn(1, 120) * 60_000L
    return events
        .filter { "${it.eventId}@${it.beginMs}" !in alreadyFired }
        .map { it.beginMs - before - nowMs }
        .filter { it in 1..CALENDAR_SCAN_LOOKAHEAD_MS }
        .minOrNull()
}

/** Permission-gated Instances query mirroring CalendarTool's projection. */
internal fun queryUpcomingCalendarEvents(
    context: Context,
    fromMs: Long,
    toMs: Long,
): List<CalendarSoonEvent> {
    if (!hasCalendarReadPermission(context)) return emptyList()
    val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
        .appendPath(fromMs.toString())
        .appendPath(toMs.toString())
        .build()
    val events = mutableListOf<CalendarSoonEvent>()
    runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(
                CalendarContract.Instances.EVENT_ID,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.TITLE,
            ),
            null,
            null,
            "${CalendarContract.Instances.BEGIN} ASC",
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.EVENT_ID)
            val beginIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.BEGIN)
            val titleIdx = cursor.getColumnIndexOrThrow(CalendarContract.Instances.TITLE)
            while (cursor.moveToNext()) {
                events += CalendarSoonEvent(
                    eventId = cursor.getLong(idIdx),
                    beginMs = cursor.getLong(beginIdx),
                    title = cursor.getString(titleIdx).orEmpty(),
                )
            }
        }
    }
    return events
}

/**
 * Fire-once bookkeeping, per workflow: "workflowId:eventId@beginMs" keys. The mark used to be
 * per event, so the first calendar workflow to fire for an event silenced every other one.
 */
internal class CalendarSoonSeenStore(context: Context) {
    private val prefs = context.getSharedPreferences("workflow_calendar_seen", Context.MODE_PRIVATE)

    fun keys(): Set<String> = prefs.getStringSet(KEY, emptySet()).orEmpty()

    /** The "eventId@beginMs" keys [workflowId] has fired for (an older install's unscoped keys count for all). */
    fun keysFor(workflowId: String): Set<String> = keys().mapNotNullTo(mutableSetOf()) { key ->
        when {
            key.startsWith("$workflowId:") -> key.removePrefix("$workflowId:")
            ':' !in key -> key
            else -> null
        }
    }

    /**
     * Marks [eventKey] fired for [workflowId] and returns true, or returns false when it already
     * was: the check and the mark are one step, so two scans running together fire it once.
     */
    fun claim(workflowId: String, eventKey: String, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(LOCK) {
        if (eventKey in keysFor(workflowId)) return false
        remember(workflowId, eventKey, nowMs)
        true
    }

    /** Drops a [claim] whose fire failed or was cancelled, so the next scan can fire it. */
    fun forget(workflowId: String, eventKey: String): Unit = synchronized(LOCK) {
        prefs.edit { putStringSet(KEY, keys() - "$workflowId:$eventKey") }
    }

    private fun remember(workflowId: String, eventKey: String, nowMs: Long) {
        // Events that began more than a day ago can never be due again.
        val current = keys().filterTo(mutableSetOf()) { key ->
            (key.substringAfterLast('@').toLongOrNull() ?: 0L) > nowMs - DAY_MS
        }
        current += "$workflowId:$eventKey"
        // Cap for a runaway calendar (thousands of events in a day); clearing is safe, the
        // next scan re-arms the nearest future event.
        val trimmed = if (current.size > MAX_SEEN) setOf("$workflowId:$eventKey") else current
        prefs.edit { putStringSet(KEY, trimmed) }
    }

    private companion object {
        const val KEY = "seen"
        const val MAX_SEEN = 200
        const val DAY_MS = 24L * 60L * 60L * 1000L
        val LOCK = Any()
    }
}

/**
 * Per-workflow 15-minute scan. WorkManager does the cadence; the family
 * owns the due-check + dedup so the engine callback stays identical to other families.
 */
internal class CalendarSoonTriggerFamily(
    private val context: Context,
    private val scope: CoroutineScope,
    /** The workflow's stored row, null when it is gone; throws when the read fails. */
    private val lookup: suspend (String) -> me.rerere.rikkahub.workflow.repository.WorkflowRepository.Loaded? =
        { TimeCronWorkerHelper.repositoryRead(it) },
) : WorkflowTriggerFamily {

    @Volatile private var lastSnapshot: List<WorkflowDefinition> = emptyList()
    @Volatile private var fireCallback: TriggerFireCallback? = null
    private val seenStore by lazy { CalendarSoonSeenStore(context) }

    override val name = "calendar_soon"

    override fun handles(spec: TriggerSpec): Boolean = spec is TriggerSpec.CalendarEventSoon

    override suspend fun sync(matching: List<WorkflowDefinition>, callback: TriggerFireCallback) {
        fireCallback = callback
        val previous = lastSnapshot.associateBy { it.id }
        val current = matching.associateBy { it.id }
        for (id in previous.keys - current.keys) {
            cancelWork(id)
            cancelWake(id)
        }
        // The scan request is the same for every calendar workflow (the worker reads the
        // trigger at scan time), so an already-armed scan is always kept: replacing it on a
        // cold start cancelled a fire that was running at that moment.
        for (id in current.keys - previous.keys) scheduleWork(current.getValue(id))
        lastSnapshot = matching
    }

    override suspend fun shutdown() {
        for (wf in lastSnapshot) cancelWork(wf.id)
        for (wf in lastSnapshot) cancelWake(wf.id)
        lastSnapshot = emptyList()
        fireCallback = null
    }

    private fun cancelWork(workflowId: String) {
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(workName(workflowId)) }
            .onFailure { android.util.Log.w(TAG, "calendar_soon: cancel failed for $workflowId", it) }
    }

    private fun scheduleWork(wf: WorkflowDefinition) {
        val req = PeriodicWorkRequestBuilder<WorkflowCalendarSoonWorker>(15, TimeUnit.MINUTES)
            .setInputData(workDataOf(KEY_WORKFLOW_ID to wf.id))
            .setConstraints(Constraints.NONE)
            .build()
        runCatching {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                workName(wf.id), ExistingPeriodicWorkPolicy.KEEP, req,
            )
        }.onFailure { android.util.Log.w(TAG, "calendar_soon: enqueue failed for ${wf.id}", it) }
    }

    private fun cancelWake(workflowId: String) {
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(wakeName(workflowId)) }
            .onFailure { android.util.Log.w(TAG, "calendar_soon: wake cancel failed for $workflowId", it) }
    }

    /** A one-shot scan at the next event's fire time. Replaces the previous one. */
    private fun scheduleWake(workflowId: String, delayMs: Long) {
        val req = androidx.work.OneTimeWorkRequestBuilder<WorkflowCalendarSoonWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_WORKFLOW_ID to workflowId))
            .build()
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(wakeName(workflowId), androidx.work.ExistingWorkPolicy.REPLACE, req)
        }.onFailure { android.util.Log.w(TAG, "calendar_soon: wake enqueue failed for $workflowId", it) }
    }

    /** Internal - called from [WorkflowCalendarSoonWorker]. */
    suspend fun onWorkerFired(workflowId: String) {
        // The old `fireCallback ?: return` ran before the workflow/event
        // resolution below; a cold-start scan then dropped the fire outright. Resolve
        // first, and treat a null callback as "retry next scan" (the 15-min periodic
        // worker re-runs; never mark the event as seen when nothing could fire).
        val wf = lastSnapshot.firstOrNull { it.id == workflowId }
            ?: run {
                val loaded = try {
                    lookup(workflowId)
                } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A failed read is not a deleted workflow: keep the scan, the next one tries again.
                    android.util.Log.w(TAG, "calendar_soon: could not read $workflowId; the next scan tries again", e)
                    return
                }
                if (loaded == null || !loaded.entity.enabled) {
                    // Deleted or switched off while no registry was watching (a restore, a
                    // kill): nothing will cancel this scan, so it stops itself here instead of
                    // waking the phone every 15 minutes for nothing.
                    android.util.Log.i(TAG, "calendar_soon: $workflowId is gone or off; its scan is cancelled")
                    cancelWork(workflowId)
                    cancelWake(workflowId)
                    return
                }
                loaded.definition
            }
        val spec = wf.trigger as? TriggerSpec.CalendarEventSoon ?: return
        val now = System.currentTimeMillis()
        if (!hasCalendarReadPermission(context)) return
        val before = spec.minutesBefore.coerceIn(1, 120) * 60_000L
        val events = queryUpcomingCalendarEvents(context, now - CALENDAR_LATE_GRACE_MS, now + before + CALENDAR_SCAN_LOOKAHEAD_MS)
        val seen = seenStore.keysFor(wf.id)
        val due = calendarEventDue(events, now, spec.minutesBefore, seen, CALENDAR_LATE_GRACE_MS)
        if (due != null) fireDue(wf, spec, due)
        // Last, after the fire: replacing the wake-up cancels it when this scan is that wake-up.
        calendarNextWakeDelay(events, now, spec.minutesBefore, seen)?.let { scheduleWake(wf.id, it) }
    }

    private suspend fun fireDue(wf: WorkflowDefinition, spec: TriggerSpec.CalendarEventSoon, due: CalendarSoonEvent) {
        val cb = fireCallback
        if (cb == null) {
            // Do NOT remember: the next scan can still fire within the minutesBefore window
            // once the registry is up.
            android.util.Log.w(TAG, "calendar_soon: no fire callback for ${wf.id}; next scan retries")
            return
        }
        // Claimed before the fire, so the periodic scan and the wake-up running together fire
        // the event once; a fire cancelled or failed part-way gives the claim back and stays
        // eligible for the next scan inside the window.
        val eventKey = "${due.eventId}@${due.beginMs}"
        if (!seenStore.claim(wf.id, eventKey)) return
        try {
            val payload = kotlinx.serialization.json.buildJsonObject {
                put("title", due.title)
                put("begin_ms", due.beginMs)
                put("minutes_before", spec.minutesBefore)
            }
            cb.onFire(wf.id, spec, payload)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            seenStore.forget(wf.id, eventKey)
            throw cancelled
        } catch (failure: Throwable) {
            seenStore.forget(wf.id, eventKey)
            android.util.Log.w(TAG, "calendar_soon: fire failed for ${wf.id}", failure)
        }
    }

    companion object {
        private const val TAG = "WorkflowTrigger"
        const val KEY_WORKFLOW_ID = "workflow_id"
        fun workName(workflowId: String) = "wf_calendar_soon_$workflowId"
        fun wakeName(workflowId: String) = "wf_calendar_soon_at_$workflowId"
    }
}

/** WorkManager entry point for [CalendarSoonTriggerFamily]. */
class WorkflowCalendarSoonWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {

    private val registry: TriggerRegistry by inject()

    override suspend fun doWork(): Result {
        // Same cold-start gate as WorkflowTimeCronWorker.
        me.rerere.rikkahub.bootRestoreGate.await()
        val workflowId = inputData.getString(CalendarSoonTriggerFamily.KEY_WORKFLOW_ID) ?: return Result.failure()
        registry.fireFromCalendarWorker(workflowId)
        return Result.success()
    }
}
