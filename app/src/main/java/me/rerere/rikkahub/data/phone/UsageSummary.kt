package me.rerere.rikkahub.data.phone

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.time.LocalDate
import java.time.ZoneId
import me.rerere.rikkahub.data.db.dao.PhoneLogDao
import me.rerere.rikkahub.data.db.entity.AppUsageDayEntity
import me.rerere.rikkahub.utils.hasUsageStatsPermission

private const val TAG = "UsageSummary"

/** The usage events the day logs read, mapped off the platform types so the math stays pure. */
enum class UsageKind { FOREGROUND, BACKGROUND, SCREEN_ON, SCREEN_OFF, SHUTDOWN }

/** One usage event. [className] is the activity, so two activities of one app pair correctly. */
data class UsageEventLite(
    val packageName: String,
    val kind: UsageKind,
    val atMs: Long,
    val className: String? = null,
)

/**
 * The app usage day log (app_usage_day): per app per local day, foreground time, launches and the
 * first and last moment it was in use, summarised from UsageStatsManager.queryEvents. Needs the
 * "Usage access" special permission and the owner's usage-summary switch.
 */
object UsageSummary {
    /** Events this long before midnight are read too, so an app open across midnight pairs up. */
    const val LOOKBACK_MS = 2 * 60 * 60_000L

    /** Back in the foreground this soon after leaving (an in-app screen change) is not a new launch. */
    const val RELAUNCH_GAP_MS = 2_000L

    private val APP_KINDS = setOf(UsageKind.FOREGROUND, UsageKind.BACKGROUND, UsageKind.SHUTDOWN)

    /** Writes [day]'s rows and returns how many apps it saw; 0 without usage access or with the switch off. */
    suspend fun summarize(context: Context, dao: PhoneLogDao, day: LocalDate): Int {
        val nowMs = System.currentTimeMillis()
        val settings = PhoneLogGate.settings()
        if (settings == null || !PhoneLogGate.usageOn(settings, nowMs)) return 0
        return summarizeWith(
            dao = dao,
            day = day,
            zone = ZoneId.systemDefault(),
            nowMs = nowMs,
            hasAccess = context.hasUsageStatsPermission(),
        ) { from, to -> readEvents(context, from, to, APP_KINDS) }
    }

    internal suspend fun summarizeWith(
        dao: PhoneLogDao,
        day: LocalDate,
        zone: ZoneId,
        nowMs: Long,
        hasAccess: Boolean,
        read: (Long, Long) -> List<UsageEventLite>?,
    ): Int {
        if (!hasAccess) return 0
        val dayStart = PhoneDays.startMs(day, zone)
        val dayEnd = minOf(PhoneDays.endMs(day, zone), nowMs)
        if (dayEnd <= dayStart) return 0
        val events = read(dayStart - LOOKBACK_MS, dayEnd) ?: return 0
        val rows = usageFromEvents(events, dayStart, dayEnd, day.toString())
        for (row in rows) dao.upsertUsage(row)
        return rows.size
    }

    /**
     * Pairs foreground/background events per app (an app is in the foreground while any of its
     * activities is), clamps every stretch to [dayStart, dayEnd), and counts a launch for each
     * time the app comes to the foreground inside the day. An app whose first event is a
     * background one was already open, so it counts from [dayStart]; one still open at the end
     * counts to [dayEnd]. Rows with no time and no launch are dropped.
     */
    fun usageFromEvents(
        events: List<UsageEventLite>,
        dayStart: Long,
        dayEnd: Long,
        day: String = PhoneDays.dayOf(dayStart).toString(),
    ): List<AppUsageDayEntity> {
        val apps = LinkedHashMap<String, AppTally>()
        for (e in events.sortedBy { it.atMs }) {
            when (e.kind) {
                UsageKind.FOREGROUND -> apps.getOrPut(e.packageName) { AppTally() }
                    .resumed(e.className.orEmpty(), e.atMs, dayStart, dayEnd)
                UsageKind.BACKGROUND -> apps.getOrPut(e.packageName) { AppTally() }
                    .paused(e.className.orEmpty(), e.atMs, dayStart, dayEnd)
                UsageKind.SHUTDOWN -> apps.values.forEach { it.closeAll(e.atMs, dayStart, dayEnd) }
                UsageKind.SCREEN_ON, UsageKind.SCREEN_OFF -> Unit
            }
        }
        return apps.mapNotNull { (pkg, tally) ->
            tally.closeAll(dayEnd, dayStart, dayEnd)
            if (tally.foregroundMs <= 0L && tally.launches == 0) {
                null
            } else {
                AppUsageDayEntity(
                    day = day,
                    packageName = pkg,
                    foregroundMs = tally.foregroundMs,
                    launches = tally.launches,
                    firstAt = tally.firstAt,
                    lastAt = tally.lastAt,
                )
            }
        }.sortedByDescending { it.foregroundMs }
    }

