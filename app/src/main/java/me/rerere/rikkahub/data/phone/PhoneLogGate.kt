package me.rerere.rikkahub.data.phone

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.first
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.automationsPaused
import org.koin.core.context.GlobalContext

/**
 * The owner's switches for the approved day logs, checked at write time: a log writes only when
 * its setting is on and automations are not paused.
 */
object PhoneLogGate {
    fun usageOn(settings: Settings, nowMs: Long): Boolean =
        settings.memoryUsageSummary && !automationsPaused(settings, nowMs)

    fun placesOn(settings: Settings, nowMs: Long): Boolean =
        settings.memoryPlacesVisited && !automationsPaused(settings, nowMs)

    /** The stored settings (never the pre-load placeholder); null when Koin is not up yet. */
    suspend fun settings(): Settings? =
        GlobalContext.getOrNull()?.getOrNull<SettingsStore>()?.settingsFlowRaw?.first()
}

/** Local-day bounds for the day logs. Days are yyyy-MM-dd ([LocalDate.toString]). */
object PhoneDays {
    fun startMs(day: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Long =
        day.atStartOfDay(zone).toInstant().toEpochMilli()

    fun endMs(day: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Long = startMs(day.plusDays(1), zone)

    fun dayOf(ms: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
        Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

    /** 1440 on an ordinary day; a DST change day is an hour shorter or longer. */
    fun minutesIn(day: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Int =
        ((endMs(day, zone) - startMs(day, zone)) / 60_000L).toInt()
}
