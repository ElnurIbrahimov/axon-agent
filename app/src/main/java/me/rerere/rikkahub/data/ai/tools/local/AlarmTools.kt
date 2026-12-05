package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolEffect
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.withEffect
import java.util.Calendar

const val SET_ALARM_TOOL = "set_alarm"
const val SET_TIMER_TOOL = "set_timer"

/** The longest timer Android's clock intent takes (AlarmClock.EXTRA_LENGTH: 1 to 86400 seconds). */
private const val MAX_TIMER_SECONDS = 86_400
private const val MAX_LABEL_CHARS = 100

private val DAY_NAMES: Map<String, Int> = mapOf(
    "mon" to Calendar.MONDAY, "monday" to Calendar.MONDAY,
    "tue" to Calendar.TUESDAY, "tuesday" to Calendar.TUESDAY,
    "wed" to Calendar.WEDNESDAY, "wednesday" to Calendar.WEDNESDAY,
    "thu" to Calendar.THURSDAY, "thursday" to Calendar.THURSDAY,
    "fri" to Calendar.FRIDAY, "friday" to Calendar.FRIDAY,
    "sat" to Calendar.SATURDAY, "saturday" to Calendar.SATURDAY,
    "sun" to Calendar.SUNDAY, "sunday" to Calendar.SUNDAY,
)

/** What the alarm tools need to know from the phone: whether the clock screen may open, and its next alarm. */
internal interface ClockGate {
    /** Android lets Axon open another app's screen now (an Axon screen is visible, or Axon holds an exemption). */
    fun mayOpen(): Boolean

    /** The time of the next alarm the phone will ring, or null. */
    fun nextAlarm(): Long?
}

/**
 * The real phone. Android 10+ silently drops an activity start from an app in the background unless
 * it holds an exemption; Axon's are a visible screen, its bound Accessibility service, and the
 * draw-over-apps permission.
 */
internal class AndroidClockGate(private val context: Context) : ClockGate {
    override fun mayOpen(): Boolean =
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) ||
            me.rerere.rikkahub.service.RikkaAccessibilityService.instance != null ||
            android.provider.Settings.canDrawOverlays(context)

    override fun nextAlarm(): Long? =
        (context.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager)?.nextAlarmClock?.triggerTime
}

/** The time [hour]:[minute] next comes round after [now], on one of [days] (Calendar weekdays) when given. */
internal fun nextAlarmAt(now: java.time.ZonedDateTime, hour: Int, minute: Int, days: Set<Int>?): Long {
    var candidate = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
    if (!candidate.isAfter(now)) candidate = candidate.plusDays(1)
    if (!days.isNullOrEmpty()) {
        // java.time Monday=1..Sunday=7; Calendar Sunday=1..Saturday=7.
        while ((candidate.dayOfWeek.value % 7) + 1 !in days) candidate = candidate.plusDays(1)
    }
    return candidate.toInstant().toEpochMilli()
}

/**
 * What reading the phone's next alarm back says about the one asked for: VERIFIED only when the
 * next alarm is that time (the same minute); DISPATCHED otherwise, an earlier standing alarm
 * included, which says nothing about the new one (the clock app was asked; nothing confirms it).
 */
internal fun alarmReadbackEffect(nextTrigger: Long?, requested: Long): ToolEffect =
    if (nextTrigger != null && kotlin.math.abs(nextTrigger - requested) < 60_000L) ToolEffect.VERIFIED else ToolEffect.DISPATCHED

private const val CLOCK_READBACK_WAIT_MS = 2_000L
private const val CLOCK_READBACK_STEP_MS = 200L

/** An alarm in his clock app at [hour]:[minute], repeating on [days] (mon … sun) when given; no clock screen. */
internal fun alarmIntent(hour: Int, minute: Int, label: String?, days: List<String>?): Intent =
    Intent(AlarmClock.ACTION_SET_ALARM).apply {
        putExtra(AlarmClock.EXTRA_HOUR, hour)
        putExtra(AlarmClock.EXTRA_MINUTES, minute)
        label?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        if (!days.isNullOrEmpty()) {
            putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(days.map { DAY_NAMES.getValue(it.lowercase()) }.distinct()))
        }
        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

