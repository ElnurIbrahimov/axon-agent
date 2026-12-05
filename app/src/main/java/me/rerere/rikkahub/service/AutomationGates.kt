package me.rerere.rikkahub.service

import java.time.Instant
import java.time.ZoneId

/**
 * Pure automation gates: the global pause pushes every fire out to the
 * pause's end; a daily quiet window defers CRON fires to the window's end. Once-fires
 * (an explicit moment the user chose) are never deferred by quiet hours - only by pause.
 */
internal fun effectiveRunDelayMs(
    nextRunMs: Long,
    nowMs: Long,
    pausedUntilMs: Long,
    quietStartHour: Int?,
    quietEndHour: Int?,
    scheduleType: String,
    zone: ZoneId = ZoneId.systemDefault(),
): Long {
    var target = maxOf(nextRunMs, nowMs)
    if (pausedUntilMs > target) target = pausedUntilMs
    if (scheduleType == "cron" && quietStartHour != null && quietEndHour != null &&
        quietStartHour != quietEndHour
    ) {
        target = pushOutOfQuietHours(target, quietStartHour, quietEndHour, zone)
    }
    return target - nowMs
}

/** Move a wall-clock instant to the next exit of [startHour, endHour); supports wrap. */
internal fun pushOutOfQuietHours(
    tsMs: Long,
    startHour: Int,
    endHour: Int,
    zone: ZoneId = ZoneId.systemDefault(),
): Long {
    val zdt = Instant.ofEpochMilli(tsMs).atZone(zone)
    val hour = zdt.hour
    val inQuiet = if (startHour < endHour) {
        hour in startHour until endHour
    } else {
        hour >= startHour || hour < endHour
    }
    if (!inQuiet) return tsMs
    var next = zdt.withHour(endHour).withMinute(0).withSecond(0).withNano(0)
    if (!next.isAfter(zdt)) next = next.plusDays(1)
    return next.toInstant().toEpochMilli()
}

/**
 * Why an automation fire must not run right now.
 *
 * The global pause and quiet hours were honoured by the cron scheduler only: `WorkflowEngine.fire`
 * never consulted them, so "pause all automations" paused cron and left every workflow running.
 * This is the shared decision, pure so both surfaces can be tested without Android or WorkManager.
 */
internal enum class AutomationSkip { PAUSED, QUIET }

/**
 * [AutomationSkip] when [nowMs] falls inside the global pause or the quiet window, else null.
 *
 * Only `scheduleType == "cron"`-style periodic work is quiet-gated - an explicit one-off moment the
 * user chose is not deferred by quiet hours, matching [effectiveRunDelayMs]. Events (a notification
 * arriving at 03:00) are gated too: the point of quiet hours is that nothing acts, not that it acts
 * late.
 */
internal fun automationSkipReason(
    nowMs: Long,
    pausedUntilMs: Long,
    quietStartHour: Int?,
    quietEndHour: Int?,
    zone: ZoneId = ZoneId.systemDefault(),
): AutomationSkip? {
    if (pausedUntilMs > nowMs) return AutomationSkip.PAUSED
    if (quietStartHour == null || quietEndHour == null || quietStartHour == quietEndHour) return null
    val hour = Instant.ofEpochMilli(nowMs).atZone(zone).hour
    val inQuiet = if (quietStartHour < quietEndHour) {
        hour in quietStartHour until quietEndHour
    } else {
        hour >= quietStartHour || hour < quietEndHour
    }
    return if (inQuiet) AutomationSkip.QUIET else null
}

/**
 * "Pause automations" for a background worker's scheduled run. The stand-up, forge, nightly
 * memory, research-watch and commitment-nudge workers ran straight through a pause; a run the
 * owner starts by hand is not held back.
 */
internal fun automationsPaused(settings: me.rerere.rikkahub.data.datastore.Settings, nowMs: Long = System.currentTimeMillis()): Boolean =
    settings.automationsPausedUntilMs > nowMs
