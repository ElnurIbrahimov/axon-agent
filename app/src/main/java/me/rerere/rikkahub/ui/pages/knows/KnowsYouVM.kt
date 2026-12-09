package me.rerere.rikkahub.ui.pages.knows

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.time.temporal.TemporalAdjusters
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.ai.memory.isArchivedMemory
import me.rerere.rikkahub.data.ai.memory.belief.BeliefLedger
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.OwnerAnswer
import me.rerere.rikkahub.data.ai.memory.belief.OwnerVerdict
import me.rerere.rikkahub.data.ai.memory.selfmodel.FailureModes
import me.rerere.rikkahub.data.ai.memory.selfmodel.Lesson
import me.rerere.rikkahub.data.ai.memory.selfmodel.SelfModelBuilder
import me.rerere.rikkahub.data.ai.memory.surprise.AreaCalibration
import me.rerere.rikkahub.data.ai.memory.surprise.Calibration
import me.rerere.rikkahub.data.ai.memory.surprise.ForecastStatus
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.db.dao.ForecastDao
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.dao.MessageRedoDay
import me.rerere.rikkahub.data.db.dao.PhoneLogDao
import me.rerere.rikkahub.data.db.dao.getRedoCountsPerDay
import me.rerere.rikkahub.data.db.entity.ForecastEntity
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.db.entity.ObservationCoverageEntity
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository

private const val TAG = "KnowsYouVM"

/** Below this many scored guesses an area is still learning: no verdict against habit yet. */
internal const val LEARNING_BELOW = 10

/** Newest misses shown. */
internal const val MAX_MISSES = 10

/** Weeks of the redo rate. */
internal const val REDO_WEEKS = 8

/** Full days looked back for "I wasn't watching". */
internal const val GAP_DAYS = 7

/** A channel with a gap note that saw less than this much of a day was not watching (60%, the re-test floor). */
internal const val MIN_COVERED_MINUTES = 864

/** The forecast areas in page order. */
internal val AREA_ORDER = listOf("work", "people", "commitments", "routine", "places", "axon")

/** The log channels in page order. */
internal val CHANNEL_ORDER = listOf("phone_on", "places", "calls", "sms", "calendar", "chat", "usage")

/** How an area's guesses compare with "same as usual". */
enum class HabitVerdict { BETTER, WORSE }

/** One area's score card. [learning] areas have too few scored guesses for a verdict. */
data class AreaRow(
    val area: String,
    val scorePct: Int?,
    val n: Int,
    val learning: Boolean,
    val verdict: HabitVerdict?,
)

/** "When I said [loPct]-[hiPct]% sure, I was right [rightPct]% of the time ([n])." */
data class ReliabilityRow(val loPct: Int, val hiPct: Int, val rightPct: Int, val n: Int)

/** A scored guess that turned out wrong (never an open one). */
data class MissRow(val id: String, val statement: String, val note: String?, val day: String)

/** A log channel and the days of the last week it did not see. */
data class GapRow(val channel: String, val days: Int)

/** One week (from Monday) of replies and how many he regenerated or edited. */
data class RedoWeek(val weekStart: LocalDate, val replies: Int, val redone: Int) {
    val ratePct: Int? get() = if (replies <= 0) null else (redone * 100.0 / replies).roundToInt()
}

/** A habit Axon noticed from what he did, with how often it held ([k] of [n]). */
data class HabitRow(val memoryId: Int, val text: String, val k: Int?, val n: Int?)

data class KnowsYouState(
    val loading: Boolean = true,
    val areas: List<AreaRow> = emptyList(),
    val reliability: List<ReliabilityRow> = emptyList(),
    val misses: List<MissRow> = emptyList(),
    /** Null when no day of the last week has a coverage record yet. */
    val gaps: List<GapRow>? = null,
    val redo: List<RedoWeek> = emptyList(),
    val habits: List<HabitRow> = emptyList(),
    /** His self-model switch. Off: the self-model and the lessons are not read, and a hint shows instead. */
    val selfModelOn: Boolean = false,
    /** What Axon applies to every reply (the shared pool's self-model); null before its first night. */
    val selfModelText: String? = null,
    /** "Mistakes I try not to repeat". */
    val lessons: List<Lesson> = emptyList(),
)

/** Memory plan 4.4 - what the page shows of the self-model and the lessons ([AppKnowsYouSelfModel] in the app). */
interface KnowsYouSelfModel {
    /** His self-model switch (memorySelfModel). */
    suspend fun enabled(): Boolean

