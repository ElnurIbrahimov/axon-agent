package me.rerere.rikkahub.data.ai.memory.surprise

import kotlin.math.abs
import me.rerere.rikkahub.data.db.dao.ForecastDao
import me.rerere.rikkahub.data.db.entity.ForecastEntity

/**
 * The Today "Last night" card: the day the night just scored, up to three plain lines of what Axon
 * got wrong (what it expected, then what happened), how many it could not watch, how many it scored.
 */
data class LastNightCard(val day: String, val misses: List<String>, val abstained: Int, val scored: Int)

/**
 * Plan section 2 / 4 - what the last scoring found, shown only once a forecast is scored: the
 * forecasts themselves are never shown beforehand.
 */
class LastNight(private val forecastDao: ForecastDao) {
    companion object {
        const val MAX_LINES = 3

        /** A scoring older than this is no longer "last night". */
        const val FRESH_MS = 36L * 60 * 60 * 1000

        /** The card for the latest day scored within [FRESH_MS] of [nowMs]; null when none was. */
        fun of(forecasts: List<ForecastEntity>, nowMs: Long): LastNightCard? {
            val closed = forecasts.filter { row ->
                row.status in CLOSED && (row.scoredAt ?: Long.MIN_VALUE) in (nowMs - FRESH_MS)..nowMs
            }
            val day = closed.maxOfOrNull { it.targetDay } ?: return null
            val ofDay = closed.filter { it.targetDay == day }
            val misses = ofDay.filter { it.status == ForecastStatus.MISS }
                .sortedWith(compareByDescending<ForecastEntity> { abs(it.probability - (it.outcome ?: 0.0)) }.thenBy { it.id })
                .take(MAX_LINES)
                .map { line(it) }
            return LastNightCard(
                day = day,
                misses = misses,
                abstained = ofDay.count { it.status == ForecastStatus.ABSTAINED },
                scored = ofDay.count { it.status == ForecastStatus.HIT || it.status == ForecastStatus.MISS },
            )
        }

        /** "What it expected - what happened". */
        internal fun line(row: ForecastEntity): String {
            val expected = row.statement.trim().trimEnd('.')
            val happened = row.evidenceNote?.trim()?.takeIf { it.isNotEmpty() } ?: return "$expected."
            return "$expected - $happened."
        }

        private val CLOSED = setOf(ForecastStatus.HIT, ForecastStatus.MISS, ForecastStatus.ABSTAINED)
    }

    suspend fun summary(nowMs: Long): LastNightCard? = of(forecastDao.all(), nowMs)
}
