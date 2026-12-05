package me.rerere.rikkahub.data.ai.tools.local

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import androidx.core.content.edit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolEffect
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.readbackEffect
import me.rerere.rikkahub.data.ai.tools.withEffect
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

const val CALENDAR_ADD_EVENT_TOOL = "calendar_add_event"
const val CALENDAR_UPDATE_EVENT_TOOL = "calendar_update_event"
const val CALENDAR_DELETE_EVENT_TOOL = "calendar_delete_event"

private const val HOUR_MS = 60 * 60 * 1000L
private const val DAY_MS = 24 * HOUR_MS
private const val MAX_TITLE_CHARS = 300
private const val MAX_TEXT_CHARS = 4_000

/**
 * A calendar he can write to. [owner] other than [account] is someone else's calendar he can edit
 * (shared or subscribed: the provider sets OWNER_ACCOUNT == ACCOUNT_NAME for an account's own).
 */
internal data class WritableCalendar(
    val id: Long,
    val name: String,
    val primary: Boolean,
    val account: String? = null,
    val owner: String? = null,
    val accessLevel: Int = CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR,
    val accountType: String? = null,
) {
    /**
     * His own: the account's own calendar (OWNER_ACCOUNT == ACCOUNT_NAME), one he owns on his
     * account (a Google secondary calendar he made: its own id as owner, owner access), or a calendar
     * on the phone alone with no owner recorded. A synced calendar with no owner is not assumed his.
     */
    val his: Boolean get() = when {
        account.isNullOrBlank() || owner.isNullOrBlank() -> accountType == CalendarContract.ACCOUNT_TYPE_LOCAL
        owner.equals(account, ignoreCase = true) -> true
        else -> accessLevel == CalendarContract.Calendars.CAL_ACCESS_OWNER
    }
}

/** What an approval card says about a calendar call: the event (or new event) and its calendar. */
data class CalendarCallSummary(val title: String?, val time: String?, val calendar: String?)

/** One event as read back from the provider. */
private data class EventRow(
    val id: Long,
    val calendarId: Long,
    val title: String,
    val start: Long,
    val end: Long?,
    val allDay: Boolean,
    val location: String,
    val description: String,
    val recurring: Boolean,
    /** Who organizes it, and whether that is him (the provider's own flag), when the calendar records them. */
    val organizer: String? = null,
    val isOrganizer: Boolean? = null,
)

private const val TIME_FORMATS = "an ISO date 'yyyy-MM-dd' (all-day), a local date-time 'yyyy-MM-ddTHH:mm', an offset date-time, or epoch milliseconds"