    /** The self-model text every reply carries, or null when none is built yet. */
    suspend fun preview(): String?

    suspend fun lessons(): List<Lesson>

    /** Forgets a lesson for good (its cluster is never offered again). */
    suspend fun deleteLesson(id: String)

    /** Rebuilds the self-model of every scope now (no model call; unchanged inputs write nothing). */
    suspend fun rebuild()
}

/** The app's self-model for the page: the setting, the shared pool's self-model and the failure modes. */
class AppKnowsYouSelfModel(
    private val settingsStore: SettingsStore,
    private val builder: SelfModelBuilder,
    private val failureModes: FailureModes,
) : KnowsYouSelfModel {
    override suspend fun enabled(): Boolean = settingsStore.settingsFlowRaw.first().memorySelfModel

    override suspend fun preview(): String? = builder.current(MemoryRepository.GLOBAL_MEMORY_ID)

    override suspend fun lessons(): List<Lesson> = failureModes.current()

    override suspend fun deleteLesson(id: String) {
        failureModes.delete(id)
    }

    override suspend fun rebuild() {
        val scopes = SelfModelBuilder.scopesFor(settingsStore.settingsFlowRaw.first().assistants)
        Log.i(TAG, "self-model rebuilt from the page: ${builder.rebuildAll(scopes, System.currentTimeMillis())} of ${scopes.size} scopes")
    }
}

/**
 * Memory plan Batch 2 - "How well Axon knows you": scores of the hidden day forecasts per area,
 * how sure vs how right, what it got wrong, when it was not watching, how often he redoes a
 * reply, and the habits it noticed. Open forecasts never reach this page. Batch 4 adds what Axon
 * applies to every reply (the self-model) and the mistakes it tries not to repeat, each lesson
 * deletable; both only while his self-model switch is on.
 */
