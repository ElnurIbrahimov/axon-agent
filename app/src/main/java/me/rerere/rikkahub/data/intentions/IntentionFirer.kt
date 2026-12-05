package me.rerere.rikkahub.data.intentions

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.R
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
import me.rerere.rikkahub.data.db.entity.IntentionCueEntity
import me.rerere.rikkahub.service.EXTRA_OPEN_COMMITMENTS
import me.rerere.rikkahub.utils.NotificationConfig
import me.rerere.rikkahub.utils.NotificationUtil
import me.rerere.rikkahub.workflow.trigger.CalendarSoonEvent
import me.rerere.rikkahub.workflow.trigger.calendarEventDue
import me.rerere.rikkahub.workflow.trigger.queryUpcomingCalendarEvents

private const val TAG = "IntentionFirer"

/** What matched. Nothing from the source (no message text, no sender) is carried beyond this. */
internal sealed interface CueMatch {
    val atMs: Long

    data class Person(override val atMs: Long) : CueMatch
    data class App(override val atMs: Long) : CueMatch
    data class WifiCharging(override val atMs: Long) : CueMatch
    data class Calendar(override val atMs: Long, val eventTitle: String, val beginMs: Long) : CueMatch
    data class Place(override val atMs: Long) : CueMatch
}

internal sealed interface FireOutcome {
    data object Fired : FireOutcome
    /** Fired at night; the reminder is posted at 08:00. */
    data object Deferred : FireOutcome
    /** Not now: a "not now" pause, he still has it in mind, or (when asked) the night. */
    data class Held(val untilMs: Long) : FireOutcome
    /** Not armed, gone, or another match got there first. */
    data object Skipped : FireOutcome
}

/** The hourly nudge pass sees events this far ahead. */
private const val CALENDAR_LOOKAHEAD_MS = 2L * 60 * 60 * 1000 + 60_000L

/** The pass runs hourly, so a calendar cue never looks less than an hour ahead. */
private const val CALENDAR_PASS_MINUTES = 60

/**
 * The next event a calendar cue fires for: its title contains the cue's words (folded; no words
 * = any event) and it starts within max(minutesBefore, 60) minutes.
 */
internal fun calendarCueDue(spec: CueSpec, events: List<CalendarSoonEvent>, nowMs: Long): CalendarSoonEvent? {
    val wanted = foldForMatch(spec.titleContains?.trim().orEmpty())
    val matching = if (wanted.isEmpty()) events else events.filter { foldForMatch(it.title).contains(wanted) }
    val minutes = maxOf(spec.minutesBefore ?: CALENDAR_PASS_MINUTES, CALENDAR_PASS_MINUTES)
    return calendarEventDue(matching, nowMs, minutes, alreadyFired = emptySet())
}

/**
 * Turns a cue match into a reminder (memory plan 2): checks the commitment is still open, asks
 * [LikelyForgotten] whether to speak, applies the lifecycle, and posts on the "Reminders when
 * something happens" channel with Done / Not now / Never. Tapping opens the Commitments page.
 */
