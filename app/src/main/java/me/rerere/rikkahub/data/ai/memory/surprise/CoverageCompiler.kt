package me.rerere.rikkahub.data.ai.memory.surprise

import android.Manifest
import android.content.Context
import android.os.Build
import java.time.LocalDate
import java.time.ZoneId
import me.rerere.rikkahub.data.ai.tools.local.PermissionHelper
import me.rerere.rikkahub.data.db.dao.PhoneLogDao
import me.rerere.rikkahub.data.db.entity.ObservationCoverageEntity
import me.rerere.rikkahub.data.phone.PhoneDays
import me.rerere.rikkahub.data.phone.PhoneLogGate
import me.rerere.rikkahub.data.phone.PlaceVisitTracker
import me.rerere.rikkahub.data.phone.UsageEventLite
import me.rerere.rikkahub.data.phone.UsageKind
import me.rerere.rikkahub.data.phone.UsageSummary
import me.rerere.rikkahub.utils.hasUsageStatsPermission

/**
 * observation_coverage: how many minutes of a day each channel actually saw, so a gap reads as
 * "I wasn't watching", never as "nothing happened".
 */
object CoverageCompiler {
    const val PHONE_ON = "phone_on"
    const val PLACES = "places"
    const val CALLS = "calls"
    const val SMS = "sms"
    const val CALENDAR = "calendar"
    const val CHAT = "chat"
    const val USAGE = "usage"
    val CHANNELS = listOf(PHONE_ON, PLACES, CALLS, SMS, CALENDAR, CHAT, USAGE)

    private val SCREEN_KINDS = setOf(UsageKind.SCREEN_ON, UsageKind.SCREEN_OFF, UsageKind.SHUTDOWN)

    /** What the day's channels could see, gathered from the phone; [coverageRows] turns it into rows. */
    data class Inputs(
        val dayMinutes: Int,
        /** Screen-interactive minutes; null when the screen events cannot be read (no usage access, Android 8). */
        val phoneOnMinutes: Int?,
        val placesMinutes: Int,
        val callsGranted: Boolean,
        val smsGranted: Boolean,
        val calendarGranted: Boolean,
        /** Usage access granted and the usage summary switched on, so app_usage_day saw the day. */
        val usageLogged: Boolean,
    )

    /** Writes [day]'s coverage rows and returns channel to covered minutes. */
    suspend fun compile(context: Context, dao: PhoneLogDao, day: LocalDate): Map<String, Int> {
        val zone = ZoneId.systemDefault()
        val nowMs = System.currentTimeMillis()
        val dayStart = PhoneDays.startMs(day, zone)
        val dayEnd = PhoneDays.endMs(day, zone)
        val usageAccess = context.hasUsageStatsPermission()
        val settings = PhoneLogGate.settings()
        val inputs = Inputs(
            dayMinutes = PhoneDays.minutesIn(day, zone),
            phoneOnMinutes = if (usageAccess) screenMinutes(context, dayStart, minOf(dayEnd, nowMs)) else null,
            placesMinutes = PlaceVisitTracker.runningMinutes(context, dayStart, dayEnd, nowMs),
            callsGranted = PermissionHelper.hasRuntime(context, listOf(Manifest.permission.READ_CALL_LOG)),
            smsGranted = PermissionHelper.hasRuntime(context, listOf(Manifest.permission.READ_SMS)),
            calendarGranted = PermissionHelper.hasRuntime(context, listOf(Manifest.permission.READ_CALENDAR)),
            usageLogged = usageAccess && settings?.memoryUsageSummary == true,
        )
        return write(dao, day, inputs)
    }

    internal suspend fun write(dao: PhoneLogDao, day: LocalDate, inputs: Inputs): Map<String, Int> {
        val rows = coverageRows(day.toString(), inputs)
        for (row in rows) dao.upsertCoverage(row)
        return rows.associate { it.channel to it.coveredMinutes }
    }

    /** One row per channel. A gap note says why a channel saw less than the whole day. */
    fun coverageRows(day: String, inputs: Inputs): List<ObservationCoverageEntity> {
        val full = inputs.dayMinutes
        fun row(channel: String, minutes: Int, gap: String?) =
            ObservationCoverageEntity(day = day, channel = channel, coveredMinutes = minutes.coerceIn(0, full), gapNote = gap)
        fun whole(granted: Boolean) = if (granted) full else 0
        return listOf(
            // Screen-off time is not a gap: the screen events still saw it.
            row(PHONE_ON, inputs.phoneOnMinutes ?: 0, if (inputs.phoneOnMinutes == null) "screen events unreadable" else null),
            row(PLACES, inputs.placesMinutes, if (inputs.placesMinutes < full) "places log off" else null),
            row(CALLS, whole(inputs.callsGranted), if (inputs.callsGranted) null else "no call log permission"),
            row(SMS, whole(inputs.smsGranted), if (inputs.smsGranted) null else "no SMS permission"),
            row(CALENDAR, whole(inputs.calendarGranted), if (inputs.calendarGranted) null else "no calendar permission"),
            row(CHAT, full, null),
            row(USAGE, whole(inputs.usageLogged), if (inputs.usageLogged) null else "no usage access or summary off"),
        )
    }

    /**
     * Minutes of [dayStart, dayEnd) the screen was interactive. A day whose first screen event is
     * "off" had the screen on since before it; a screen still on at the end counts to [dayEnd].
     */
    fun interactiveMinutes(events: List<UsageEventLite>, dayStart: Long, dayEnd: Long): Int {
        var onSince: Long? = null
        var seen = false
        var totalMs = 0L
        fun add(from: Long, to: Long) {
            val start = maxOf(from, dayStart)
            val end = minOf(to, dayEnd)
            if (end > start) totalMs += end - start
        }
        for (e in events.sortedBy { it.atMs }) {
            if (e.kind !in SCREEN_KINDS) continue
            when (e.kind) {
                UsageKind.SCREEN_ON -> {
                    if (onSince == null) onSince = e.atMs
                }
                UsageKind.SCREEN_OFF -> {
                    val since = onSince
                    if (since != null) add(since, e.atMs) else if (!seen) add(Long.MIN_VALUE, e.atMs)
                    onSince = null
                }
                else -> {
                    onSince?.let { add(it, e.atMs) }
                    onSince = null
                }
            }
            seen = true
        }
        onSince?.let { add(it, dayEnd) }
        return (totalMs / 60_000L).toInt()
    }

    private fun screenMinutes(context: Context, dayStart: Long, dayEnd: Long): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        if (dayEnd <= dayStart) return 0
        val events = UsageSummary.readEvents(context, dayStart - UsageSummary.LOOKBACK_MS, dayEnd, SCREEN_KINDS) ?: return null
        return interactiveMinutes(events, dayStart, dayEnd)
    }
}
