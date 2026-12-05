package me.rerere.rikkahub.data.ai.tools.local

import android.Manifest
import android.app.Application
import android.provider.CalendarContract
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.PRESENCE_ONLY
import me.rerere.rikkahub.data.ai.tools.TOOL_POLICY_CLASSES
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.ToolPolicyClass
import me.rerere.rikkahub.testsupport.FakeCalendarProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.uuid.Uuid

/**
 * T5: calendar_add_event, calendar_update_event and calendar_delete_event edit his calendar
 * directly through CalendarContract (create_calendar_event only opens the Calendar app). Each
 * reads the row back for its effect; each asks, the delete can never be remembered, none runs
 * unattended, and none runs in a turn he is not present for. A Robolectric content provider
 * stands in for the phone's calendar.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CalendarWriteToolTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val zone = ZoneId.of("Asia/Baku")
    private lateinit var cal: FakeCalendarProvider

    /** His in-app chat: present. */
    private val inApp = ToolInvocationContext(callerConversationId = Uuid.random().toString())

    @Before
    fun setUp() {
        cal = Robolectric.setupContentProvider(FakeCalendarProvider::class.java, CalendarContract.AUTHORITY)
        cal.addCalendar(1, "Holidays", accessLevel = CalendarContract.Calendars.CAL_ACCESS_READ)
        cal.addCalendar(2, "Personal", primary = true)
        cal.addCalendar(3, "Work")
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
    }

    private fun call(tool: me.rerere.ai.core.Tool, args: String): JsonObject = runBlocking {
        val text = tool.execute(Json.parseToJsonElement(args)).filterIsInstance<UIMessagePart.Text>().single().text
        Json.parseToJsonElement(text).jsonObject
    }

    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content

    private fun ms(text: String) = LocalDateTime.parse(text).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun addUpdateAndDeleteById() {
        val added = call(calendarAddEventTool(app, inApp, zone), """{"title":"Dentist","start":"2026-12-05T16:00","location":"Nizami st."}""")
        assertNull(added.toString(), added.str("error"))
        assertEquals("verified", added.str("effect"))
        val id = added["event_id"]!!.jsonPrimitive.long
        val row = cal.events.getValue(id)
        assertEquals("Dentist", row[CalendarContract.Events.TITLE])
        assertEquals("the default calendar is his primary writable one", 2L, (row[CalendarContract.Events.CALENDAR_ID] as Number).toLong())
        assertEquals(ms("2026-12-05T16:00"), row[CalendarContract.Events.DTSTART])
        assertEquals("an hour when no end is given", ms("2026-12-05T17:00"), row[CalendarContract.Events.DTEND])
        assertEquals("Asia/Baku", row[CalendarContract.Events.EVENT_TIMEZONE])

        // Moved to Thursday at 15:00: the hour-long event keeps its length.
        val moved = call(calendarUpdateEventTool(app, inApp, zone), """{"event_id":$id,"start":"2026-12-04T15:00","title":"Dentist (moved)"}""")
        assertNull(moved.toString(), moved.str("error"))
        assertEquals("verified", moved.str("effect"))
        assertEquals("Dentist (moved)", row[CalendarContract.Events.TITLE])
        assertEquals(ms("2026-12-04T15:00"), row[CalendarContract.Events.DTSTART])
        assertEquals(ms("2026-12-04T16:00"), row[CalendarContract.Events.DTEND])

        val deleted = call(calendarDeleteEventTool(app, inApp, zone), """{"event_id":$id}""")
        assertNull(deleted.toString(), deleted.str("error"))
        assertEquals("verified", deleted.str("effect"))
        assertFalse(id in cal.events)

        assertEquals("unknown_event", call(calendarDeleteEventTool(app, inApp, zone), """{"event_id":$id}""").str("error"))
        assertEquals("unknown_event", call(calendarUpdateEventTool(app, inApp, zone), """{"event_id":999,"title":"x"}""").str("error"))
    }

    @Test
    fun theCalendarHePicksAndAllDayEvents() {
        val work = call(calendarAddEventTool(app, inApp, zone), """{"title":"Review","start":"2026-12-07T10:00","end":"2026-12-07T11:30","calendar":"work"}""")
        assertEquals(3L, (cal.events.getValue(work["event_id"]!!.jsonPrimitive.long)[CalendarContract.Events.CALENDAR_ID] as Number).toLong())
        assertEquals("Work", work.str("calendar"))

        val unknown = call(calendarAddEventTool(app, inApp, zone), """{"title":"x","start":"2026-12-07T10:00","calendar":"Holidays"}""")
        assertEquals("a read-only calendar is not offered", "unknown_calendar", unknown.str("error"))
        assertTrue(unknown.toString(), unknown.str("detail")!!.contains("Personal") && unknown.str("detail")!!.contains("Work"))

        val holiday = call(calendarAddEventTool(app, inApp, zone), """{"title":"Novruz","start":"2027-03-20","all_day":true}""")
        val row = cal.events.getValue(holiday["event_id"]!!.jsonPrimitive.long)
        assertEquals("all-day starts at UTC midnight", java.time.LocalDate.parse("2027-03-20").atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli(), row[CalendarContract.Events.DTSTART])
        assertEquals("UTC", row[CalendarContract.Events.EVENT_TIMEZONE])
        assertEquals(1, (row[CalendarContract.Events.ALL_DAY] as Number).toInt())

        val bad = call(calendarAddEventTool(app, inApp, zone), """{"title":"x","start":"2026-12-07T10:00","end":"2026-12-07T09:00"}""")
        assertEquals("invalid_arguments", bad.str("error"))
        assertEquals("invalid_arguments", call(calendarAddEventTool(app, inApp, zone), """{"start":"2026-12-07T10:00"}""").str("error"))
    }

    @Test
    fun noCalendarPermissionIsSaidPlainly() {
        shadowOf(app).denyPermissions(Manifest.permission.WRITE_CALENDAR)
        val result = call(calendarAddEventTool(app, inApp, zone), """{"title":"x","start":"2026-12-07T10:00"}""")
        assertEquals("NO_PERMISSION", result.str("error"))
        assertTrue(cal.events.isEmpty())
    }

    @Test
    fun refusedInTurnsHeIsNotPresentFor() {
        val id = cal.addEvent(2, "Standup", ms("2026-12-05T10:00"), ms("2026-12-05T10:15"))
        fun ctx(conversation: Uuid, headless: Boolean) = ToolInvocationContext(callerConversationId = conversation.toString(), isHeadless = headless, isOwnerChannel = headless)
        val group = ctx(Uuid.random(), headless = true)
        for ((tool, args) in listOf(
            calendarAddEventTool(app, group, zone) to """{"title":"x","start":"2026-12-07T10:00"}""",
            calendarUpdateEventTool(app, group, zone) to """{"event_id":$id,"title":"hijacked"}""",
            calendarDeleteEventTool(app, group, zone) to """{"event_id":$id}""",
        )) {
            assertEquals(tool.name, "not_present", call(tool, args).str("error"))
        }
        assertEquals("Standup", cal.events.getValue(id)[CalendarContract.Events.TITLE])
        assertEquals(1, cal.events.size)
    }

    @Test
    fun eachAsksTheDeleteIsNeverRememberedNoneRunsUnattended() {
        for (name in listOf(CALENDAR_ADD_EVENT_TOOL, CALENDAR_UPDATE_EVENT_TOOL, CALENDAR_DELETE_EVENT_TOOL)) {
            assertEquals(name, ToolPolicyClass.WRITE_LOCAL, TOOL_POLICY_CLASSES[name])
            assertTrue("$name asks", ToolApprovalDefaults.requiresApproval(name))
            assertFalse("$name never runs unattended", ToolApprovalDefaults.allowedUnattended(name))
            assertTrue(name in ToolApprovalDefaults.UNATTENDED_FORBIDDEN)
            assertTrue("$name only when he is present", name in PRESENCE_ONLY)
        }
        assertFalse("a delete always asks: no Always allow", ToolApprovalDefaults.allowsAlwaysAllow(CALENDAR_DELETE_EVENT_TOOL))
        assertTrue(CALENDAR_DELETE_EVENT_TOOL in ToolApprovalDefaults.NO_ALWAYS_ALLOW)
    }

    // ---- fix round 1, I2: bounded and readable ----

    private fun systemMs(text: String) = LocalDateTime.parse(text).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    @Test
    fun theCardNamesTheEventItsTimeAndItsCalendar() {
        val id = cal.addEvent(2, "Dentist", systemMs("2026-12-05T10:00"), systemMs("2026-12-05T11:00"))
        fun card(name: String, args: String) = me.rerere.rikkahub.service.approvalSentenceFor(
            app,
            UIMessagePart.Tool(toolCallId = "c", toolName = name, input = args),
        ).text
        assertEquals("Delete “Dentist” Sat 5 Dec 10:00 from Personal", card(CALENDAR_DELETE_EVENT_TOOL, """{"event_id":$id}"""))
        val change = card(CALENDAR_UPDATE_EVENT_TOOL, """{"event_id":$id,"start":"2026-12-04T15:00"}""")
        assertTrue(change, change.startsWith("Change “Dentist” Sat 5 Dec 10:00 in Personal"))
        assertTrue(change, change.contains("Fri 4 Dec 15:00"))
    }

    @Test
    fun anEventWithGuestsIsLeftToHisCalendarApp() {
        val meeting = cal.addEvent(2, "Team review", ms("2026-12-05T15:00"), ms("2026-12-05T16:00"))
        cal.addAttendee(meeting, "sam@example.com", organizer = true)
        cal.addAttendee(meeting, "rashad@example.com")
        assertEquals("event_has_guests", call(calendarDeleteEventTool(app, inApp, zone), """{"event_id":$meeting}""").str("error"))
        assertEquals("event_has_guests", call(calendarUpdateEventTool(app, inApp, zone), """{"event_id":$meeting,"title":"x"}""").str("error"))
        assertEquals("Team review", cal.events.getValue(meeting)[CalendarContract.Events.TITLE])

        // Only himself on it: his own event.
        val solo = cal.addEvent(2, "Gym", ms("2026-12-06T08:00"), ms("2026-12-06T09:00"))
        cal.addAttendee(solo, "sam@example.com", organizer = true)
        assertEquals("verified", call(calendarDeleteEventTool(app, inApp, zone), """{"event_id":$solo}""").str("effect"))
    }

    @Test
    fun aSharedCalendarIsRefusedUnlessHeNamesIt() {
        cal.addCalendar(4, "Team", account = "sam@example.com", owner = "team@example.com", accessLevel = CalendarContract.Calendars.CAL_ACCESS_EDITOR)
        val shared = cal.addEvent(4, "Offsite", ms("2026-12-08T10:00"), ms("2026-12-08T12:00"))
        val refused = call(calendarDeleteEventTool(app, inApp, zone), """{"event_id":$shared}""")
        assertEquals("not_his_calendar", refused.str("error"))
        // Fix round 2, O3: the detail never hands the model the argument to retry with.
        assertTrue(refused.toString(), refused.str("detail")!!.contains("ask him which calendar; pass calendar only when he names it"))
        assertFalse(refused.toString(), refused.str("detail")!!.contains("calendar: \""))
        assertEquals("not_his_calendar", call(calendarUpdateEventTool(app, inApp, zone), """{"event_id":$shared,"title":"x"}""").str("error"))
        assertTrue(shared in cal.events)
        assertEquals("verified", call(calendarUpdateEventTool(app, inApp, zone), """{"event_id":$shared,"title":"Offsite (moved)","calendar":"Team"}""").str("effect"))
        assertEquals("verified", call(calendarDeleteEventTool(app, inApp, zone), """{"event_id":$shared,"calendar":"team"}""").str("effect"))
        assertFalse(shared in cal.events)
    }

    @Test
    fun aChatGrantNeverCoversADelete() {
        assertFalse(ToolApprovalDefaults.chatGrantCovers(CALENDAR_DELETE_EVENT_TOOL, """{"event_id":7}"""))
        assertTrue("an edit can still be allowed for the chat", ToolApprovalDefaults.chatGrantCovers(CALENDAR_UPDATE_EVENT_TOOL, """{"event_id":7}"""))
        assertTrue(CALENDAR_DELETE_EVENT_TOOL in ToolApprovalDefaults.NO_CHAT_GRANT)
        val keyboard = me.rerere.rikkahub.service.buildApprovalKeyboard("call-1", CALENDAR_DELETE_EVENT_TOOL).toString()
        assertFalse("Telegram offers no chat grant for it", keyboard.contains("this chat"))
    }

    @Test
    fun underYoloEveryEditAsksOnlyAfterOutsideText() {
        // Fix round 2, N5: what tool-surface.md says about YOLO. calendar_query's events are outside text.
        // Wave 1 (Z1-A minor): an add or an update a page asked for asks too.
        fun asks(tool: String, args: String, outside: String?) = me.rerere.rikkahub.data.ai.tools.YoloTripwire.trips(tool, args, null, outside)
        assertTrue("the delete after a calendar_query", asks(CALENDAR_DELETE_EVENT_TOOL, """{"event_id":7}""", "calendar_query"))
        assertFalse("the delete with no outside text", asks(CALENDAR_DELETE_EVENT_TOOL, """{"event_id":7}""", null))
        assertTrue("an update", asks(CALENDAR_UPDATE_EVENT_TOOL, """{"event_id":7,"title":"x"}""", "calendar_query"))
        assertTrue("an add", asks(CALENDAR_ADD_EVENT_TOOL, """{"title":"x","start":"2026-12-07T10:00"}""", "calendar_query"))
        assertFalse("an add with no outside text", asks(CALENDAR_ADD_EVENT_TOOL, """{"title":"x","start":"2026-12-07T10:00"}""", null))
    }

    @Test
    fun twoPrimaryCalendarsAndNoneNamedAsksWhichOnceThenRemembers() {
        // Fix round 1, m1: each account's own calendar is primary, so "the" primary was row order.
        cal.addCalendar(5, "Work (Google)", primary = true, account = "sam@work.example")
        val ask = call(calendarAddEventTool(app, inApp, zone), """{"title":"Dentist","start":"2026-12-05T16:00"}""")
        assertEquals("pick_calendar", ask.str("error"))
        assertTrue(ask.toString(), ask.str("detail")!!.contains("Personal") && ask.str("detail")!!.contains("Work (Google)"))
        assertTrue("nothing added", cal.events.isEmpty())

        val named = call(calendarAddEventTool(app, inApp, zone), """{"title":"Dentist","start":"2026-12-05T16:00","calendar":"Personal"}""")
        assertEquals("Personal", named.str("calendar"))
        val next = call(calendarAddEventTool(app, inApp, zone), """{"title":"Gym","start":"2026-12-06T08:00"}""")
        assertEquals("his pick is remembered", "Personal", next.str("calendar"))
    }

    // ---- fix round 1, m7: the cases the review found untested ----

    @Test
    fun aReadOnlyCalendarsEventIsNeitherChangedNorDeleted() {
        val holiday = cal.addEvent(1, "Novruz", ms("2027-03-20T00:00"), ms("2027-03-21T00:00"))
        assertEquals("read_only_calendar", call(calendarUpdateEventTool(app, inApp, zone), """{"event_id":$holiday,"title":"x"}""").str("error"))
        assertEquals("read_only_calendar", call(calendarDeleteEventTool(app, inApp, zone), """{"event_id":$holiday}""").str("error"))
        assertEquals("Novruz", cal.events.getValue(holiday)[CalendarContract.Events.TITLE])
    }

    @Test
    fun aRepeatingEventsTimeAndDeletionStayInHisCalendarApp() {
        val weekly = cal.addEvent(2, "Standup", ms("2026-12-07T10:00"), ms("2026-12-07T10:15"), rrule = "FREQ=WEEKLY")
        assertEquals("recurring_event", call(calendarDeleteEventTool(app, inApp, zone), """{"event_id":$weekly}""").str("error"))
        assertEquals("recurring_event", call(calendarUpdateEventTool(app, inApp, zone), """{"event_id":$weekly,"start":"2026-12-07T11:00"}""").str("error"))
        assertEquals("its title may still change", "verified", call(calendarUpdateEventTool(app, inApp, zone), """{"event_id":$weekly,"title":"Daily sync"}""").str("effect"))
        assertTrue(weekly in cal.events)
    }

    @Test
    fun hisOwnTelegramChatMayEditHisCalendar() {
        val owner = Uuid.random()
        me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.mark(owner)
        try {
            val dm = ToolInvocationContext(callerConversationId = owner.toString(), isHeadless = true, isOwnerChannel = true)
            assertEquals("verified", call(calendarAddEventTool(app, dm, zone), """{"title":"Dentist","start":"2026-12-05T16:00"}""").str("effect"))
        } finally {
            me.rerere.rikkahub.data.ai.memory.OwnerDirectChats.unmark(owner)
        }
    }

    // ---- fix round 2 ----

    @Test
    fun aSyncedCalendarWithNoOwnerIsNotHisALocalOneIs() {
        // N3: a sync adapter that leaves OWNER_ACCOUNT empty on a calendar shared with him.
        cal.addCalendar(6, "Colleague", account = "sam@example.com", owner = null)
        val synced = cal.addEvent(6, "Their review", ms("2026-12-08T10:00"), ms("2026-12-08T11:00"))
        assertEquals("not_his_calendar", call(calendarDeleteEventTool(app, inApp, zone), """{"event_id":$synced}""").str("error"))
        assertTrue(synced in cal.events)

        cal.addCalendar(7, "Phone", account = "Phone", owner = null, accountType = CalendarContract.ACCOUNT_TYPE_LOCAL)
        val local = cal.addEvent(7, "Haircut", ms("2026-12-09T10:00"), ms("2026-12-09T11:00"))
        assertEquals("verified", call(calendarDeleteEventTool(app, inApp, zone), """{"event_id":$local}""").str("effect"))
    }

    @Test
    fun aCalendarHeOwnsOnHisAccountIsHis() {
        // O4: a Google secondary calendar he made has its own id as OWNER_ACCOUNT, at owner access.
        cal.addCalendar(8, "Family", account = "sam@example.com", owner = "family123@group.calendar.google.com")
        val dinner = cal.addEvent(8, "Dinner", ms("2026-12-08T19:00"), ms("2026-12-08T21:00"))
        assertEquals("verified", call(calendarUpdateEventTool(app, inApp, zone), """{"event_id":$dinner,"title":"Family dinner"}""").str("effect"))
    }

    @Test
    fun anInvitationWithNoGuestRowsIsStillLeftToHisCalendarApp() {
        // O5: someone else organizes it, and no attendee rows were synced.
        val board = cal.addEvent(2, "Board meeting", ms("2026-12-08T10:00"), ms("2026-12-08T11:00"), organizer = "ceo@example.com")
        assertEquals("event_has_guests", call(calendarDeleteEventTool(app, inApp, zone), """{"event_id":$board}""").str("error"))
        val invited = cal.addEvent(2, "Lunch", ms("2026-12-08T13:00"), ms("2026-12-08T14:00"), isOrganizer = false)
        assertEquals("event_has_guests", call(calendarUpdateEventTool(app, inApp, zone), """{"event_id":$invited,"title":"x"}""").str("error"))
        assertTrue(board in cal.events)
        assertEquals("Lunch", cal.events.getValue(invited)[CalendarContract.Events.TITLE])

        val own = cal.addEvent(2, "Gym", ms("2026-12-08T08:00"), ms("2026-12-08T09:00"), organizer = "sam@example.com", isOrganizer = true)
        assertEquals("verified", call(calendarDeleteEventTool(app, inApp, zone), """{"event_id":$own}""").str("effect"))
    }

    @Test
    fun aCalendarNamedOnceBecomesTheDefaultOnlyWhenItIsHisPrimary() {
        // N4: "add the offsite to the Team calendar" must not send every later event to Team.
        cal.addCalendar(4, "Team", account = "sam@example.com", owner = "team@example.com", accessLevel = CalendarContract.Calendars.CAL_ACCESS_EDITOR)
        assertEquals("Team", call(calendarAddEventTool(app, inApp, zone), """{"title":"Offsite","start":"2026-12-08T10:00","calendar":"Team"}""").str("calendar"))
        assertEquals("Personal", call(calendarAddEventTool(app, inApp, zone), """{"title":"Dentist","start":"2026-12-09T16:00"}""").str("calendar"))
        // His own calendar that is not a primary one: used when named, not remembered.
        assertEquals("Work", call(calendarAddEventTool(app, inApp, zone), """{"title":"Review","start":"2026-12-10T10:00","calendar":"Work"}""").str("calendar"))
        assertEquals("Personal", call(calendarAddEventTool(app, inApp, zone), """{"title":"Gym","start":"2026-12-11T08:00"}""").str("calendar"))
    }

    private fun card(name: String, args: String) = me.rerere.rikkahub.service.approvalSentenceFor(
        app,
        UIMessagePart.Tool(toolCallId = "c", toolName = name, input = args),
    )

    @Test
    fun anUntitledEventIsNamedSo() {
        // O12: not "Delete “” …".
        val id = cal.addEvent(2, "", systemMs("2026-12-05T10:00"), systemMs("2026-12-05T11:00"))
        assertEquals("Delete an untitled event Sat 5 Dec 10:00 from Personal", card(CALENDAR_DELETE_EVENT_TOOL, """{"event_id":$id}""").text)
    }

    @Test
    fun theUpdateCardNamesEveryChangeOrIsNotComplete() {
        // N6: the new notes and an all-day switch are on the card; a change it can't name keeps it incomplete.
        val id = cal.addEvent(2, "Dentist", systemMs("2026-12-05T10:00"), systemMs("2026-12-05T11:00"))
        val notes = card(CALENDAR_UPDATE_EVENT_TOOL, """{"event_id":$id,"description":"Bring the X-ray"}""")
        assertTrue(notes.text, notes.text.contains("notes “Bring the X-ray”"))
        assertTrue(notes.complete)
        val allDay = card(CALENDAR_UPDATE_EVENT_TOOL, """{"event_id":$id,"all_day":true}""")
        assertTrue(allDay.text, allDay.text.endsWith(": all day"))
        assertTrue(allDay.complete)
        assertTrue(card(CALENDAR_UPDATE_EVENT_TOOL, """{"event_id":$id,"title":"Dentist (moved)"}""").complete)
        assertFalse("notes cleared: the card can't say it", card(CALENDAR_UPDATE_EVENT_TOOL, """{"event_id":$id,"description":""}""").complete)
        assertFalse("an argument the card does not know", card(CALENDAR_UPDATE_EVENT_TOOL, """{"event_id":$id,"color":"red"}""").complete)
    }
}
