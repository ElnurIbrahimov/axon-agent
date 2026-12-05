package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.data.commitments.CommitmentAlarms
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.CommitmentDao
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.time.Instant
import java.time.ZoneId

private const val TAG = "CommitmentDueAlarm"

/** How late a due alarm may arrive and still ring (Doze, a slow boot); later ones leave it to the hourly pass. */
private const val DUE_RING_LATE_MS = 6 * 60 * 60 * 1000L

/** How early it may arrive (the clock moved) and still ring. */
private const val DUE_RING_EARLY_MS = 60_000L

/** A time the extractor guessed rings only in waking hours, from 08:00 to 22:00 local time. */
private const val WAKING_FROM_HOUR = 8
private const val WAKING_UNTIL_HOUR = 22

/**
 * The commitments whose due time he set himself (no schema change: a small set on the phone). Any
 * other row counts as guessed: one the extractor dated, one from before this set existed, one
 * restored from a backup.
 */
private const val OWN_PREFS = "commitment_due_own"
private const val OWN_KEY = "ids"

/**
 * When a to-do due at [dueAt] rings: at its time when he set it; a time the extractor [guessed]
 * before 08:00 is moved to 08:00 that day (a guessed time after 22:00 rings at its time, silently).
 */
internal fun dueRingTime(dueAt: Long, guessed: Boolean, zone: ZoneId = ZoneId.systemDefault()): Long {
    if (!guessed) return dueAt
    val at = Instant.ofEpochMilli(dueAt).atZone(zone)
    return if (at.hour < WAKING_FROM_HOUR) at.toLocalDate().atTime(WAKING_FROM_HOUR, 0).atZone(zone).toInstant().toEpochMilli() else dueAt
}

/** A ring at [atMs] for a time the extractor [guessed] outside 08:00-22:00 makes no sound. */
internal fun ringsSilently(atMs: Long, guessed: Boolean, zone: ZoneId = ZoneId.systemDefault()): Boolean {
    if (!guessed) return false
    val hour = Instant.ofEpochMilli(atMs).atZone(zone).hour
    return hour < WAKING_FROM_HOUR || hour >= WAKING_UNTIL_HOUR
}

/** Snooze on a to-do's own ring or on the grouped nudge pushes it three hours out ([snoozeUntil]). */
internal const val COMMITMENT_SNOOZE_MS = 3L * 60 * 60 * 1000

/**
 * Where a notification Snooze puts a to-do: [COMMITMENT_SNOOZE_MS] out, or the next 08:00 when that
 * would land outside 08:00-22:00. His own to-dos ring at their time with sound, so a Snooze at 21:30
 * used to ring at 00:30.
 */