class IntentionFirer(
    private val context: Context,
    private val intentions: Intentions,
    private val settingsStore: SettingsStore,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    internal suspend fun onMatch(commitmentId: String, match: CueMatch, holdAtNight: Boolean = false): FireOutcome {
        val row = intentions.cue(commitmentId) ?: return FireOutcome.Skipped
        if (row.state != CueStates.ARMED) return FireOutcome.Skipped
        val spec = row.spec() ?: return FireOutcome.Skipped
        val commitment = intentions.activeCommitment(commitmentId)
        if (commitment == null) {
            intentions.answer(commitmentId, CueEvent.CommitmentClosed)
            return FireOutcome.Skipped
        }
        row.cooldownUntil?.let { until -> if (until > match.atMs) return FireOutcome.Held(until) }
        val now = clock()
        val decision = LikelyForgotten.decide(row, now)
        when (decision) {
            is LikelyForgotten.Decision.Silent -> return FireOutcome.Held(decision.untilMs)
            is LikelyForgotten.Decision.Defer -> if (holdAtNight) return FireOutcome.Held(decision.untilMs)
            LikelyForgotten.Decision.Remind -> Unit
        }
        val fired = intentions.transition(commitmentId, CueEvent.Matched(match.atMs)) ?: return FireOutcome.Skipped
        if (fired.state != CueStates.FIRED) return FireOutcome.Skipped
        if (decision is LikelyForgotten.Decision.Defer) {
            IntentionCueWorker.enqueuePost(context, commitmentId, decision.untilMs - now)
            return FireOutcome.Deferred
        }
        post(fired, spec, commitment, match, firedAtLabel = null)
        return FireOutcome.Fired
    }

    /** The 08:00 post of a cue that fired at night (still fired, commitment still open). */
    internal suspend fun postDeferred(commitmentId: String) {
        val row = intentions.cue(commitmentId) ?: return
        if (row.state != CueStates.FIRED) return
        val spec = row.spec() ?: return
        val commitment = intentions.activeCommitment(commitmentId)
        if (commitment == null) {
            intentions.answer(commitmentId, CueEvent.CommitmentClosed)
            return
        }
        post(row, spec, commitment, match = null, firedAtLabel = row.firedAt?.let { timeLabel(it) })
    }

    /** Armed calendar cues, checked inside the hourly commitment nudge pass. Never throws. */
    suspend fun calendarPass(nowMs: Long) {
        try {
            val cues = intentions.armedSnapshot().filter { it.second.type == CueTypes.CALENDAR }
            if (cues.isEmpty()) return
            val events = queryUpcomingCalendarEvents(context, nowMs, nowMs + CALENDAR_LOOKAHEAD_MS)
            if (events.isEmpty()) return
            for ((row, spec) in cues) {
                val event = calendarCueDue(spec, events, nowMs) ?: continue
                onMatch(row.commitmentId, CueMatch.Calendar(nowMs, event.title, event.beginMs))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "calendar cue pass failed", e)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun post(
        row: IntentionCueEntity,
        spec: CueSpec,
        commitment: CommitmentEntity,
        match: CueMatch?,
        firedAtLabel: String?,
    ) {
        if (!NotificationUtil.hasNotificationPermission(context)) {
            Log.i(TAG, "no notification permission; reminder for ${row.commitmentId} not shown")
            return
        }
        ensureChannel()
        val hide = hideOnLockScreen()
        val id = row.commitmentId
        val config = NotificationConfig().apply {
            title = cueLine(spec, match, live = firedAtLabel == null)
            content = context.getString(R.string.intention_you_wanted, commitment.text)
            subText = firedAtLabel
            category = NotificationCompat.CATEGORY_REMINDER
            contentIntent = openCommitments()
            autoCancel = true
            useBigTextStyle = true
            // The promise text stays off the lock screen when asked.
            if (hide) {
                publicTitle = context.getString(R.string.app_name)
                publicContent = context.getString(R.string.notification_locked_hidden)
            }
            actions = listOf(
                action(R.string.notif_action_done, id, IntentionReceiver.ANSWER_DONE),
                action(R.string.intention_action_not_now, id, IntentionReceiver.ANSWER_NOT_NOW),
                action(R.string.intention_action_never, id, IntentionReceiver.ANSWER_NEVER),
            )
        }
        // Swiping it away counts as "not now", so the cue comes back instead of staying fired.
        val notification = NotificationUtil.buildNotification(context, CHANNEL_ID, config)
            .setDeleteIntent(IntentionReceiver.answerIntent(context, id, IntentionReceiver.ANSWER_DISMISSED))
            .build()
        NotificationManagerCompat.from(context).notify(tagOf(id), NOTIFICATION_ID, notification)
    }

    private fun cueLine(spec: CueSpec, match: CueMatch?, live: Boolean): String = when (spec.type) {
        CueTypes.PERSON -> context.getString(
            if (live) R.string.intention_cue_person_now else R.string.intention_cue_person,
            spec.person ?: spec.aliases.firstOrNull().orEmpty(),
        )
        CueTypes.APP -> context.getString(R.string.intention_cue_app, spec.appLabel ?: appLabel(spec.pkg))
        CueTypes.CALENDAR -> {
            val event = match as? CueMatch.Calendar
            context.getString(
                R.string.intention_cue_calendar,
                event?.eventTitle ?: spec.titleContains.orEmpty(),
                timeLabel(event?.beginMs ?: clock()),
            )
        }
        CueTypes.PLACE -> context.getString(R.string.intention_cue_place, spec.placeLabel ?: spec.placeKey.orEmpty())
        CueTypes.WIFI_CHARGING -> context.getString(R.string.intention_cue_wifi)
        // Topic cues speak through the chat, not a notification.
        else -> context.getString(R.string.app_name)
    }

    private fun appLabel(pkg: String?): String {
        if (pkg.isNullOrBlank()) return ""
        return try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (e: PackageManager.NameNotFoundException) {
            Log.d(TAG, "no label for $pkg", e)
            pkg
        }
    }

    private fun timeLabel(ms: Long): String = android.text.format.DateFormat.getTimeFormat(context).format(Date(ms))

    private suspend fun hideOnLockScreen(): Boolean = try {
        settingsStore.settingsFlowRaw.first().displaySetting.hideNotificationContentOnLockScreen
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "settings unreadable; hiding the reminder on the lock screen", e)
        true
    }

    private fun ensureChannel() {
        val manager = NotificationManagerCompat.from(context)
        if (manager.getNotificationChannelCompat(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(context.getString(R.string.intention_channel_name))
                .build(),
        )
    }

    private fun openCommitments(): PendingIntent = PendingIntent.getActivity(
        context,
        NOTIFICATION_ID,
        Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_COMMITMENTS, true)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun action(label: Int, commitmentId: String, answer: String) =
        NotificationCompat.Action.Builder(0, context.getString(label), IntentionReceiver.answerIntent(context, commitmentId, answer))
            .build()

    companion object {
        const val CHANNEL_ID = "intention_reminders"
        const val NOTIFICATION_ID = 7_520

        fun tagOf(commitmentId: String) = "intention:$commitmentId"

        fun cancel(context: Context, commitmentId: String) {
            NotificationManagerCompat.from(context).cancel(tagOf(commitmentId), NOTIFICATION_ID)
        }
    }
}
