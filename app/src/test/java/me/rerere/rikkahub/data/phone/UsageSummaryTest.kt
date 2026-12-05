package me.rerere.rikkahub.data.phone

import android.app.Application
import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.phone.UsageKind.BACKGROUND
import me.rerere.rikkahub.data.phone.UsageKind.FOREGROUND
import me.rerere.rikkahub.data.phone.UsageKind.SHUTDOWN
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** app_usage_day: per app per day, foreground time, launches, first and last use. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UsageSummaryTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() = db.close()

    private fun ev(pkg: String, kind: UsageKind, at: Long, cls: String = "$pkg.Main") = UsageEventLite(pkg, kind, at, cls)

    @Test
    fun `foreground and background pair into time and launches`() {
        val rows = UsageSummary.usageFromEvents(
            listOf(
                ev(TG, FOREGROUND, START + 10 * MIN),
                ev(TG, BACKGROUND, START + 25 * MIN),
                ev(CHROME, FOREGROUND, START + 25 * MIN),
                ev(CHROME, BACKGROUND, START + 30 * MIN),
                ev(TG, FOREGROUND, START + 60 * MIN),
                ev(TG, BACKGROUND, START + 65 * MIN),
            ),
            START,
            END,
            DAY,
        )
        assertEquals(listOf(TG, CHROME), rows.map { it.packageName })
        val tg = rows.first()
        assertEquals(20 * MIN, tg.foregroundMs)
        assertEquals(2, tg.launches)
        assertEquals(START + 10 * MIN, tg.firstAt)
        assertEquals(START + 65 * MIN, tg.lastAt)
        assertEquals(DAY, tg.day)
        assertEquals(5 * MIN, rows[1].foregroundMs)
        assertEquals(1, rows[1].launches)
    }

    @Test
    fun `a screen change inside the app is not a new launch`() {
        val rows = UsageSummary.usageFromEvents(
            listOf(
                ev(TG, FOREGROUND, START + MIN, "tg.Chats"),
                ev(TG, BACKGROUND, START + 3 * MIN, "tg.Chats"),
                ev(TG, FOREGROUND, START + 3 * MIN + 300, "tg.Chat"),
                // Two activities resumed at once (multi-window): still one stretch.
                ev(TG, FOREGROUND, START + 4 * MIN, "tg.Media"),
                ev(TG, BACKGROUND, START + 5 * MIN, "tg.Chat"),
                ev(TG, BACKGROUND, START + 6 * MIN, "tg.Media"),
            ),
            START,
            END,
            DAY,
        )
        val tg = rows.single()
        assertEquals(1, tg.launches)
        assertEquals(5 * MIN - 300, tg.foregroundMs)
    }

    @Test
    fun `stretches are clamped to the day`() {
        val rows = UsageSummary.usageFromEvents(
            listOf(
                // Opened before midnight, closed after: only today's share counts, and no launch today.
                ev(TG, FOREGROUND, START - 20 * MIN),
                ev(TG, BACKGROUND, START + 15 * MIN),
                // First event is a background one: it was already open at the window start.
                ev(CHROME, BACKGROUND, START + 7 * MIN),
                // Still open at the end of the day.
                ev(MAPS, FOREGROUND, END - 12 * MIN),
                // Yesterday only: no row.
                ev(OLD, FOREGROUND, START - 50 * MIN),
                ev(OLD, BACKGROUND, START - 40 * MIN),
            ),
            START,
            END,
            DAY,
        )
        val byPkg = rows.associateBy { it.packageName }
        assertEquals(15 * MIN, byPkg.getValue(TG).foregroundMs)
        assertEquals(0, byPkg.getValue(TG).launches)
        assertEquals(START, byPkg.getValue(TG).firstAt)
        assertEquals(7 * MIN, byPkg.getValue(CHROME).foregroundMs)
        assertEquals(12 * MIN, byPkg.getValue(MAPS).foregroundMs)
        assertEquals(1, byPkg.getValue(MAPS).launches)
        assertEquals(END, byPkg.getValue(MAPS).lastAt)
        assertFalse(OLD in byPkg)
    }

    @Test
    fun `a shutdown closes every open app`() {
        val rows = UsageSummary.usageFromEvents(
            listOf(
                ev(TG, FOREGROUND, START + 60 * MIN),
                UsageEventLite("android", SHUTDOWN, START + 70 * MIN),
                ev(CHROME, FOREGROUND, START + 120 * MIN),
                ev(CHROME, BACKGROUND, START + 121 * MIN),
            ),
            START,
            END,
            DAY,
        )
        assertEquals(10 * MIN, rows.single { it.packageName == TG }.foregroundMs)
    }

    @Test
    fun `summary writes one row per app`() = runBlocking {
        val day = LocalDate.of(2026, 11, 21)
        var readFrom = 0L
        val n = UsageSummary.summarizeWith(db.phoneLogDao(), day, ZONE, nowMs = END + HOUR, hasAccess = true) { from, _ ->
            readFrom = from
            listOf(ev(TG, FOREGROUND, START + MIN), ev(TG, BACKGROUND, START + 4 * MIN), ev(CHROME, FOREGROUND, START + 5 * MIN), ev(CHROME, BACKGROUND, START + 6 * MIN))
        }
        assertEquals(2, n)
        assertEquals("reads a little before midnight to pair an app open across it", START - UsageSummary.LOOKBACK_MS, readFrom)
        val stored = db.phoneLogDao().usageForDay(DAY)
        assertEquals(listOf(TG, CHROME), stored.map { it.packageName })
        assertEquals(3 * MIN, stored.first().foregroundMs)
        // Summarising again replaces the rows instead of adding to them.
        UsageSummary.summarizeWith(db.phoneLogDao(), day, ZONE, nowMs = END + HOUR, hasAccess = true) { _, _ ->
            listOf(ev(TG, FOREGROUND, START + MIN), ev(TG, BACKGROUND, START + 4 * MIN))
        }
        assertEquals(3 * MIN, db.phoneLogDao().getUsage(DAY, TG)!!.foregroundMs)
    }

    @Test
    fun `without usage access nothing is read or written`() = runBlocking {
        var read = false
        val n = UsageSummary.summarizeWith(db.phoneLogDao(), LocalDate.of(2026, 11, 21), ZONE, nowMs = END + HOUR, hasAccess = false) { _, _ ->
            read = true
            listOf(ev(TG, FOREGROUND, START + MIN))
        }
        assertEquals(0, n)
        assertFalse(read)
        assertTrue(db.phoneLogDao().usageForDay(DAY).isEmpty())
    }

    @Test
    fun `a refused read writes nothing`() = runBlocking {
        val n = UsageSummary.summarizeWith(db.phoneLogDao(), LocalDate.of(2026, 11, 21), ZONE, nowMs = END + HOUR, hasAccess = true) { _, _ -> null }
        assertEquals(0, n)
        assertNull(db.phoneLogDao().getUsage(DAY, TG))
    }

    @Test
    fun `today is read only up to now`() = runBlocking {
        var readTo = 0L
        UsageSummary.summarizeWith(db.phoneLogDao(), LocalDate.of(2026, 11, 21), ZONE, nowMs = START + 2 * HOUR, hasAccess = true) { _, to ->
            readTo = to
            listOf(ev(MAPS, FOREGROUND, START + HOUR))
        }
        assertEquals(START + 2 * HOUR, readTo)
        assertEquals(HOUR, db.phoneLogDao().getUsage(DAY, MAPS)!!.foregroundMs)
    }

    private companion object {
        const val MIN = 60_000L
        const val HOUR = 60 * MIN
        const val DAY = "2026-11-21"
        const val TG = "org.telegram.messenger"
        const val CHROME = "com.android.chrome"
        const val MAPS = "com.google.android.apps.maps"
        const val OLD = "com.example.old"
        val ZONE: ZoneId = ZoneId.of("Asia/Baku")
        val START = LocalDate.of(2026, 11, 21).atStartOfDay(ZONE).toInstant().toEpochMilli()
        val END = LocalDate.of(2026, 11, 22).atStartOfDay(ZONE).toInstant().toEpochMilli()
    }
}