fun calendarAddEventTool(context: Context, invocation: ToolInvocationContext, zone: ZoneId = ZoneId.systemDefault()): Tool = Tool(
    name = CALENDAR_ADD_EVENT_TOOL,
    description = """
        Add an event straight to his phone's calendar (no Calendar screen). title and start are required;
        end defaults to an hour later (the next day for all_day). Times are his local time
        ('$zone') unless they carry an offset. calendar picks one of his calendars by name or id; by
        default his primary one. Asks him each time. To let him finish the event himself in the
        Calendar app, use create_calendar_event instead.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("title", stringProp("Event title."))
                put("start", stringProp("Start: $TIME_FORMATS."))
                put("end", stringProp("Optional end, same formats as start."))
                put("all_day", buildJsonObject {
                    put("type", "boolean")
                    put("description", "True for an all-day event (start is then a date).")
                })
                put("location", stringProp("Optional place."))
                put("description", stringProp("Optional notes."))
                put("calendar", stringProp("Optional calendar name or id; default his primary calendar."))
            },
            required = listOf("title", "start"),
        )
    },
    execute = { input ->
        val args = input.jsonObject
        calendarWriteRefusal(context, invocation)?.let { return@Tool it }
        val title = args.text("title")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@Tool calendarError("invalid_arguments", "title is required")
        if (title.length > MAX_TITLE_CHARS) return@Tool calendarError("invalid_arguments", "title is longer than $MAX_TITLE_CHARS characters")
        val allDay = args.bool("all_day") ?: false
        val times = eventTimes(args.text("start"), args.text("end"), allDay, zone, null)
            ?: return@Tool calendarError("invalid_arguments", "start (and end) must be $TIME_FORMATS, and end after start")
        val calendars = writableCalendars(context)
        if (calendars.isEmpty()) return@Tool calendarError("no_calendar", "the phone has no calendar Axon can write to")
        val target = addTarget(context, calendars, args.text("calendar"))
        if (target.ask) {
            return@Tool calendarError(
                "pick_calendar",
                "he has more than one calendar of his own; ask him which one once and pass it as calendar (it is then his default): " +
                    calendars.filter { it.primary }.joinToString("; ") { it.name },
            )
        }
        val calendar = target.calendar
            ?: return@Tool calendarError("unknown_calendar", "pick one of: " + calendars.joinToString("; ") { "${it.name} (id ${it.id})" })
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendar.id)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, times.first)
            put(CalendarContract.Events.DTEND, times.second)
            put(CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)
            put(CalendarContract.Events.EVENT_TIMEZONE, if (allDay) "UTC" else zone.id)
            args.text("location")?.take(MAX_TEXT_CHARS)?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
            args.text("description")?.take(MAX_TEXT_CHARS)?.let { put(CalendarContract.Events.DESCRIPTION, it) }
        }
        val uri = try {
            context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
        } catch (e: SecurityException) {
            return@Tool calendarError("NO_PERMISSION", e.message ?: "calendar write refused")
        } ?: return@Tool calendarError("insert_failed", "the calendar did not take the event")
        val id = ContentUris.parseId(uri)
        // Read the row back: the event is there with the title and start asked for.
        val saved = readEvent(context, id)
        val effect = readbackEffect(saved?.let { it.title to it.start }, title to times.first)
        listOf(UIMessagePart.Text(buildJsonObject {
            put("event_id", id)
            put("calendar", calendar.name)
            put("title", title)
            put("start", showTime(times.first, allDay, zone))
            put("end", showTime(times.second, allDay, zone))
        }.withEffect(effect).toString()))
    },
)

fun calendarUpdateEventTool(context: Context, invocation: ToolInvocationContext, zone: ZoneId = ZoneId.systemDefault()): Tool = Tool(
    name = CALENDAR_UPDATE_EVENT_TOOL,
    description = """
        Change an event in his phone's calendar by its id (calendar_query lists ids): title, start, end,
        all_day, location or description. Moving start alone keeps the event's length. Times are his local
        time ('$zone') unless they carry an offset. Asks him each time. A repeating event's time, an event
        with guests, and an event on someone else's calendar (unless he named that calendar: pass it as
        calendar) are changed in his Calendar app, not here.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("event_id", buildJsonObject {
                    put("type", "integer")
                    put("description", "The event's id from calendar_query.")
                })
                put("calendar", stringProp("The event's calendar, by name or id, only when he named it (needed for a shared calendar)."))
                put("title", stringProp("New title."))
                put("start", stringProp("New start: $TIME_FORMATS."))
                put("end", stringProp("New end, same formats."))
                put("all_day", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Make it an all-day event (true) or a timed one (false).")
                })
                put("location", stringProp("New place."))
                put("description", stringProp("New notes."))
            },
            required = listOf("event_id"),
        )
    },
    execute = { input ->
        val args = input.jsonObject
        calendarWriteRefusal(context, invocation)?.let { return@Tool it }
        val id = args.long("event_id") ?: return@Tool calendarError("invalid_arguments", "event_id is required")
        val event = readEvent(context, id) ?: return@Tool calendarError("unknown_event", "no event with id $id")
        editRefusal(context, event, args.text("calendar"))?.let { return@Tool it }
        val title = args.text("title")?.trim()
        if (title != null && (title.isEmpty() || title.length > MAX_TITLE_CHARS)) return@Tool calendarError("invalid_arguments", "title must be 1 to $MAX_TITLE_CHARS characters")
        val allDay = args.bool("all_day") ?: event.allDay
        val retime = args.text("start") != null || args.text("end") != null || allDay != event.allDay
        if (retime && event.recurring) return@Tool calendarError("recurring_event", "a repeating event's time is changed in his Calendar app")
        val times = if (retime) {
            eventTimes(args.text("start"), args.text("end"), allDay, zone, event)
                ?: return@Tool calendarError("invalid_arguments", "start and end must be $TIME_FORMATS, and end after start")
        } else {
            null
        }
        val values = ContentValues().apply {
            title?.let { put(CalendarContract.Events.TITLE, it) }
            args.text("location")?.let { put(CalendarContract.Events.EVENT_LOCATION, it.take(MAX_TEXT_CHARS)) }
            args.text("description")?.let { put(CalendarContract.Events.DESCRIPTION, it.take(MAX_TEXT_CHARS)) }
            times?.let { (start, end) ->
                put(CalendarContract.Events.DTSTART, start)
                put(CalendarContract.Events.DTEND, end)
                put(CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)
                put(CalendarContract.Events.EVENT_TIMEZONE, if (allDay) "UTC" else zone.id)
            }
        }
        if (values.size() == 0) return@Tool calendarError("invalid_arguments", "nothing to change: give title, start, end, all_day, location or description")
        val changed = try {
            context.contentResolver.update(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), values, null, null)
        } catch (e: SecurityException) {
            return@Tool calendarError("NO_PERMISSION", e.message ?: "calendar write refused")
        }
        if (changed == 0) return@Tool calendarError("update_failed", "the calendar did not change the event")
        // Read the row back: each field asked for now holds the new value.
        val after = readEvent(context, id)
        val requested = listOf(title ?: event.title, times?.first ?: event.start)
        val effect = readbackEffect(after?.let { listOf(it.title, it.start) }, requested)
        val shown = after ?: event
        listOf(UIMessagePart.Text(buildJsonObject {
            put("event_id", id)
            put("changed", values.keySet().sorted().joinToString(", "))
            put("title", shown.title)
            put("start", showTime(shown.start, shown.allDay, zone))
            shown.end?.let { put("end", showTime(it, shown.allDay, zone)) }
        }.withEffect(effect).toString()))
    },
)

