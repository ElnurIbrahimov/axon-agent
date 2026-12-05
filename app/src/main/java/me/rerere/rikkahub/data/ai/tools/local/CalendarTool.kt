package me.rerere.rikkahub.data.ai.tools.local

import android.Manifest
import android.content.Context
import android.provider.CalendarContract
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * Calendar read (`calendar_query`) — restored from upstream d677707d into the fork's tool
 * architecture for the daily-brief round. The chat renderer (CalendarQueryToolUI) and the
 * strings never left the fork, so results render as an event list the moment this tool
 * returns; the LenientLocalToolListSerializer already tolerates the "calendar" option in
 * old backups. Read-only on purpose: event CREATION stays on the create_calendar_event
 * intent flow, where the user finalises in their Calendar app.
 *
 * Approval posture (ToolApprovalDefaults): ALWAYS_ASK interactively (a PII read, same
 * class as contacts) but deliberately allowed in headless runs — the daily brief fires
 * unattended and needs the agenda; headless egress stays closed, so calendar content
 * cannot leave the device through an unattended path.
 */

internal fun hasCalendarReadPermission(context: Context): Boolean =
    PermissionHelper.hasRuntime(context, listOf(Manifest.permission.READ_CALENDAR))

fun calendarQueryTool(context: Context): Tool = Tool(
    name = "calendar_query",
    description = """
        Query calendar events on the user's device within a time range.
        Specify a custom interval with 'begin'/'end', or use the 'range' preset (today/week/month).
        Returns a list of events with title, description, location, start/end times, and calendar info.
        The device timezone is '${ZoneId.systemDefault()}' (UTC offset ${OffsetDateTime.now().offset});
        times without an explicit offset are interpreted in this timezone.
        Requires the Calendar read permission; if it is not granted, an error is returned and you
        should ask the user to grant it (Settings → Permissions → Read Calendar, or the
        assistant's Local tools → Calendar).
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("begin", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "Start time (inclusive). Accepts an ISO-8601 date 'yyyy-MM-dd', a local " +
                            "date-time 'yyyy-MM-ddTHH:mm:ss', an offset date-time, or epoch milliseconds. " +
                            "When provided, 'range' is ignored."
                    )
                })
                put("end", buildJsonObject {
                    put("type", "string")
                    put(
                        "description",
                        "End time (exclusive), same formats as 'begin'. Defaults to now when " +
                            "'begin' is provided, or to the natural end of 'range' otherwise."
                    )
                })
                put("range", buildJsonObject {
                    put(
                        "enum",
                        buildJsonArray {
                            add("today")
                            add("week")
                            add("month")
                        }
                    )
                    put(
                        "description",
                        "Convenience preset, used only when 'begin' is omitted: today, week, or month. Default today."
                    )
                })
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional keyword to filter events by title (case-insensitive substring match).")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("description", "Maximum number of events to return. Default 20.")
                })
            }
        )
    },
    execute = { args ->
        if (!hasCalendarReadPermission(context)) {
            val payload = buildJsonObject {
                put("error", "NO_PERMISSION")
                put(
                    "message",
                    "Calendar read permission is not granted. Ask the user to grant it " +
                        "(Settings → Permissions → Read Calendar, or the assistant's Local tools → Calendar)."
                )
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val params = args.jsonObject
        val limit = params["limit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.coerceIn(1, 100) ?: 20
        val query = params["query"]?.jsonPrimitive?.contentOrNull

        val now = ZonedDateTime.now()
        val zone = now.zone
        val beginRaw = params["begin"]?.jsonPrimitive?.contentOrNull
        val endRaw = params["end"]?.jsonPrimitive?.contentOrNull
        val rangePreset = params["range"]?.jsonPrimitive?.contentOrNull ?: "today"

        val startTime: ZonedDateTime
        val endTime: ZonedDateTime
        try {
            startTime = calendarRangeStart(beginRaw, rangePreset, zone, now)
            endTime = calendarRangeEnd(endRaw, beginRaw, rangePreset, startTime, zone, now)
        } catch (e: Exception) {
            val payload = buildJsonObject {
                put("error", "INVALID_TIME")
                put("message", e.message ?: "Invalid time format for begin/end.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        if (!startTime.isBefore(endTime)) {
            val payload = buildJsonObject {
                put("error", "INVALID_RANGE")
                put("message", "begin must be earlier than end.")
            }
            return@Tool listOf(UIMessagePart.Text(payload.toString()))
        }

        val startMs = startTime.toInstant().toEpochMilli()
        val endMs = endTime.toInstant().toEpochMilli()

        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
        )

        // Escape LIKE metacharacters so a query containing % or _ matches
        // literally (paired with the ESCAPE clause).
        val selection = if (query != null) {
            "${CalendarContract.Instances.TITLE} LIKE ? ESCAPE '\\'"
        } else null
        val selectionArgs = if (query != null) {
            arrayOf("%${me.rerere.rikkahub.utils.escapeLikeWildcards(query)}%")
        } else null

        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(startMs.toString())
            .appendPath(endMs.toString())
            .build()

        val events = buildJsonArray {
            context.contentResolver.query(
                uri,
                projection,
                selection,
                selectionArgs,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { cursor ->
                var count = 0
                while (cursor.moveToNext() && count < limit) {
                    add(buildJsonObject {
                        put("id", cursor.getLong(0))
                        put("title", cursor.getString(1) ?: "")
                        put("description", cursor.getString(2) ?: "")
                        put("location", cursor.getString(3) ?: "")
                        val dtStart = cursor.getLong(4)
                        val dtEnd = cursor.getLong(5)
                        val allDay = cursor.getInt(6) == 1
                        if (allDay) {
                            put("start", Instant.ofEpochMilli(dtStart).atZone(ZoneOffset.UTC).toLocalDate().toString())
                            put(
                                "end",
                                if (dtEnd > 0) {
                                    Instant.ofEpochMilli(dtEnd).atZone(ZoneOffset.UTC).toLocalDate().toString()
                                } else {
                                    ""
                                }
                            )
                        } else {
                            put("start", Instant.ofEpochMilli(dtStart).atZone(zone).withNano(0).toString())
                            put(
                                "end",
                                if (dtEnd > 0) {
                                    Instant.ofEpochMilli(dtEnd).atZone(zone).withNano(0).toString()
                                } else {
                                    ""
                                }
                            )
                        }
                        put("all_day", allDay)
                        put("calendar", cursor.getString(7) ?: "")
                    })
                    count++
                }
            }
        }

        val payload = buildJsonObject {
            put("range_start", startTime.withNano(0).toString())
            put("range_end", endTime.withNano(0).toString())
            put("count", events.size)
            put("events", events)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

/**
 * Inclusive start of the queried window. An explicit [beginRaw] wins; otherwise the
 * [preset] picks the day/week/month window around [now]. Pure and JVM-testable.
 */
internal fun calendarRangeStart(
    beginRaw: String?,
    preset: String?,
    zone: ZoneId,
    now: ZonedDateTime,
): ZonedDateTime =
    if (beginRaw != null) {
        parseCalendarTime(beginRaw, zone)
    } else when (preset) {
        "week" -> now.toLocalDate().atStartOfDay(zone).minusDays(now.dayOfWeek.value.toLong() - 1)
        "month" -> now.toLocalDate().withDayOfMonth(1).atStartOfDay(zone)
        else -> now.toLocalDate().atStartOfDay(zone)
    }

/**
 * Exclusive end of the queried window. An explicit [endRaw] wins; an explicit [beginRaw]
 * without an end means "until now" (the documented contract — upstream's variant fell back
 * to the preset here, which produced an empty/backwards window whenever the model passed
 * only a begin); otherwise the [preset] extends from [start]. Pure and JVM-testable.
 */
internal fun calendarRangeEnd(
    endRaw: String?,
    beginRaw: String?,
    preset: String?,
    start: ZonedDateTime,
    zone: ZoneId,
    now: ZonedDateTime,
): ZonedDateTime = when {
    endRaw != null -> parseCalendarTime(endRaw, zone)
    beginRaw != null -> now
    preset == "week" -> start.plusDays(7)
    preset == "month" -> start.plusMonths(1)
    else -> now.toLocalDate().plusDays(1).atStartOfDay(zone)
}

/**
 * Accepts epoch milliseconds, an ISO-8601 offset/instant date-time, a local date-time, or
 * a plain date; anything else throws with a model-readable message. Restored verbatim from
 * upstream d677707d so the tool's accepted formats do not drift.
 */
internal fun parseCalendarTime(raw: String, zone: ZoneId): ZonedDateTime {
    val text = raw.trim()
    text.toLongOrNull()?.let { return Instant.ofEpochMilli(it).atZone(zone) }
    runCatching { return OffsetDateTime.parse(text).atZoneSameInstant(zone) }
    runCatching { return Instant.parse(text).atZone(zone) }
    runCatching { return LocalDateTime.parse(text).atZone(zone) }
    runCatching { return LocalDate.parse(text).atStartOfDay(zone) }
    error("Invalid time format: '$raw'. Use ISO-8601 date/date-time or epoch milliseconds.")
}