class KnowsYouVM(
    private val forecastDao: ForecastDao,
    private val phoneLogDao: PhoneLogDao,
    private val messageNodeDao: MessageNodeDAO,
    private val beliefDao: BeliefDao,
    private val memories: MemoryRepository,
    private val selfModel: KnowsYouSelfModel,
    /** Where loads and changes run: the IO pool in the app, the test's own threads in its tests. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    private val _state = MutableStateFlow(KnowsYouState())
    val state: StateFlow<KnowsYouState> = _state.asStateFlow()

    private val _noted = MutableStateFlow<Set<Int>>(emptySet())

    /** Habits he answered on this visit: their row says "Noted". */
    val noted: StateFlow<Set<Int>> = _noted.asStateFlow()

    init {
        load()
    }

    fun load() {
        viewModelScope.launch(io) {
            val now = System.currentTimeMillis()
            val today = LocalDate.now()
            val forecasts = section("forecasts") { withoutOpen(forecastDao.all()) }.orEmpty()
            val calibrations = section("calibration") { Calibration.compute(forecasts, now) }.orEmpty()
            val days = gapDays(today)
            val coverage = section("coverage") { days.flatMap { phoneLogDao.coverageForDay(it) } }.orEmpty()
            val redoDays = section("redo rate") { messageNodeDao.getRedoCountsPerDay(redoSince(today)) }.orEmpty()
            val habits = section("habits") { loadHabits() }.orEmpty()
            val selfModelOn = section("self-model switch") { selfModel.enabled() } ?: false
            val selfModelText = if (selfModelOn) section("self-model") { selfModel.preview() } else null
            val lessons = if (selfModelOn) section("lessons") { selfModel.lessons() }.orEmpty() else emptyList()
            _state.value = KnowsYouState(
                loading = false,
                areas = areaRows(calibrations),
                reliability = reliabilityRows(calibrations),
                misses = missRows(forecasts),
                gaps = coverageGaps(coverage, days),
                redo = weeklyRedo(redoDays, today),
                habits = habits,
                selfModelOn = selfModelOn,
                selfModelText = selfModelText?.takeIf { it.isNotBlank() },
                lessons = lessons,
            )
        }
    }

    /**
     * "Delete" on a lesson: it leaves the list at once and is forgotten for good; the self-model is
     * rebuilt now (every reply carries the lessons, and the night is hours away), then the preview
     * and the list reload.
     */
    fun deleteLesson(lesson: Lesson) {
        _state.update { state -> state.copy(lessons = state.lessons.filterNot { it.id == lesson.id }) }
        viewModelScope.launch(io) {
            val deleted = section("lesson delete (${lesson.id})") { selfModel.deleteLesson(lesson.id) } != null
            if (deleted) section("self-model rebuild") { selfModel.rebuild() }
            // "" = no self-model yet; null = the read failed, and the shown text stays.
            val text = section("self-model") { selfModel.preview().orEmpty() }
            val lessons = section("lessons") { selfModel.lessons() }
            _state.update { state ->
                state.copy(
                    selfModelText = if (text == null) state.selfModelText else text.takeIf { it.isNotBlank() },
                    lessons = lessons ?: state.lessons,
                )
            }
        }
    }

    // An answer re-saves the whole belief row from a read made before it (the recomputed
    // confidence), so a "Don't use" landing between that read and that write was lost: the row
    // went back to not quiet. The page's belief writes run one at a time.
    private val beliefWrites = Mutex()

    /** "True" / "Not true" on a habit: his word, as evidence. */
    fun answerHabit(row: HabitRow, answer: OwnerAnswer) {
        _noted.update { it + row.memoryId }
        viewModelScope.launch(io) {
            beliefWrites.withLock {
                section("habit answer (#${row.memoryId})") {
                    OwnerVerdict.record(ledger(), row.memoryId, answer, System.currentTimeMillis())
                }
            }
        }
    }

    /**
     * "Don't use": the habit goes quiet (never brought up) and leaves the list; the self-model is
     * rebuilt now, as for a lesson delete (every reply carries it, and the night is hours away),
     * then the preview reloads.
     */
    fun dontUseHabit(row: HabitRow) {
        _state.update { state -> state.copy(habits = state.habits.filterNot { it.memoryId == row.memoryId }) }
        viewModelScope.launch(io) {
            val quiet = beliefWrites.withLock {
                section("habit quiet (#${row.memoryId})") { ledger().setQuiet(row.memoryId, true) }
            } != null
            if (quiet) section("self-model rebuild") { selfModel.rebuild() }
            // "" = no self-model yet; null = the read failed, and the shown text stays.
            val text = section("self-model") { selfModel.preview().orEmpty() }
            _state.update { state ->
                state.copy(selfModelText = if (text == null) state.selfModelText else text.takeIf { it.isNotBlank() })
            }
        }
    }

    private fun ledger(): BeliefLedger = memories.beliefs ?: BeliefLedger(beliefDao)

    private suspend fun loadHabits(): List<HabitRow> {
        val beliefs = beliefDao.allBeliefs().filter(::isHabitBelief)
        if (beliefs.isEmpty()) return emptyList()
        return habitRows(beliefs, memories.getByIds(beliefs.map { it.memoryId }))
    }

    private suspend fun <T> section(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "knows you: $what failed", e)
        null
    }
}

/** Every forecast but the open ones: an open forecast is never shown, nor counted. */
internal fun withoutOpen(forecasts: List<ForecastEntity>): List<ForecastEntity> =
    forecasts.filter { it.status != ForecastStatus.OPEN }

/** The score cards: areas with at least one scored guess, in page order. */
internal fun areaRows(calibrations: List<AreaCalibration>): List<AreaRow> =
    calibrations
        .filter { it.n > 0 }
        .map { c ->
            val learning = c.n < LEARNING_BELOW
            val verdict = if (learning) null else c.skill?.let { skill ->
                when {
                    skill > 0.0 -> HabitVerdict.BETTER
                    skill < 0.0 -> HabitVerdict.WORSE
                    else -> null
                }
            }
            AreaRow(c.area, c.scorePct, c.n, learning, verdict)
        }
        .sortedBy { row -> AREA_ORDER.indexOf(row.area).let { if (it < 0) AREA_ORDER.size else it } }

/** The reliability rows: every area's bins merged by range, empty bins left out, lowest first. */
internal fun reliabilityRows(calibrations: List<AreaCalibration>): List<ReliabilityRow> =
    calibrations
        .flatMap { it.bins }
        .filter { it.n > 0 }
        .groupBy { percent(it.lo) to percent(it.hi) }
        .map { (range, bins) ->
            val n = bins.sumOf { it.n }
            val right = bins.sumOf { it.observed * it.n } / n
            ReliabilityRow(range.first, range.second, percent(right), n)
        }
        .sortedBy { it.loPct }