internal fun snoozeUntil(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
    val at = Instant.ofEpochMilli(nowMs + COMMITMENT_SNOOZE_MS).atZone(zone)
    if (at.hour in WAKING_FROM_HOUR until WAKING_UNTIL_HOUR) return at.toInstant().toEpochMilli()
    val day = if (at.hour >= WAKING_UNTIL_HOUR) at.toLocalDate().plusDays(1) else at.toLocalDate()
    return day.atTime(WAKING_FROM_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
}

/** T2: each dated to-do's own exact alarm, through [ExactAlarmScheduler] ([schedule]: a test may slow it). */
class CommitmentDueAlarms(
    private val context: Context,
    private val schedule: (id: String, ringAt: Long) -> Unit = { id, ringAt ->
        ExactAlarmScheduler.scheduleCommitment(context.applicationContext, id, ringAt)
    },
) : CommitmentAlarms {
    /**
     * Marking, reading the mark and scheduling are one step under [lock]: a re-arm that read his
     * just-added row as guessed lands wholly before his own arm, never after it.
     */
    override fun arm(id: String, dueAt: Long, guessed: Boolean?) = synchronized(lock) {
        if (guessed != null) markOwn(context, id, own = !guessed)
        schedule(id, dueRingTime(dueAt, isGuessed(context, id)))
    }

    override fun cancel(id: String) {
        ExactAlarmScheduler.cancelCommitment(context.applicationContext, id)
    }

    override fun forget(id: String) {
        cancel(id)
        markOwn(context, id, own = false)
    }

    companion object {
        private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(OWN_PREFS, Context.MODE_PRIVATE)

        /** Whether commitment [id]'s due time counts as guessed: true unless he set it himself. */
        fun isGuessed(context: Context, id: String): Boolean = id !in prefs(context).getStringSet(OWN_KEY, emptySet()).orEmpty()

        /** One writer at a time: his add and an extraction finishing together must not lose a mark, nor a re-arm land after his arm. */
        private val lock = Any()

        private fun markOwn(context: Context, id: String, own: Boolean) = synchronized(lock) {
            val ids = prefs(context).getStringSet(OWN_KEY, emptySet()).orEmpty().toMutableSet()
            val changed = if (own) ids.add(id) else ids.remove(id)
            if (changed) prefs(context).edit { putStringSet(OWN_KEY, ids) }
        }
    }
}

/** How far ahead boot and the hourly pass arm dated to-dos' alarms again (a day and an hour). */
private const val REARM_HORIZON_MS = 25 * 60 * 60 * 1000L

/**
 * Arms again the alarms a reboot, an update or a clock change cleared or moved: every open or
 * snoozed to-do due in the next [REARM_HORIZON_MS], through the same arming as the store (a guessed
 * time keeps its waking hours). Arming replaces a to-do's alarm, so a second call changes nothing.
 */
internal suspend fun rearmCommitmentDueAlarms(context: Context, dao: CommitmentDao, nowMs: Long = System.currentTimeMillis()) {
    val alarms = CommitmentDueAlarms(context)
    dao.activeDueBetween(nowMs, nowMs + REARM_HORIZON_MS).forEach { row -> row.dueAt?.let { alarms.arm(row.id, it) } }
}

/**
 * Whether [row]'s alarm should ring at [nowMs]: still open (an elapsed snooze is reopened first)
 * and still due about now ([ringAt]: its due time, or the waking-hours time it was moved to). A row
 * done, dropped, given a later time, or one a reboot left far behind does not ring.
 */
internal fun commitmentRingsNow(row: CommitmentEntity, nowMs: Long, ringAt: Long = row.dueAt ?: 0L): Boolean {
    val due = row.dueAt ?: return false
    return row.status == CommitmentStatus.OPEN && due <= nowMs + DUE_RING_EARLY_MS && ringAt >= nowMs - DUE_RING_LATE_MS
}

/**
 * A dated to-do's alarm went off: the nudge notification (Done, Snooze) for that one row. A time he
 * set rings when he said; a time the extractor guessed rings in waking hours (silently outside
 * them). Nudges switched off or automations paused keep it quiet, as they do the hourly pass. The
 * row is stamped, so the hourly pass does not nudge it again today.
 */
internal object CommitmentDueRinger : KoinComponent {
    private val dao: CommitmentDao by inject()
    private val settingsStore: SettingsStore by inject()

    suspend fun ring(context: Context, id: String, nowMs: Long = System.currentTimeMillis()) {
        bootRestoreGate.await()
        ringCommitmentDue(context, dao, settingsStore.settingsFlowRaw.first(), id, nowMs, CommitmentDueAlarms.isGuessed(context, id))
    }
}

/** [CommitmentDueRinger.ring] once the settings are read: the gates, the post and the stamp. */
internal suspend fun ringCommitmentDue(
    context: Context,
    dao: CommitmentDao,
    settings: me.rerere.rikkahub.data.datastore.Settings,
    id: String,
    nowMs: Long,
    guessed: Boolean = false,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    if (automationsPaused(settings, nowMs) || !settings.commitmentNudgesEnabled) return
    dao.reopenDueSnoozes(nowMs)
    val row = dao.get(id) ?: return
    val due = row.dueAt
    if (due == null || !commitmentRingsNow(row, nowMs, dueRingTime(due, guessed, zone))) {
        Log.i(TAG, "due alarm for $id is stale (status ${row.status}); not ringing")
        return
    }
    val silent = ringsSilently(nowMs, guessed, zone)
    if (postCommitmentNudge(context, listOf(row), settings.displaySetting.hideNotificationContentOnLockScreen, tag = row.id, silent = silent)) {
        dao.markNudged(listOf(id), nowMs)
    }
}
