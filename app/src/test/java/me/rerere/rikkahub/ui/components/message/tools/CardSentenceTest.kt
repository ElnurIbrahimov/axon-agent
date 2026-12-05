package me.rerere.rikkahub.ui.components.message.tools

import android.Manifest
import android.app.Application
import android.os.Looper
import android.provider.CalendarContract
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.CALENDAR_DELETE_EVENT_TOOL
import me.rerere.rikkahub.data.ai.tools.local.CALENDAR_UPDATE_EVENT_TOOL
import me.rerere.rikkahub.testsupport.FakeCalendarProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Fix round 2, N2: a calendar card names the event, read from the phone's calendar. That read
 * never runs on the main thread, and runs once per call however often the card is drawn.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CardSentenceTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun aCalendarCardReadsTheCalendarOffTheMainThreadOncePerCall() {
        val app = RuntimeEnvironment.getApplication()
        val cal = Robolectric.setupContentProvider(FakeCalendarProvider::class.java, CalendarContract.AUTHORITY)
        cal.addCalendar(2, "Personal", primary = true)
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        fun at(text: String) = LocalDateTime.parse(text).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val id = cal.addEvent(2, "Dentist", at("2026-12-05T10:00"), at("2026-12-05T11:00"))
        val tool = UIMessagePart.Tool(toolCallId = "call-n2", toolName = CALENDAR_DELETE_EVENT_TOOL, input = """{"event_id":$id}""")

        val first = mutableListOf<CardSentence>()
        val again = mutableListOf<CardSentence>()
        var drawnAgain by mutableStateOf(false)
        compose.setContent {
            first += rememberCardSentence(tool)
            if (drawnAgain) again += rememberCardSentence(tool)
        }
        compose.waitUntil(5_000) { first.last().ready }

        assertFalse("drawn first from the call as given", first.first().ready)
        assertEquals("Delete “Dentist” Sat 5 Dec 10:00 from Personal", first.last().sentence.text)
        val main = Looper.getMainLooper().thread
        val reads = cal.queryThreads.toList()
        assertTrue("the calendar was read", reads.isNotEmpty())
        assertTrue("never on the main thread: $reads", reads.none { it == main })

        drawnAgain = true
        compose.waitForIdle()
        assertTrue("the same call is not read again", again.first().ready)
        assertEquals(reads.size, cal.queryThreads.size)
    }

    @Test
    fun twoCallsWithTheSameIdEachNameTheirOwnEvent() {
        // Fix round 3, N8: call ids repeat (Kimi's functions.<name>:<n> counts per chat), so a card
        // must never be drawn from another call's read.
        val app = RuntimeEnvironment.getApplication()
        val cal = Robolectric.setupContentProvider(FakeCalendarProvider::class.java, CalendarContract.AUTHORITY)
        cal.addCalendar(2, "Personal", primary = true)
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        fun at(text: String) = LocalDateTime.parse(text).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val dentist = cal.addEvent(2, "Dentist", at("2026-12-05T10:00"), at("2026-12-05T11:00"))
        val board = cal.addEvent(2, "Board meeting", at("2026-12-07T09:00"), at("2026-12-07T10:00"))
        fun update(eventId: Long) = UIMessagePart.Tool(
            toolCallId = "functions.calendar_update_event:1",
            toolName = CALENDAR_UPDATE_EVENT_TOOL,
            input = """{"event_id":$eventId,"title":"Moved"}""",
        )
        val inChatA = update(dentist)
        val inChatB = update(board)

        var shown by mutableStateOf(inChatA)
        val drawn = mutableListOf<Pair<UIMessagePart.Tool, CardSentence>>()
        compose.setContent {
            val tool = shown
            key(tool.input) { drawn += tool to rememberCardSentence(tool) }
        }
        compose.waitUntil(5_000) { drawn.last().second.ready }
        assertTrue(drawn.last().second.sentence.text, drawn.last().second.sentence.text.startsWith("Change “Dentist”"))

        shown = inChatB
        compose.waitForIdle()
        val firstOfB = drawn.first { it.first === inChatB }.second
        assertFalse("B is not drawn from A's read", firstOfB.ready)
        assertFalse("nor approvable in place from it", me.rerere.rikkahub.ui.components.waiting.canApproveInLane(inChatB, firstOfB))
        compose.waitUntil(5_000) { drawn.last().second.ready }
        assertTrue(drawn.last().second.sentence.text, drawn.last().second.sentence.text.startsWith("Change “Board meeting”"))
    }

    @Test
    fun theNextWaitingCallDrawnInTheAnsweredOnesPlaceStartsUnread() {
        // X carry-over 5 (N10): the waiting lane draws the chat's next waiting call in the same
        // slot once he answers the first, with no key of its own. Only rememberCardSentence's own
        // key(call) keeps the answered call's read from carrying over.
        val app = RuntimeEnvironment.getApplication()
        val cal = Robolectric.setupContentProvider(FakeCalendarProvider::class.java, CalendarContract.AUTHORITY)
        cal.addCalendar(2, "Personal", primary = true)
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        fun at(text: String) = LocalDateTime.parse(text).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val dentist = cal.addEvent(2, "Dentist", at("2026-12-05T10:00"), at("2026-12-05T11:00"))
        val board = cal.addEvent(2, "Board meeting", at("2026-12-07T09:00"), at("2026-12-07T10:00"))
        fun update(eventId: Long) = UIMessagePart.Tool(
            toolCallId = "functions.calendar_update_event:7",
            toolName = CALENDAR_UPDATE_EVENT_TOOL,
            input = """{"event_id":$eventId,"title":"Renamed"}""",
        )
        val answered = update(dentist)
        val next = update(board)

        var shown by mutableStateOf(answered)
        val drawn = mutableListOf<Pair<UIMessagePart.Tool, CardSentence>>()
        compose.setContent {
            val tool = shown
            drawn += tool to rememberCardSentence(tool)
        }
        compose.waitUntil(5_000) { drawn.last().second.ready }
        assertTrue(drawn.last().second.sentence.text, drawn.last().second.sentence.text.startsWith("Change “Dentist”"))

        shown = next
        compose.waitForIdle()
        val firstOfNext = drawn.first { it.first === next }.second
        assertFalse("the next call is not drawn from the answered one's read", firstOfNext.ready)
        assertFalse("nor approvable in place from it", me.rerere.rikkahub.ui.components.waiting.canApproveInLane(next, firstOfNext))
        compose.waitUntil(5_000) { drawn.last().second.ready }
        assertTrue(drawn.last().second.sentence.text, drawn.last().second.sentence.text.startsWith("Change “Board meeting”"))
    }
}