/** The newest [limit] scored misses, newest first. Hits, abstentions and open guesses are not misses. */
internal fun missRows(forecasts: List<ForecastEntity>, limit: Int = MAX_MISSES): List<MissRow> =
    forecasts
        .filter { it.status == ForecastStatus.MISS }
        .sortedWith(compareByDescending<ForecastEntity> { it.scoredAt ?: 0L }.thenByDescending { it.targetDay })
        .take(limit)
        .map { MissRow(it.id, it.statement, it.evidenceNote?.trim()?.takeIf { note -> note.isNotEmpty() }, it.targetDay) }

/** The [GAP_DAYS] full days before [today], newest first (yyyy-MM-dd). */
internal fun gapDays(today: LocalDate): List<String> = (1..GAP_DAYS).map { today.minusDays(it.toLong()).toString() }

/**
 * A channel-day it did not watch: the compiler noted a gap (no permission, the log off) and the
 * channel saw less than [MIN_COVERED_MINUTES]; a row missing from a day that has a record saw
 * nothing. Low minutes with no gap note are what the channel measures (screen-on time), not a gap.
 */
internal fun isCoverageGap(row: ObservationCoverageEntity?): Boolean =
    row == null || (!row.gapNote.isNullOrBlank() && row.coveredMinutes < MIN_COVERED_MINUTES)

/**
 * Per channel, how many of [days] it was not watching ([isCoverageGap]). Days with no record at all
 * are unknown and not counted. Null when no day has a record.
 */
internal fun coverageGaps(rows: List<ObservationCoverageEntity>, days: List<String>): List<GapRow>? {
    val byDay = rows.filter { it.day in days }.groupBy { it.day }
    if (byDay.isEmpty()) return null
    val channels = byDay.values.flatten().map { it.channel }.distinct()
    return channels
        .map { channel ->
            GapRow(channel = channel, days = byDay.values.count { dayRows -> isCoverageGap(dayRows.firstOrNull { it.channel == channel }) })
        }
        .filter { it.days > 0 }
        .sortedBy { row -> CHANNEL_ORDER.indexOf(row.channel).let { if (it < 0) CHANNEL_ORDER.size else it } }
}

/** The Monday of [day]'s week. */
internal fun weekStart(day: LocalDate): LocalDate = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/** The first day the redo rate reads: the Monday [REDO_WEEKS] - 1 weeks before this week's. */
internal fun redoSince(today: LocalDate): String = weekStart(today).minusWeeks((REDO_WEEKS - 1).toLong()).toString()

/**
 * The last [weeks] weeks of replies and redos, this week first. A week with no replies has a null
 * rate; days that are not dates are skipped.
 */
internal fun weeklyRedo(days: List<MessageRedoDay>, today: LocalDate, weeks: Int = REDO_WEEKS): List<RedoWeek> {
    val byWeek = days
        .mapNotNull { row ->
            val day = row.day ?: return@mapNotNull null
            try {
                weekStart(LocalDate.parse(day)) to row
            } catch (e: DateTimeParseException) {
                Log.w(TAG, "a reply day that is not a date: '$day'", e)
                null
            }
        }
        .groupBy({ it.first }, { it.second })
    val thisWeek = weekStart(today)
    return (0 until weeks).map { back ->
        val start = thisWeek.minusWeeks(back.toLong())
        val rows = byWeek[start].orEmpty()
        RedoWeek(start, rows.sumOf { it.replies }, rows.sumOf { it.redone })
    }
}

/** A belief learned from what he did (a behaviour row: a dimension and its counts), not muted. */
internal fun isHabitBelief(row: MemoryBeliefEntity): Boolean =
    !row.quiet && (row.dimension != null || row.didN != null || row.sourceType == BeliefSource.DID.wire)

/** The habits whose memory still exists and is not archived, the best-attested first. */
internal fun habitRows(beliefs: List<MemoryBeliefEntity>, memories: List<AssistantMemory>): List<HabitRow> {
    val byId = beliefs.filter(::isHabitBelief).associateBy { it.memoryId }
    return memories
        .filter { it.id in byId && !isArchivedMemory(it.tags) }
        .map { memory ->
            val belief = byId.getValue(memory.id)
            HabitRow(memory.id, memory.content, belief.didK, belief.didN)
        }
        .sortedWith(compareByDescending<HabitRow> { it.n ?: 0 }.thenBy { it.memoryId })
}

private fun percent(fraction: Double): Int = (fraction * 100).roundToInt()
