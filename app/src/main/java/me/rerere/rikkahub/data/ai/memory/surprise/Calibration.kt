package me.rerere.rikkahub.data.ai.memory.surprise

import kotlin.math.roundToInt
import me.rerere.rikkahub.data.db.entity.ForecastEntity

/** One reliability bin: forecasts with p in [lo, hi) (the last bin includes 1.0), what they said and what happened. */
data class ReliabilityBin(val lo: Double, val hi: Double, val meanP: Double, val observed: Double, val n: Int)

/**
 * How well one area's forecasts did over the window. [scorePct], [skill] and [gap] stay null until
 * [n] reaches [Calibration.MIN_N] ("still learning"); [skill] also when the habit baseline was
 * never wrong (nothing to beat).
 */
data class AreaCalibration(
    val area: String,
    val n: Int,
    /** 100 × (1 - Brier / 0.25), clamped to 0..100: 0 is a coin flip, 100 is perfect. */
    val scorePct: Int?,
    /** 1 - Brier / Brier of the 14-day habit baseline: above 0 beats "he does what he usually does". */
    val skill: Double?,
    /** Mean p - mean outcome: above 0 is overconfident that things happen. */
    val gap: Double?,
    /** Non-empty bins of the five, lowest first. */
    val bins: List<ReliabilityBin>,
)

/** Plan section 2 - calibration per area over the last 30 days of scored forecasts (hits and misses). */
object Calibration {
    const val MIN_N = 10
    const val BIN_COUNT = 5

    /** The Brier score of always saying 0.5. */
    const val COIN_FLIP_BRIER = 0.25

    private const val DAY_MS = 24L * 60 * 60 * 1000

    /**
     * One entry per area that has scored forecasts in the last [windowDays] days (abstained, open
     * and invalid ones never count), in [ForecastAreas.ALL] order.
     */
    fun compute(forecasts: List<ForecastEntity>, nowMs: Long, windowDays: Int = 30): List<AreaCalibration> {
        val since = nowMs - windowDays * DAY_MS
        val scored = forecasts.filter { row ->
            (row.status == ForecastStatus.HIT || row.status == ForecastStatus.MISS) &&
                row.outcome != null && (row.scoredAt ?: Long.MIN_VALUE) in since..nowMs
        }
        val byArea = scored.groupBy { it.area }
        val order = ForecastAreas.ALL + (byArea.keys - ForecastAreas.ALL.toSet()).sorted()
        return order.mapNotNull { area -> byArea[area]?.let { of(area, it) } }
    }

    private fun of(area: String, rows: List<ForecastEntity>): AreaCalibration {
        val n = rows.size
        val brier = rows.map { brierOf(it.probability, outcomeOf(it)) }.average()
        val learned = n >= MIN_N
        val baselineBrier = rows.map { brierOf(it.baseline ?: Forecasts.UNKNOWN_BASELINE, outcomeOf(it)) }.average()
        return AreaCalibration(
            area = area,
            n = n,
            scorePct = if (learned) (100 * (1 - brier / COIN_FLIP_BRIER).coerceIn(0.0, 1.0)).roundToInt() else null,
            skill = if (learned && baselineBrier > 0.0) 1 - brier / baselineBrier else null,
            gap = if (learned) rows.map { it.probability }.average() - rows.map { outcomeOf(it) }.average() else null,
            bins = bins(rows),
        )
    }

    private fun bins(rows: List<ForecastEntity>): List<ReliabilityBin> = (0 until BIN_COUNT).mapNotNull { index ->
        val lo = index.toDouble() / BIN_COUNT
        val hi = (index + 1).toDouble() / BIN_COUNT
        val inBin = rows.filter { it.probability >= lo && (it.probability < hi || index == BIN_COUNT - 1) }
        if (inBin.isEmpty()) {
            null
        } else {
            ReliabilityBin(
                lo = lo,
                hi = hi,
                meanP = inBin.map { it.probability }.average(),
                observed = inBin.map { outcomeOf(it) }.average(),
                n = inBin.size,
            )
        }
    }

    private fun outcomeOf(row: ForecastEntity): Double = row.outcome ?: 0.0

    private fun brierOf(p: Double, o: Double): Double = (p - o) * (p - o)
}
