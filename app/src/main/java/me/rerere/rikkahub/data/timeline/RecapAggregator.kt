package me.rerere.rikkahub.data.timeline

import java.time.YearMonth
import java.time.ZoneId

/** D-9 program Phase 9 - one month of real activity, counted from the timeline stores. */
data class RecapFacts(
    val chats: Int = 0,
    val memories: Int = 0,
    val artifacts: Int = 0,
    val researchRuns: Int = 0,
    val runsSucceeded: Int = 0,
    val runsFailed: Int = 0,
    val commitmentsDone: Int = 0,
    val jobsFired: Int = 0,
)

/**
 * Sources for the recap: one bounded count per store over [startMs, endMs). Kept as an
 * interface so the aggregation is unit-testable without Room.
 */
interface RecapSources {
    suspend fun chats(startMs: Long, endMs: Long): Int
    suspend fun memories(startMs: Long, endMs: Long): Int
    suspend fun artifacts(startMs: Long, endMs: Long): Int
    suspend fun researchRuns(startMs: Long, endMs: Long): Int

    /** succeeded to failed for terminal agent runs. */
    suspend fun runs(startMs: Long, endMs: Long): Pair<Int, Int>

    suspend fun commitmentsDone(startMs: Long, endMs: Long): Int
    suspend fun jobsFired(startMs: Long, endMs: Long): Int
}

/** Month arithmetic for the sheet's prev/next arrows. */
fun shiftMonth(yearMonth: YearMonth, delta: Long): YearMonth = yearMonth.plusMonths(delta)

/** Local-time month bounds as epoch millis: [start, end) - DST-safe via java.time. */
fun monthBounds(yearMonth: YearMonth, zone: ZoneId = ZoneId.systemDefault()): Pair<Long, Long> {
    val start = yearMonth.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val end = yearMonth.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
    return start to end
}

/** True when the month has no recorded activity - drives the sheet's empty state. */
fun RecapFacts.isEmpty(): Boolean =
    chats == 0 && memories == 0 && artifacts == 0 &&
        researchRuns == 0 && runsSucceeded == 0 && runsFailed == 0 &&
        commitmentsDone == 0 && jobsFired == 0

/** One pass over the sources for [yearMonth]; failures bubble to the caller (VM defaults). */
suspend fun collectRecap(
    sources: RecapSources,
    yearMonth: YearMonth,
    zone: ZoneId = ZoneId.systemDefault(),
): RecapFacts {
    val (start, end) = monthBounds(yearMonth, zone)
    val (ok, failed) = sources.runs(start, end)
    return RecapFacts(
        chats = sources.chats(start, end),
        memories = sources.memories(start, end),
        artifacts = sources.artifacts(start, end),
        researchRuns = sources.researchRuns(start, end),
        runsSucceeded = ok,
        runsFailed = failed,
        commitmentsDone = sources.commitmentsDone(start, end),
        jobsFired = sources.jobsFired(start, end),
    )
}
