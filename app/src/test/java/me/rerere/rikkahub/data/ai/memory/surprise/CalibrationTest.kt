package me.rerere.rikkahub.data.ai.memory.surprise

import me.rerere.rikkahub.data.db.entity.ForecastEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Plan 2.3 - calibration per area over 30 days: score = 100 × (1 - Brier / 0.25), skill against the
 * habit baseline, gap = mean p - mean outcome, five reliability bins; shown only once n >= 10.
 */
class CalibrationTest {

    private val now = 1_800_000_000_000L
    private val dayMs = 24L * 60 * 60 * 1000
    private var next = 0

    private fun row(
        area: String,
        p: Double,
        o: Double?,
        baseline: Double? = 0.5,
        status: String = if (o == null) ForecastStatus.ABSTAINED else if (kotlin.math.abs(p - o) >= 0.5) ForecastStatus.MISS else ForecastStatus.HIT,
        scoredDaysAgo: Int = 1,
    ) = ForecastEntity(
        id = "f${next++}",
        madeAt = 0L,
        targetDay = "2026-11-01",
        area = area,
        type = "chat_topic",
        paramsJson = "{}",
        statement = "s",
        probability = p,
        baseline = baseline,
        status = status,
        outcome = o,
        brier = o?.let { (p - it) * (p - it) },
        scoredAt = now - scoredDaysAgo * dayMs,
    )

    @Test
    fun `brier score, skill against the baseline and gap`() {
        // 8 of 10 at p 0.8 came true: Brier (8 × 0.04 + 2 × 0.64) / 10 = 0.16.
        val rows = List(8) { row(ForecastAreas.WORK, 0.8, 1.0, baseline = 0.7) } +
            List(2) { row(ForecastAreas.WORK, 0.8, 0.0, baseline = 0.7) }
        val work = Calibration.compute(rows, now).single()
        assertEquals(ForecastAreas.WORK, work.area)
        assertEquals(10, work.n)
        // 100 × (1 - 0.16 / 0.25) = 36.
        assertEquals(36, work.scorePct)
        // The habit baseline 0.7: Brier (8 × 0.09 + 2 × 0.49) / 10 = 0.17, so skill = 1 - 0.16 / 0.17.
        assertEquals(1 - 0.16 / 0.17, work.skill!!, 1e-9)
        assertEquals(0.0, work.gap!!, 1e-9)
    }

    @Test
    fun `five reliability bins hold what was said and what happened`() {
        val rows = listOf(
            row(ForecastAreas.ROUTINE, 0.3, 1.0), row(ForecastAreas.ROUTINE, 0.3, 0.0), row(ForecastAreas.ROUTINE, 0.3, 0.0),
            row(ForecastAreas.ROUTINE, 0.3, 0.0), row(ForecastAreas.ROUTINE, 0.3, 0.0),
            row(ForecastAreas.ROUTINE, 0.9, 1.0), row(ForecastAreas.ROUTINE, 0.9, 1.0), row(ForecastAreas.ROUTINE, 0.9, 1.0),
            row(ForecastAreas.ROUTINE, 0.9, 1.0), row(ForecastAreas.ROUTINE, 0.9, 0.0),
            // p 0.6 sits in the 0.6-0.8 bin; 0.95 in the last one.
            row(ForecastAreas.ROUTINE, 0.6, 1.0), row(ForecastAreas.ROUTINE, 0.95, 1.0),
        )
        val bins = Calibration.compute(rows, now).single().bins
        assertEquals(listOf(0.2, 0.6, 0.8), bins.map { it.lo })
        assertEquals(listOf(0.4, 0.8, 1.0), bins.map { it.hi })
        assertEquals(listOf(5, 1, 6), bins.map { it.n })
        assertEquals(0.3, bins[0].meanP, 1e-9)
        assertEquals(0.2, bins[0].observed, 1e-9)
        assertEquals((0.9 * 5 + 0.95) / 6, bins[2].meanP, 1e-9)
        assertEquals(5.0 / 6, bins[2].observed, 1e-9)
        // Gap: mean p minus mean outcome over all twelve.
        val meanP = (0.3 * 5 + 0.9 * 5 + 0.6 + 0.95) / 12
        val meanO = (1 + 4 + 1 + 1) / 12.0
        assertEquals(meanP - meanO, Calibration.compute(rows, now).single().gap!!, 1e-9)
    }

    @Test
    fun `nothing is scored before ten forecasts, and only scored ones in 30 days count`() {
        val nine = List(9) { row(ForecastAreas.PEOPLE, 0.7, 1.0) } + listOf(
            row(ForecastAreas.PEOPLE, 0.7, null),
            row(ForecastAreas.PEOPLE, 0.7, 1.0, scoredDaysAgo = 40),
            row(ForecastAreas.PEOPLE, 0.7, null, status = ForecastStatus.OPEN),
            row(ForecastAreas.PEOPLE, 0.7, null, status = ForecastStatus.INVALID),
        )
        val people = Calibration.compute(nine, now).single()
        assertEquals(9, people.n)
        assertNull(people.scorePct)
        assertNull(people.skill)
        assertNull(people.gap)
        assertEquals(1, people.bins.size)

        val ten = nine + row(ForecastAreas.PEOPLE, 0.7, 0.0)
        val learned = Calibration.compute(ten, now).single()
        assertEquals(10, learned.n)
        // Brier (9 × 0.09 + 0.49) / 10 = 0.13 -> 100 × (1 - 0.52) = 48.
        assertEquals(48, learned.scorePct)
    }

    @Test
    fun `areas come in their fixed order and a perfect baseline leaves no skill`() {
        val rows = List(10) { row(ForecastAreas.AXON, 0.6, 1.0, baseline = 1.0) } +
            List(10) { row(ForecastAreas.WORK, 0.6, 1.0) }
        val areas = Calibration.compute(rows, now)
        assertEquals(listOf(ForecastAreas.WORK, ForecastAreas.AXON), areas.map { it.area })
        assertNull(areas[1].skill)
        // Always right at p 0.6: Brier 0.16, score 36; never a coin flip below zero.
        assertEquals(36, areas[0].scorePct)
        val wrong = Calibration.compute(List(10) { row(ForecastAreas.WORK, 0.95, 0.0) }, now).single()
        assertEquals(0, wrong.scorePct)
    }
}
