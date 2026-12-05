package me.rerere.rikkahub.testsupport

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CalendarContract

/**
 * A small in-memory stand-in for Android's calendar provider (CalendarContract): calendars, events
 * by id, and the instances of a time window. Selections are ignored; the code under test filters
 * what it reads. Install with Robolectric.setupContentProvider(FakeCalendarProvider::class.java,
 * CalendarContract.AUTHORITY) and fill [calendars] / [events] through [current].
 */
class FakeCalendarProvider : ContentProvider() {

    val calendars = mutableListOf<Map<String, Any?>>()
    val events = linkedMapOf<Long, MutableMap<String, Any?>>()
    val attendees = mutableListOf<Map<String, Any?>>()

    /** The thread each query ran on (fix round 2, N2: a card never reads the calendar on the main thread). */
    val queryThreads: MutableList<Thread> = java.util.Collections.synchronizedList(mutableListOf())
    private var nextId = 1L

    override fun onCreate(): Boolean {
        current = this
        return true
    }

    /**
     * A calendar; [owner] other than [account] is a shared or subscribed one (the provider's rule).
     * [accountType] is the sync adapter's ("com.google"), or CalendarContract.ACCOUNT_TYPE_LOCAL.
     */
    fun addCalendar(
        id: Long,
        name: String,
        primary: Boolean = false,
        accessLevel: Int = CalendarContract.Calendars.CAL_ACCESS_OWNER,
        visible: Boolean = true,
        account: String = "sam@example.com",
        owner: String? = account,
        accountType: String = "com.google",
    ) {
        calendars += mapOf(
            CalendarContract.Calendars._ID to id,
            CalendarContract.Calendars.CALENDAR_DISPLAY_NAME to name,
            CalendarContract.Calendars.IS_PRIMARY to if (primary) 1 else 0,
            CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL to accessLevel,
            CalendarContract.Calendars.VISIBLE to if (visible) 1 else 0,
            CalendarContract.Calendars.ACCOUNT_NAME to account,
            CalendarContract.Calendars.OWNER_ACCOUNT to owner,
            CalendarContract.Calendars.ACCOUNT_TYPE to accountType,
        )
    }

    /**
     * An event. An all-day one is stored as the real provider stores it: from UTC midnight of its
     * first day ([begin] and [end] are then those UTC midnights). [organizer] and [isOrganizer] stay
     * unset (null) unless given, as on a calendar that does not record them.
     */
    fun addEvent(
        calendarId: Long,
        title: String,
        begin: Long,
        end: Long,
        allDay: Boolean = false,
        location: String = "",
        rrule: String? = null,
        organizer: String? = null,
        isOrganizer: Boolean? = null,
    ): Long =
        insertEvent(
            mutableMapOf(
                CalendarContract.Events.CALENDAR_ID to calendarId,
                CalendarContract.Events.TITLE to title,
                CalendarContract.Events.DTSTART to begin,
                CalendarContract.Events.DTEND to end,
                CalendarContract.Events.ALL_DAY to if (allDay) 1 else 0,
                CalendarContract.Events.EVENT_LOCATION to location,
                CalendarContract.Events.RRULE to rrule,
                CalendarContract.Events.ORGANIZER to organizer,
                CalendarContract.Events.IS_ORGANIZER to isOrganizer?.let { if (it) 1 else 0 },
            ),
        )

    /** An attendee of event [eventId]; the organizer is one too, as on the real provider. */
    fun addAttendee(eventId: Long, email: String, organizer: Boolean = false) {
        attendees += mapOf(
            CalendarContract.Attendees.EVENT_ID to eventId,
            CalendarContract.Attendees.ATTENDEE_EMAIL to email,
            CalendarContract.Attendees.ATTENDEE_RELATIONSHIP to
                if (organizer) CalendarContract.Attendees.RELATIONSHIP_ORGANIZER else CalendarContract.Attendees.RELATIONSHIP_ATTENDEE,
        )
    }

    private fun insertEvent(values: MutableMap<String, Any?>): Long {
        val id = nextId++
        values[CalendarContract.Events._ID] = id
        events[id] = values
        return id
    }

    private fun calendarName(id: Any?): String? =
        calendars.firstOrNull { it[CalendarContract.Calendars._ID] == (id as? Number)?.toLong() }?.get(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME) as? String

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        queryThreads += Thread.currentThread()
        val segments = uri.pathSegments
        val rows: List<Map<String, Any?>> = when (segments.firstOrNull()) {
            "calendars" -> calendars
            "events" -> segments.getOrNull(1)?.toLongOrNull()?.let { id -> listOfNotNull(events[id]) } ?: events.values.toList()
            // The caller asks for one event's attendees (event_id = ?).
            "attendees" -> attendees.filter { row -> selectionArgs.isNullOrEmpty() || row[CalendarContract.Attendees.EVENT_ID].toString() == selectionArgs[0] }
            "instances" -> {
                val begin = segments.getOrNull(2)?.toLongOrNull() ?: Long.MIN_VALUE
                val end = segments.getOrNull(3)?.toLongOrNull() ?: Long.MAX_VALUE
                // Inclusive, like the real provider's "begin <= ? AND end >= ?".
                events.values
                    .filter { (it[CalendarContract.Events.DTSTART] as Long) <= end && ((it[CalendarContract.Events.DTEND] as? Long) ?: Long.MAX_VALUE) >= begin }
                    .map { event ->
                        event + mapOf(
                            CalendarContract.Instances.EVENT_ID to event[CalendarContract.Events._ID],
                            CalendarContract.Instances.BEGIN to event[CalendarContract.Events.DTSTART],
                            CalendarContract.Instances.END to event[CalendarContract.Events.DTEND],
                            CalendarContract.Instances.CALENDAR_DISPLAY_NAME to calendarName(event[CalendarContract.Events.CALENDAR_ID]),
                        )
                    }
                    .sortedBy { it[CalendarContract.Instances.BEGIN] as Long }
            }
            else -> emptyList()
        }
        val columns = projection ?: rows.firstOrNull()?.keys?.toTypedArray() ?: emptyArray()
        val cursor = MatrixCursor(columns)
        rows.forEach { row ->
            cursor.addRow(columns.map { column ->
                when {
                    column == CalendarContract.Events.CALENDAR_DISPLAY_NAME && row[column] == null -> calendarName(row[CalendarContract.Events.CALENDAR_ID])
                    column == CalendarContract.Events.DELETED -> 0
                    else -> row[column]
                }
            })
        }
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        if (uri.pathSegments.firstOrNull() != "events" || values == null) return null
        val id = insertEvent(values.keySet().associateWith { values.get(it) }.toMutableMap())
        return ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id)
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        val id = uri.pathSegments.getOrNull(1)?.toLongOrNull() ?: return 0
        val row = events[id] ?: return 0
        values?.keySet()?.forEach { row[it] = values.get(it) }
        return 1
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        val id = uri.pathSegments.getOrNull(1)?.toLongOrNull() ?: return 0
        return if (events.remove(id) != null) 1 else 0
    }

    override fun getType(uri: Uri): String? = null

    companion object {
        /** The provider Robolectric made for the running test. */
        lateinit var current: FakeCalendarProvider
    }
}