/** A [seconds]-long timer in his clock app, started at once with no clock screen. */
internal fun timerIntent(seconds: Int, label: String?): Intent =
    Intent(AlarmClock.ACTION_SET_TIMER).apply {
        putExtra(AlarmClock.EXTRA_LENGTH, seconds)
        label?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

fun setAlarmTool(context: Context, invocation: ToolInvocationContext): Tool = setAlarmTool(context, invocation, AndroidClockGate(context))

internal fun setAlarmTool(
    context: Context,
    invocation: ToolInvocationContext,
    gate: ClockGate,
    readbackWaitMs: Long = CLOCK_READBACK_WAIT_MS,
): Tool = Tool(
    name = SET_ALARM_TOOL,
    description = """
        Set a real alarm in his phone's clock app (it rings even if Axon is closed). Use for "wake me at 7",
        "alarm at 6:30 on weekdays". hour 0-23 and minute 0-59 in his local time; days repeats it weekly.
        For a countdown ("in 10 minutes") use set_timer; for a reminder with text at a date, schedule_job.
        Say the alarm is set only when effect is "verified" (the phone's next alarm was read back);
        "dispatched" means the clock app was asked and nothing confirms it: tell him to check his Clock
        app. alarm_needs_app_open: Axon is in the background, so offer a reminder (schedule_job) instead.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("hour", buildJsonObject {
                    put("type", "integer")
                    put("description", "Hour, 0-23, his local time.")
                })
                put("minute", buildJsonObject {
                    put("type", "integer")
                    put("description", "Minute, 0-59.")
                })
                put("label", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional short label shown when it rings (at most $MAX_LABEL_CHARS characters).")
                })
                put("days", buildJsonObject {
                    put("type", "array")
                    put("description", "Optional weekdays it repeats on. Omit for a one-off alarm.")
                    put("items", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun").forEach { add(it) } })
                    })
                })
            },
            required = listOf("hour", "minute"),
        )
    },
    execute = { input ->
        val args = input.jsonObject
        notPresentForAlarms(invocation)?.let { return@Tool it }
        val hour = args.int("hour")
        val minute = args.int("minute")
        if (hour == null || hour !in 0..23) return@Tool alarmError("invalid_arguments", "hour must be 0-23")
        if (minute == null || minute !in 0..59) return@Tool alarmError("invalid_arguments", "minute must be 0-59")
        val label = args.text("label")?.trim()?.takeIf { it.isNotEmpty() }
        if (label != null && label.length > MAX_LABEL_CHARS) return@Tool alarmError("invalid_arguments", "label is longer than $MAX_LABEL_CHARS characters")
        val days = when (val raw = args["days"]) {
            null, is kotlinx.serialization.json.JsonNull -> null
            is JsonArray -> raw.map { (it as? JsonPrimitive)?.contentOrNull?.lowercase() ?: "" }
            else -> return@Tool alarmError("invalid_arguments", "days must be a list such as [\"mon\",\"fri\"]")
        }
        days?.firstOrNull { it !in DAY_NAMES }?.let { return@Tool alarmError("invalid_arguments", "unknown day '$it'; use mon, tue, wed, thu, fri, sat or sun") }
        if (!gate.mayOpen()) {
            return@Tool alarmError(
                "alarm_needs_app_open",
                "I can't set a clock alarm while Axon is in the background. Open Axon and ask again, or I can add a reminder instead.",
            )
        }
        val what = "%02d:%02d".format(hour, minute) + (label?.let { " — $it" } ?: "") +
            (days?.takeIf { it.isNotEmpty() }?.let { " (${it.joinToString(", ")})" } ?: "")
        val intent = alarmIntent(hour, minute, label, days)
        startClock(context, intent)?.let { return@Tool it }
        // Read the phone's next alarm back: only the very time asked for says the alarm exists.
        val requested = nextAlarmAt(java.time.ZonedDateTime.now(), hour, minute, days?.map { DAY_NAMES.getValue(it) }?.toSet())
        var effect = ToolEffect.DISPATCHED
        var next: Long? = null
        var waited = 0L
        while (true) {
            next = gate.nextAlarm()
            effect = alarmReadbackEffect(next, requested)
            if (effect == ToolEffect.VERIFIED || waited >= readbackWaitMs) break
            kotlinx.coroutines.delay(CLOCK_READBACK_STEP_MS)
            waited += CLOCK_READBACK_STEP_MS
        }
        val earlier = next?.takeIf { effect != ToolEffect.VERIFIED && it < requested }
        listOf(UIMessagePart.Text(buildJsonObject {
            put("action", SET_ALARM_TOOL)
            put(
                "result",
                when {
                    effect == ToolEffect.VERIFIED -> "Alarm set for $what."
                    earlier != null -> "Asked the clock app. Your next alarm is at " +
                        java.time.Instant.ofEpochMilli(earlier).atZone(java.time.ZoneId.systemDefault()).toLocalTime().withSecond(0).withNano(0) +
                        ", so I can't confirm this one yet."
                    else -> "Asked the clock app for an alarm at $what; not confirmed. Ask him to check his Clock app."
                },
            )
        }.withEffect(effect).toString()))
    },
)

fun setTimerTool(context: Context, invocation: ToolInvocationContext): Tool = setTimerTool(context, invocation, AndroidClockGate(context))

internal fun setTimerTool(context: Context, invocation: ToolInvocationContext, gate: ClockGate): Tool = Tool(
    name = SET_TIMER_TOOL,
    description = """
        Start a real countdown timer in his phone's clock app (it rings even if Axon is closed). Use for
        "timer for 10 minutes", "remind me in 20 minutes". seconds is the length (1 to 86400). For a time
        of day use set_alarm. A timer can't be read back: the clock app was asked ("dispatched"), so say
        you asked it, not that it is running. alarm_needs_app_open: Axon is in the background.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("seconds", buildJsonObject {
                    put("type", "integer")
                    put("description", "Length in seconds, 1 to $MAX_TIMER_SECONDS.")
                })
                put("label", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional short label shown when it rings (at most $MAX_LABEL_CHARS characters).")
                })
            },
            required = listOf("seconds"),
        )
    },
    execute = { input ->
        val args = input.jsonObject
        notPresentForAlarms(invocation)?.let { return@Tool it }
        val seconds = args.int("seconds")
        if (seconds == null || seconds !in 1..MAX_TIMER_SECONDS) return@Tool alarmError("invalid_arguments", "seconds must be 1 to $MAX_TIMER_SECONDS")
        val label = args.text("label")?.trim()?.takeIf { it.isNotEmpty() }
        if (label != null && label.length > MAX_LABEL_CHARS) return@Tool alarmError("invalid_arguments", "label is longer than $MAX_LABEL_CHARS characters")
        if (!gate.mayOpen()) {
            return@Tool alarmError(
                "alarm_needs_app_open",
                "I can't start a clock timer while Axon is in the background. Open Axon and ask again, or I can add a reminder instead.",
            )
        }
        val what = "${seconds / 60} min ${seconds % 60} s" + (label?.let { " — $it" } ?: "")
        startClock(context, timerIntent(seconds, label))?.let { return@Tool it }
        // The clock app took the intent; nothing on the phone tells whether a timer runs.
        listOf(UIMessagePart.Text(buildJsonObject {
            put("action", SET_TIMER_TOOL)
            put("result", "Asked the clock app for a $what timer; not confirmed.")
        }.withEffect(ToolEffect.DISPATCHED).toString()))
    },
)

/**
 * Auto-approved in his chat, so only a turn he is present for (his in-app chat or his own private
 * Telegram chat) may ring his phone: a group, someone else's chat or a turn the app wrote may not.
 */
private fun notPresentForAlarms(invocation: ToolInvocationContext): List<UIMessagePart>? =
    if (me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(invocation)) {
        null
    } else {
        alarmError("not_present", "Only the owner can set an alarm or a timer, in the app or in their own Telegram chat.")
    }

/** Hands the intent to his clock app; the error to answer, or null when the clock app took it. */
private fun startClock(context: Context, intent: Intent): List<UIMessagePart>? {
    intent.resolveActivity(context.packageManager)
        ?: return alarmError("no_clock_app", "no installed clock app takes alarms or timers")
    return try {
        context.startActivity(intent)
        null
    } catch (e: android.content.ActivityNotFoundException) {
        alarmError("no_clock_app", e.message ?: "no clock app")
    } catch (e: SecurityException) {
        alarmError("clock_refused", e.message ?: "the clock app refused the request")
    }
}

private fun alarmError(code: String, detail: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject {
        put("error", code)
        put("detail", detail)
    }.toString()))

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.trim()?.toIntOrNull() }

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
