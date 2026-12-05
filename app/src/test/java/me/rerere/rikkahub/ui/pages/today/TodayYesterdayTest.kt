package me.rerere.rikkahub.ui.pages.today

import me.rerere.rikkahub.data.ai.memory.DayEpisode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

/** M7c - Today opens with yesterday's page and what it left open, minus what was handled. */
class TodayYesterdayTest {

    private val today = LocalDate.of(2026, 11, 20)

    @Test
    fun `yesterday's page shows with the loops not handled yet`() {
        val pages = listOf(
            DayEpisode(date = "2026-11-18", summary = "older"),
            DayEpisode(date = "2026-11-19", summary = "Planned the Q4 report.", openLoops = listOf("Reply to Ilqar", "Book the dentist")),
        )
        val card = yesterdayCard(pages, today, handled = setOf("2026-11-19|Reply to Ilqar"))!!
        assertEquals("Planned the Q4 report.", card.summary)
        assertEquals(listOf("Book the dentist"), card.openLoops)
    }

    @Test
    fun `no page for yesterday, or nothing left on it, shows no card`() {
        assertNull(yesterdayCard(listOf(DayEpisode(date = "2026-11-18", summary = "old")), today, emptySet()))
        assertNull(yesterdayCard(listOf(DayEpisode(date = "2026-11-19", summary = " ", openLoops = listOf("x"))), today, setOf("2026-11-19|x")))
    }
}
