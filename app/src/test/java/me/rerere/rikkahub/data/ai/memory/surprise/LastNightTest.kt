package me.rerere.rikkahub.data.ai.memory.surprise

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ForecastEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Plan 2.3 - the "Last night" card: the day the night just scored, at most three plain lines of
 * what Axon got wrong (the biggest surprises first), and never a forecast that is not scored yet.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class LastNightTest {

    private val now = 1_800_000_000_000L
    private val hourMs = 60L * 60 * 1000

    private fun row(
        id: String,
        status: String,
        p: Double = 0.8,
        o: Double? = null,
        day: String = "2026-11-21",
        scoredHoursAgo: Long? = 1,
        statement: String = "He writes about $id.",
        note: String? = "no chat about \"$id\"",
    ) = ForecastEntity(
        id = id,
        madeAt = 0L,
        targetDay = day,
        area = ForecastAreas.WORK,
        type = "chat_topic",
        paramsJson = "{}",
        statement = statement,
        probability = p,
        status = status,
        outcome = o,
        scoredAt = scoredHoursAgo?.let { now - it * hourMs },
        evidenceNote = note,
    )

    @Test
    fun `up to three misses, biggest surprise first, with what happened`() {
        val card = LastNight.of(
            listOf(
                row("a", ForecastStatus.MISS, p = 0.6, o = 0.0),
                row("b", ForecastStatus.MISS, p = 0.9, o = 0.0),
                row("c", ForecastStatus.MISS, p = 0.2, o = 1.0),
                row("d", ForecastStatus.MISS, p = 0.7, o = 0.0),
                row("e", ForecastStatus.HIT, p = 0.8, o = 1.0),
                row("f", ForecastStatus.ABSTAINED, note = "I wasn't watching: no SMS permission"),
                // Not scored yet: never shown.
                row("g", ForecastStatus.OPEN, scoredHoursAgo = null),
            ),
            now,
        )!!
        assertEquals("2026-11-21", card.day)
        assertEquals(
            listOf(
                "He writes about b - no chat about \"b\".",
                "He writes about c - no chat about \"c\".",
                "He writes about d - no chat about \"d\".",
            ),
            card.misses,
        )
        assertEquals(1, card.abstained)
        assertEquals(5, card.scored)
    }

    @Test
    fun `only the latest day scored lately, and nothing before any scoring`() {
        assertNull(LastNight.of(listOf(row("open", ForecastStatus.OPEN, scoredHoursAgo = null)), now))
        // Scored two days ago: no longer last night.
        assertNull(LastNight.of(listOf(row("old", ForecastStatus.MISS, o = 0.0, scoredHoursAgo = 50)), now))

        val card = LastNight.of(
            listOf(
                row("older", ForecastStatus.MISS, o = 0.0, day = "2026-11-20", scoredHoursAgo = 3),
                row("hit", ForecastStatus.HIT, o = 1.0, day = "2026-11-21"),
            ),
            now,
        )!!
        // A night that got everything right still has a card; it just lists no misses.
        assertEquals("2026-11-21", card.day)
        assertEquals(emptyList<String>(), card.misses)
        assertEquals(1, card.scored)
    }

    @Test
    fun `a miss without a note keeps its statement`() {
        assertEquals("He runs.", LastNight.line(row("x", ForecastStatus.MISS, statement = "He runs.", note = null)))
        assertEquals("He runs - not at Gym.", LastNight.line(row("x", ForecastStatus.MISS, statement = "He runs", note = "not at Gym")))
    }

    @Test
    fun `summary reads the forecast table`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            db.forecastDao().upsert(row("m", ForecastStatus.MISS, p = 0.9, o = 0.0))
            db.forecastDao().upsert(row("h", ForecastStatus.HIT, o = 1.0))
            val card = LastNight(db.forecastDao()).summary(now)!!
            assertEquals(listOf("He writes about m - no chat about \"m\"."), card.misses)
            assertEquals(2, card.scored)
            assertEquals(0, card.abstained)
        } finally {
            db.close()
        }
    }
}
