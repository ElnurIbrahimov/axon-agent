package me.rerere.rikkahub.workflow

import java.io.File
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.trigger.CalendarSoonEvent
import me.rerere.rikkahub.workflow.trigger.calendarEventDue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M45 - trigger breadth: screen_unlocked + calendar_event_soon. */
class TriggerBreadthTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `calendar due-scan picks the earliest unseen event in the window`() {
        val now = 1_000_000L
        val events = listOf(
            CalendarSoonEvent(eventId = 1, beginMs = now + 25 * 60_000L, title = "Far"),
            CalendarSoonEvent(eventId = 2, beginMs = now + 5 * 60_000L, title = "Soon"),
            CalendarSoonEvent(eventId = 3, beginMs = now + 8 * 60_000L, title = "Also soon"),
        )
        val due = calendarEventDue(events, now, minutesBefore = 10, alreadyFired = emptySet())
        assertEquals(2L, due?.eventId)
    }

    @Test
    fun `calendar due-scan respects dedup and the window edges`() {
        val now = 1_000_000L
        val events = listOf(
            CalendarSoonEvent(eventId = 2, beginMs = now + 5 * 60_000L, title = "Soon"),
            CalendarSoonEvent(eventId = 3, beginMs = now + 8 * 60_000L, title = "Also soon"),
            CalendarSoonEvent(eventId = 4, beginMs = now + 11 * 60_000L, title = "Outside"),
            CalendarSoonEvent(eventId = 5, beginMs = now - 60_000L, title = "Started"),
        )
        // 2 already fired -> 3 is next; 4 outside the 10-minute window; 5 already began.
        val due = calendarEventDue(events, now, minutesBefore = 10, alreadyFired = setOf("2@${now + 5 * 60_000L}"))
        assertEquals(3L, due?.eventId)
        assertNull(calendarEventDue(events, now, minutesBefore = 0, alreadyFired = setOf("3@${now + 8 * 60_000L}")))
    }

    @Test
    fun `new trigger types serialize and deserialize`() {
        val json = Json { ignoreUnknownKeys = true }
        val unlocked = json.decodeFromString(TriggerSpec.serializer(), """{"type":"screen_unlocked"}""")
        assertTrue(unlocked is TriggerSpec.ScreenUnlocked)
        val soon = json.decodeFromString(TriggerSpec.serializer(), """{"type":"calendar_event_soon","minutes_before":5}""")
        assertTrue(soon is TriggerSpec.CalendarEventSoon)
        assertEquals(5, (soon as TriggerSpec.CalendarEventSoon).minutesBefore)
        val encoded = json.encodeToString(TriggerSpec.serializer(), soon)
        assertTrue(encoded.contains("calendar_event_soon"))
    }

    @Test
    fun `trigger breadth is wired end to end`() {
        val spec = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/model/TriggerSpec.kt").readText().replace("\r\n", "\n")
        assertTrue(spec.contains("screen_unlocked"))
        assertTrue(spec.contains("calendar_event_soon"))

        val broadcasts = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/trigger/BroadcastTriggers.kt").readText().replace("\r\n", "\n")
        assertTrue(broadcasts.contains("ACTION_USER_PRESENT"))

        val registry = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/trigger/TriggerRegistry.kt").readText().replace("\r\n", "\n")
        assertTrue(registry.contains("CalendarSoonTriggerFamily"))
        assertTrue(registry.contains("fireFromCalendarWorker"))

        val tools = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/tools/WorkflowTools.kt").readText().replace("\r\n", "\n")
        assertTrue(tools.contains("calendar_event_soon"))
        assertTrue(tools.contains("screen_unlocked"))
    }
}
