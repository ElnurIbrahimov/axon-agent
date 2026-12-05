package me.rerere.rikkahub.data.ai.memory.surprise

import android.app.Application
import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.phone.PhoneDays
import me.rerere.rikkahub.data.phone.UsageEventLite
import me.rerere.rikkahub.data.phone.UsageKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** observation_coverage: what each channel saw of a day, so a gap is "not watching", not "nothing". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CoverageCompilerTest {

    private fun screen(kind: UsageKind, at: Long) = UsageEventLite("android", kind, at)

    @Test
    fun `screen on and off pair into interactive minutes`() {
        val events = listOf(
            screen(UsageKind.SCREEN_ON, START + 7 * HOUR),
            screen(UsageKind.SCREEN_OFF, START + 7 * HOUR + 20 * MIN),
            // App events are not screen events.
            UsageEventLite("org.telegram.messenger", UsageKind.FOREGROUND, START + 8 * HOUR),
            screen(UsageKind.SCREEN_ON, START + 12 * HOUR),
            screen(UsageKind.SCREEN_ON, START + 12 * HOUR + 5 * MIN), // repeated on: still one stretch
            screen(UsageKind.SCREEN_OFF, START + 12 * HOUR + 45 * MIN),
        )
        assertEquals(20 + 45, CoverageCompiler.interactiveMinutes(events, START, END))
    }

    @Test
    fun `interactive minutes are clamped to the day`() {
        val events = listOf(
            // On before midnight (read through the lookback), off after it.
            screen(UsageKind.SCREEN_ON, START - 30 * MIN),
            screen(UsageKind.SCREEN_OFF, START + 10 * MIN),
            // Still on when the day ends.
            screen(UsageKind.SCREEN_ON, END - 15 * MIN),
        )
        assertEquals(10 + 15, CoverageCompiler.interactiveMinutes(events, START, END))
        // A first event that is "off" means the screen was on since before the window.
        assertEquals(25, CoverageCompiler.interactiveMinutes(listOf(screen(UsageKind.SCREEN_OFF, START + 25 * MIN)), START, END))
        // A shutdown ends a stretch; a later stray "off" adds nothing.
        val shutdown = listOf(
            screen(UsageKind.SCREEN_ON, START + HOUR),
            screen(UsageKind.SHUTDOWN, START + HOUR + 4 * MIN),
            screen(UsageKind.SCREEN_OFF, START + 2 * HOUR),
        )
        assertEquals(4, CoverageCompiler.interactiveMinutes(shutdown, START, END))
        assertEquals(0, CoverageCompiler.interactiveMinutes(emptyList(), START, END))
    }

    @Test
    fun `channels with access cover the whole day and the rest note the gap`() {
        val rows = CoverageCompiler.coverageRows(
            DAY,
            CoverageCompiler.Inputs(
                dayMinutes = 1440,
                phoneOnMinutes = 312,
                placesMinutes = 600,
                callsGranted = true,
                smsGranted = false,
                calendarGranted = true,
                usageLogged = true,
            ),
        ).associateBy { it.channel }
        assertEquals(CoverageCompiler.CHANNELS.toSet(), rows.keys)
        assertEquals(312, rows.getValue("phone_on").coveredMinutes)
        assertNull("screen-off time is not a gap", rows.getValue("phone_on").gapNote)
        assertEquals(600, rows.getValue("places").coveredMinutes)
        assertEquals("places log off", rows.getValue("places").gapNote)
        assertEquals(1440, rows.getValue("calls").coveredMinutes)
        assertNull(rows.getValue("calls").gapNote)
        assertEquals(0, rows.getValue("sms").coveredMinutes)
        assertEquals("no SMS permission", rows.getValue("sms").gapNote)
        assertEquals(1440, rows.getValue("calendar").coveredMinutes)
        assertEquals(1440, rows.getValue("chat").coveredMinutes)
        assertEquals(1440, rows.getValue("usage").coveredMinutes)
        rows.values.forEach { assertEquals(DAY, it.day) }
    }

    @Test
    fun `without usage access phone_on and usage are 0`() {
        val rows = CoverageCompiler.coverageRows(
            DAY,
            CoverageCompiler.Inputs(
                dayMinutes = 1440,
                phoneOnMinutes = null,
                placesMinutes = 0,
                callsGranted = false,
                smsGranted = false,
                calendarGranted = false,
                usageLogged = false,
            ),
        ).associate { it.channel to it.coveredMinutes }
        assertEquals(
            mapOf("phone_on" to 0, "places" to 0, "calls" to 0, "sms" to 0, "calendar" to 0, "chat" to 1440, "usage" to 0),
            rows,
        )
    }

    @Test
    fun `minutes never exceed the day`() {
        val rows = CoverageCompiler.coverageRows(
            DAY,
            CoverageCompiler.Inputs(1440, phoneOnMinutes = 2000, placesMinutes = 1500, true, true, true, true),
        )
        rows.forEach { assertTrue(it.channel, it.coveredMinutes in 0..1440) }
    }

    @Test
    fun `compiling writes one row per channel and replaces the day`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val day = LocalDate.parse(DAY)
            val inputs = CoverageCompiler.Inputs(1440, 200, 1440, true, true, true, false)
            val map = CoverageCompiler.write(db.phoneLogDao(), day, inputs)
            assertEquals(1440, map["places"])
            assertEquals(0, map["usage"])
            CoverageCompiler.write(db.phoneLogDao(), day, inputs.copy(usageLogged = true))
            val stored = db.phoneLogDao().coverageForDay(DAY).associateBy { it.channel }
            assertEquals(7, stored.size)
            assertEquals(1440, stored.getValue("usage").coveredMinutes)
            assertEquals(200, stored.getValue("phone_on").coveredMinutes)
        } finally {
            db.close()
        }
    }

    @Test
    fun `an ordinary Baku day has 1440 minutes`() {
        assertEquals(1440, PhoneDays.minutesIn(LocalDate.parse(DAY), ZONE))
    }

    private companion object {
        const val MIN = 60_000L
        const val HOUR = 60 * MIN
        const val DAY = "2026-11-21"
        val ZONE: ZoneId = ZoneId.of("Asia/Baku")
        val START = LocalDate.parse(DAY).atStartOfDay(ZONE).toInstant().toEpochMilli()
        val END = LocalDate.parse(DAY).plusDays(1).atStartOfDay(ZONE).toInstant().toEpochMilli()
    }
}