    private class AppTally {
        val active = HashSet<String>()
        var openSince: Long? = null
        var seen = false
        var lastLeft: Long? = null
        var foregroundMs = 0L
        var launches = 0
        var firstAt: Long? = null
        var lastAt: Long? = null

        fun resumed(cls: String, at: Long, dayStart: Long, dayEnd: Long) {
            if (active.isEmpty()) {
                openSince = at
                val left = lastLeft
                val relaunch = left == null || at - left > RELAUNCH_GAP_MS
                if (relaunch && at >= dayStart && at < dayEnd) launches++
            }
            active += cls
            seen = true
        }

        fun paused(cls: String, at: Long, dayStart: Long, dayEnd: Long) {
            if (active.isEmpty()) {
                // Already open before the first event read: it counts from the window start.
                if (!seen) add(Long.MIN_VALUE, at, dayStart, dayEnd)
                seen = true
                lastLeft = at
                return
            }
            active -= cls
            seen = true
            if (active.isEmpty()) {
                openSince?.let { add(it, at, dayStart, dayEnd) }
                openSince = null
                lastLeft = at
            }
        }

        fun closeAll(at: Long, dayStart: Long, dayEnd: Long) {
            val since = openSince ?: return
            add(since, at, dayStart, dayEnd)
            active.clear()
            openSince = null
            lastLeft = at
        }

        private fun add(from: Long, to: Long, dayStart: Long, dayEnd: Long) {
            val start = maxOf(from, dayStart)
            val end = minOf(to, dayEnd)
            if (end <= start) return
            foregroundMs += end - start
            firstAt = firstAt?.let { minOf(it, start) } ?: start
            lastAt = lastAt?.let { maxOf(it, end) } ?: end
        }
    }

    /**
     * Reads the usage events of [kinds] in [fromMs, toMs); null when the service is missing or
     * refuses (no usage access).
     */
    internal fun readEvents(context: Context, fromMs: Long, toMs: Long, kinds: Set<UsageKind>): List<UsageEventLite>? {
        val usm = context.getSystemService(UsageStatsManager::class.java) ?: return null
        return try {
            val events = usm.queryEvents(fromMs, toMs) ?: return null
            val out = ArrayList<UsageEventLite>()
            val event = UsageEvents.Event()
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val kind = kindOf(event.eventType) ?: continue
                if (kind !in kinds) continue
                out += UsageEventLite(event.packageName.orEmpty(), kind, event.timeStamp, event.className)
            }
            out
        } catch (e: SecurityException) {
            Log.w(TAG, "usage events refused", e)
            null
        } catch (e: IllegalStateException) {
            Log.w(TAG, "usage events unavailable (user locked?)", e)
            null
        }
    }

    internal fun kindOf(type: Int): UsageKind? {
        val app = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) appKindQ(type) else appKindLegacy(type)
        if (app != null) return app
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return when (type) {
                UsageEvents.Event.SCREEN_INTERACTIVE -> UsageKind.SCREEN_ON
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> UsageKind.SCREEN_OFF
                else -> null
            }
        }
        return null
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun appKindQ(type: Int): UsageKind? = when (type) {
        UsageEvents.Event.ACTIVITY_RESUMED -> UsageKind.FOREGROUND
        UsageEvents.Event.ACTIVITY_PAUSED -> UsageKind.BACKGROUND
        UsageEvents.Event.DEVICE_SHUTDOWN -> UsageKind.SHUTDOWN
        else -> null
    }

    @Suppress("DEPRECATION")
    private fun appKindLegacy(type: Int): UsageKind? = when (type) {
        UsageEvents.Event.MOVE_TO_FOREGROUND -> UsageKind.FOREGROUND
        UsageEvents.Event.MOVE_TO_BACKGROUND -> UsageKind.BACKGROUND
        else -> null
    }
}