fun calendarDeleteEventTool(context: Context, invocation: ToolInvocationContext, zone: ZoneId = ZoneId.systemDefault()): Tool = Tool(
    name = CALENDAR_DELETE_EVENT_TOOL,
    description = """
        Delete one event from his phone's calendar by its id (calendar_query lists ids). Always asks him,
        every time. A repeating event, an event with guests, and an event on someone else's calendar
        (unless he named that calendar: pass it as calendar) are deleted in his Calendar app, not here.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("event_id", buildJsonObject {
                    put("type", "integer")
                    put("description", "The event's id from calendar_query.")
                })
                put("calendar", stringProp("The event's calendar, by name or id, only when he named it (needed for a shared calendar)."))
            },
            required = listOf("event_id"),
        )
    },
    execute = { input ->
        val args = input.jsonObject
        calendarWriteRefusal(context, invocation)?.let { return@Tool it }
        val id = args.long("event_id") ?: return@Tool calendarError("invalid_arguments", "event_id is required")
        val event = readEvent(context, id) ?: return@Tool calendarError("unknown_event", "no event with id $id")
        editRefusal(context, event, args.text("calendar"))?.let { return@Tool it }
        if (event.recurring) return@Tool calendarError("recurring_event", "a repeating event is deleted in his Calendar app")
        val deleted = try {
            context.contentResolver.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), null, null)
        } catch (e: SecurityException) {
            return@Tool calendarError("NO_PERMISSION", e.message ?: "calendar write refused")
        }
        if (deleted == 0) return@Tool calendarError("delete_failed", "the calendar did not delete the event")
        // Read back: the event is gone (a synced calendar may keep it marked deleted until it syncs).
        val effect = readbackEffect(readEvent(context, id) != null, false)
        listOf(UIMessagePart.Text(buildJsonObject {
            put("event_id", id)
            put("deleted", true)
            put("title", event.title)
            put("start", showTime(event.start, event.allDay, zone))
        }.withEffect(effect).toString()))
    },
)

/**
 * Refused before anything is read or written: a turn he is not present for (a group, someone else's
 * chat, a turn the app wrote; also refused earlier as PRESENCE_ONLY, with no card), or no calendar
 * permission.
 */
private fun calendarWriteRefusal(context: Context, invocation: ToolInvocationContext): List<UIMessagePart>? = when {
    !me.rerere.rikkahub.data.ai.mcp.control.isInteractiveCaller(invocation) ->
        calendarError("not_present", "Only the owner can change their calendar, in the app or in their own Telegram chat.")
    !PermissionHelper.hasRuntime(context, listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)) ->
        calendarError(
            "NO_PERMISSION",
            "Calendar permission is not granted. Ask him to allow it (the assistant's Local tools → Calendar).",
        )
    else -> null
}

/** His calendars Axon may write to (visible, contributor access or more), primary first. */
internal fun writableCalendars(context: Context): List<WritableCalendar> {
    val projection = arrayOf(
        CalendarContract.Calendars._ID,
        CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
        CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
        CalendarContract.Calendars.VISIBLE,
        CalendarContract.Calendars.IS_PRIMARY,
        CalendarContract.Calendars.ACCOUNT_NAME,
        CalendarContract.Calendars.OWNER_ACCOUNT,
        CalendarContract.Calendars.ACCOUNT_TYPE,
    )
    val out = mutableListOf<WritableCalendar>()
    context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, projection, null, null, null)?.use { c ->
        while (c.moveToNext()) {
            val writable = c.getInt(2) >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR && c.getInt(3) == 1
            if (writable) {
                out += WritableCalendar(
                    id = c.getLong(0),
                    name = c.getString(1).orEmpty(),
                    primary = c.getInt(4) == 1,
                    account = c.getString(5),
                    owner = c.getString(6),
                    accessLevel = c.getInt(2),
                    accountType = c.getString(7),
                )
            }
        }
    }
    return out.sortedByDescending { it.primary }
}

/**
 * Why Axon won't change or delete [event] itself, or null: a read-only calendar; someone else's
 * calendar he can edit (shared or subscribed) unless the call names it ([named]); an event with
 * guests other than him (they would be told; his Calendar app shows him who), or one someone else
 * organizes (an invitation whose guest list was never synced).
 */
private fun editRefusal(context: Context, event: EventRow, named: String?): List<UIMessagePart>? {
    val calendar = writableCalendars(context).firstOrNull { it.id == event.calendarId }
        ?: return calendarError("read_only_calendar", "that event's calendar cannot be changed from Axon")
    val namedIt = named?.trim()?.let { it == calendar.id.toString() || it.equals(calendar.name, ignoreCase = true) } == true
    if (!calendar.his && !namedIt) {
        return calendarError(
            "not_his_calendar",
            "that event is on “${calendar.name}”, someone else's calendar he can edit; ask him which calendar; pass calendar only when he names it",
        )
    }
    val himself = setOfNotNull(calendar.account?.lowercase(), calendar.owner?.lowercase())
    val guests = eventAttendees(context, event.id).filter { it.lowercase() !in himself }
    if (guests.isNotEmpty()) {
        return calendarError(
            "event_has_guests",
            "that event has ${guests.size} guest(s); change it in his Calendar app, which tells them",
        )
    }
    val someoneElseOrganizes = event.isOrganizer == false ||
        event.organizer?.takeIf { it.isNotBlank() }?.let { it.lowercase() !in himself } == true
    if (someoneElseOrganizes) {
        return calendarError(
            "event_has_guests",
            "someone else organizes that event; change it in his Calendar app, which tells them",
        )
    }
    return null
}

/** The attendees' e-mail addresses of event [eventId] (the organizer included). */
private fun eventAttendees(context: Context, eventId: Long): List<String> {
    val projection = arrayOf(CalendarContract.Attendees.EVENT_ID, CalendarContract.Attendees.ATTENDEE_EMAIL)
    val out = mutableListOf<String>()
    context.contentResolver.query(
        CalendarContract.Attendees.CONTENT_URI,
        projection,
        "${CalendarContract.Attendees.EVENT_ID} = ?",
        arrayOf(eventId.toString()),
        null,
    )?.use { c ->
        while (c.moveToNext()) {
            if (c.getLong(0) == eventId) c.getString(1)?.takeIf { it.isNotBlank() }?.let { out += it }
        }
    }
    return out
}

/**
 * What the approval card names for a calendar call, read before he answers (null when the
 * calendar can't be read): the event's title, time and calendar for an update or a delete (with
 * the new start for an update); the new event's title, time and calendar for an add.
 */
fun calendarCallSummary(context: Context, toolName: String, args: JsonObject?, zone: ZoneId = ZoneId.systemDefault()): CalendarCallSummary? {
    if (!hasCalendarReadPermission(context)) return null
    return try {
        when (toolName) {
            CALENDAR_UPDATE_EVENT_TOOL, CALENDAR_DELETE_EVENT_TOOL -> {
                val event = args?.long("event_id")?.let { readEvent(context, it) } ?: return null
                val calendar = writableCalendars(context).firstOrNull { it.id == event.calendarId }?.name
                CalendarCallSummary(event.title, cardTime(event.start, event.allDay, zone), calendar)
            }
            CALENDAR_ADD_EVENT_TOOL -> {
                val allDay = args?.bool("all_day") ?: false
                val start = args?.text("start")?.let { raw -> eventTimes(raw, null, allDay, zone, null)?.first }
                CalendarCallSummary(
                    args?.text("title"),
                    start?.let { cardTime(it, allDay, zone) },
                    // The card only reads where it would go; the default is remembered when it runs.
                    addTarget(context, writableCalendars(context), args?.text("calendar"), remember = false).calendar?.name,
                )
            }
            else -> null
        }
    } catch (e: SecurityException) {
        android.util.Log.w("CalendarWriteTools", "calendar unreadable for the approval card", e)
        null
    }
}

/** A time as the card shows it: "Fri 5 Dec 10:00", or "Fri 5 Dec" for an all-day event. */
fun cardTime(ms: Long, allDay: Boolean, zone: ZoneId = ZoneId.systemDefault()): String {
    val at = Instant.ofEpochMilli(ms).atZone(if (allDay) ZoneOffset.UTC else zone)
    val pattern = if (allDay) "EEE d MMM" else "EEE d MMM HH:mm"
    return at.format(java.time.format.DateTimeFormatter.ofPattern(pattern, java.util.Locale.getDefault()))
}

/** The calendar [wanted] names (id or display name, any case), or his primary / first one when null. */
internal fun pickCalendar(calendars: List<WritableCalendar>, wanted: String?): WritableCalendar? {
    val key = wanted?.trim()?.takeIf { it.isNotEmpty() } ?: return calendars.firstOrNull { it.primary } ?: calendars.firstOrNull()
    return calendars.firstOrNull { it.id.toString() == key } ?: calendars.firstOrNull { it.name.equals(key, ignoreCase = true) }
}

/** Where a new event goes ([calendar]), or [ask]: he has two calendars of his own and named neither. */
internal data class AddTarget(val calendar: WritableCalendar?, val ask: Boolean = false)

private const val CALENDAR_PREFS = "calendar_defaults"
private const val DEFAULT_CALENDAR_KEY = "default_calendar_id"

/**
 * The calendar a new event goes to: the one the call names (remembered as his default when
 * [remember] and it is one of his own primary calendars, the choices `pick_calendar` lists; a
 * shared or secondary calendar named for one event never becomes the default), else his
 * remembered default while it can still be written, else his only primary calendar, else the
 * first one. Two or more primaries (one per account) and none named: ask him once ([AddTarget.ask]).
 */
internal fun addTarget(context: Context, calendars: List<WritableCalendar>, wanted: String?, remember: Boolean = true): AddTarget {
    val prefs = context.applicationContext.getSharedPreferences(CALENDAR_PREFS, Context.MODE_PRIVATE)
    if (!wanted.isNullOrBlank()) {
        val named = pickCalendar(calendars, wanted) ?: return AddTarget(null)
        if (remember && named.primary && named.his) prefs.edit { putLong(DEFAULT_CALENDAR_KEY, named.id) }
        return AddTarget(named)
    }
    val remembered = prefs.getLong(DEFAULT_CALENDAR_KEY, -1L)
    calendars.firstOrNull { it.id == remembered }?.let { return AddTarget(it) }
    val primaries = calendars.filter { it.primary }
    return if (primaries.size > 1) AddTarget(null, ask = true) else AddTarget(primaries.firstOrNull() ?: calendars.firstOrNull())
}

private fun readEvent(context: Context, id: Long): EventRow? {
    val projection = arrayOf(
        CalendarContract.Events._ID,
        CalendarContract.Events.CALENDAR_ID,
        CalendarContract.Events.TITLE,
        CalendarContract.Events.DTSTART,
        CalendarContract.Events.DTEND,
        CalendarContract.Events.ALL_DAY,
        CalendarContract.Events.EVENT_LOCATION,
        CalendarContract.Events.DESCRIPTION,
        CalendarContract.Events.RRULE,
        CalendarContract.Events.DELETED,
        CalendarContract.Events.ORGANIZER,
        CalendarContract.Events.IS_ORGANIZER,
    )
    context.contentResolver.query(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), projection, null, null, null)?.use { c ->
        if (!c.moveToFirst() || c.getInt(9) == 1) return null
        return EventRow(
            id = c.getLong(0),
            calendarId = c.getLong(1),
            title = c.getString(2).orEmpty(),
            start = c.getLong(3),
            end = if (c.isNull(4)) null else c.getLong(4),
            allDay = c.getInt(5) == 1,
            location = c.getString(6).orEmpty(),
            description = c.getString(7).orEmpty(),
            recurring = !c.getString(8).isNullOrBlank(),
            organizer = c.getString(10),
            isOrganizer = if (c.isNull(11)) null else c.getInt(11) == 1,
        )
    }
    return null
}

/**
 * Start and end in epoch ms. An all-day event runs from UTC midnight to UTC midnight (the calendar's
 * rule). A missing end is an hour later (a day for all-day); moving [existing]'s start alone keeps its
 * length. Null when a time can't be read or the end is not after the start.
 */
private fun eventTimes(startRaw: String?, endRaw: String?, allDay: Boolean, zone: ZoneId, existing: EventRow?): Pair<Long, Long>? {
    fun parse(raw: String): Long? = try {
        val time = parseCalendarTime(raw, zone)
        if (allDay) time.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() else time.toInstant().toEpochMilli()
    } catch (e: IllegalStateException) {
        null
    }
    val start = startRaw?.let { parse(it) ?: return null } ?: existing?.start?.let { old ->
        if (allDay && existing.allDay != allDay) {
            Instant.ofEpochMilli(old).atZone(zone).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        } else {
            old
        }
    } ?: return null
    val length = existing?.takeIf { it.allDay == allDay }?.end?.let { it - existing.start }?.takeIf { it > 0 } ?: if (allDay) DAY_MS else HOUR_MS
    val end = endRaw?.let { parse(it) ?: return null }?.let { if (allDay && it == start) it + DAY_MS else it } ?: (start + length)
    return if (end > start) start to end else null
}

private fun showTime(ms: Long, allDay: Boolean, zone: ZoneId): String =
    if (allDay) Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate().toString() else Instant.ofEpochMilli(ms).atZone(zone).withNano(0).toLocalDateTime().toString()

private fun calendarError(code: String, detail: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject {
        put("error", code)
        put("detail", detail)
    }.toString()))

private fun stringProp(description: String) = buildJsonObject {
    put("type", "string")
    put("description", description)
}

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() }

private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.trim()?.toLongOrNull() }

