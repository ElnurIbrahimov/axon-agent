package me.rerere.rikkahub.data.ai.memory.surprise

import java.time.Instant
import java.time.ZoneId
import kotlin.random.Random
import me.rerere.rikkahub.data.ai.memory.INSIGHT_TAG
import me.rerere.rikkahub.data.ai.memory.KIND_TAG_PREFIX
import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.ai.memory.isArchivedMemory
import me.rerere.rikkahub.data.ai.memory.isSuspectStale
import me.rerere.rikkahub.data.ai.memory.memoryAnchorsOf
import me.rerere.rikkahub.data.ai.memory.memoryEventDate
import me.rerere.rikkahub.data.ai.memory.probes.ChatTopicProbe
import me.rerere.rikkahub.data.ai.memory.tagList
import me.rerere.rikkahub.data.commitments.CommitmentStatus
import me.rerere.rikkahub.data.db.dao.BehaviorDao
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.db.dao.CommitmentDao
import me.rerere.rikkahub.data.db.dao.ForecastDao
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.phone.PhoneRecordSource
import me.rerere.rikkahub.data.phone.PhoneRecords
import me.rerere.rikkahub.data.repository.MemoryRepository

private const val DAY_MS = 24L * 60 * 60 * 1000

/** A memory worth replaying tonight: how much it matters soon ([need]), how much a check would teach ([gain]). */
data class ReplayItem(val memoryId: Int, val need: Double, val gain: Double, val priority: Double, val reason: String)

/** What speaks for replaying one memory: each need and gain by its name ([ReplayPriority] constants). */
data class ReplaySignals(val memoryId: Int, val needs: Map<String, Double>, val gains: Map<String, Double>)

/**
 * Plan section 2, "Replay priority" (need × gain, after Mattar & Daw). need = 1 - Π(1 - nᵢ) over
 * what makes a memory matter soon: a calendar event in 7 days (0.6), an open commitment that names
 * the same thing (0.5), a person he called or texted in 3 days (0.4), recent use (0.3), an idea he
 * touched in 7 days that names the same thing (0.3). gain is the strongest reason a check would
 * teach something: a correction being probed (0.8), a forecast miss in 7 days (0.7), labile or
 * possibly outdated (0.6), a tool he denied this week on a tool habit (0.5), uncertainty
 * 0.5 × 4c(1 - c). A day-seeded ε × 0.05 breaks ties the same way all day. Replay never rewrites a
 * memory: the top items go first in tonight's re-tests ([retestNeed]).
 */
class ReplayPriority(
    private val beliefDao: BeliefDao,
    private val memoryDao: MemoryDAO,
    private val forecastDao: ForecastDao,
    private val behaviorDao: BehaviorDao,
    private val commitmentDao: CommitmentDao,
    private val phone: PhoneRecordSource,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    companion object {
        const val NEED_CALENDAR = 0.6
        const val NEED_COMMITMENT = 0.5
        const val NEED_PERSON = 0.4
        const val NEED_RECENT_USE = 0.3
        const val NEED_IDEA = 0.3

        const val GAIN_HYPERCORRECTION = 0.8
        const val GAIN_FORECAST_MISS = 0.7
        const val GAIN_LABILE = 0.6
        const val GAIN_TOOL_DENIAL = 0.5
        const val GAIN_UNCERTAINTY = 0.5

        /** The day-seeded tie-breaker's weight. */
        const val EPSILON = 0.05

        const val CALENDAR_DAYS = 7L
        const val PERSON_DAYS = 3L
        const val RECENT_USE_DAYS = 7L
        const val IDEA_DAYS = 7L
        const val MISS_DAYS = 7L
        const val TOOL_DAYS = 7L

        /** behavior_event.kind of a tool he denied (the say-do miner's). */
        const val TOOL_DENIED_KIND = "tool_denied"

        /** memory_belief.dimension prefix of a tool habit ("tool_denial@<tool>"). */
        const val TOOL_DIMENSION_PREFIX = "tool_denial@"

        private const val IDEA_TAG = KIND_TAG_PREFIX + "idea"
        private const val MIN_TITLE = 4
        private const val MIN_NAME = 3
        private const val CHUNK = 500

        /** 1 - Π(1 - nᵢ). */
        fun need(values: Collection<Double>): Double = 1 - values.fold(1.0) { left, n -> left * (1 - n.coerceIn(0.0, 1.0)) }

        /** 0.5 × 4c(1 - c): most to learn from a belief Axon is least sure of. */
        fun uncertaintyGain(confidence: Double): Double {
            val c = confidence.coerceIn(0.0, 1.0)
            return GAIN_UNCERTAINTY * 4 * c * (1 - c)
        }

        /** The day's seed: its local epoch day, so a night and a re-run that day order things alike. */
        fun daySeed(nowMs: Long, zone: ZoneId): Long = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toEpochDay()

        /**
         * The best [limit] items: need × gain + ε × [EPSILON], ε drawn from Random([seed]) in memory id
         * order (one draw per memory, so the order holds whatever else changes). Items with no need or
         * no gain are left out.
         */
        fun rank(signals: List<ReplaySignals>, seed: Long, limit: Int): List<ReplayItem> {
            val random = Random(seed)
            return signals.sortedBy { it.memoryId }
                .map { s ->
                    val epsilon = random.nextDouble()
                    val need = need(s.needs.values)
                    val top = s.gains.entries.maxByOrNull { it.value }
                    val gain = top?.value ?: 0.0
                    val why = buildString {
                        append(top?.key ?: "none")
                        val needs = s.needs.entries.sortedByDescending { it.value }.joinToString(", ") { it.key }
                        if (needs.isNotEmpty()) append("; ").append(needs)
                    }
                    ReplayItem(s.memoryId, need, gain, need * gain + epsilon * EPSILON, why)
                }
                .filter { it.need > 0.0 && it.gain > 0.0 }
                .sortedWith(compareByDescending<ReplayItem> { it.priority }.thenBy { it.memoryId })
                .take(limit.coerceAtLeast(0))
        }

        /**
         * The re-test runner's need for [items]: 1 + priority, so a replayed belief that is due goes
         * ahead of any due belief replay did not pick (those keep the runner's default).
         */
        fun retestNeed(items: List<ReplayItem>): (Int) -> Double? {
            val boost = items.associate { it.memoryId to 1.0 + it.priority }
            return { id -> boost[id] }
        }
    }

    /** Tonight's top [limit] memories to replay. */
    suspend fun top(nowMs: Long, limit: Int = 20): List<ReplayItem> = rank(signals(nowMs), daySeed(nowMs, zone), limit)

    /** The signals of every belief that is not quiet and whose memory is live. */
    internal suspend fun signals(nowMs: Long): List<ReplaySignals> {
        val beliefs = beliefDao.allBeliefs().filter { !it.quiet }
        if (beliefs.isEmpty()) return emptyList()
        val memories = beliefs.map { it.memoryId }.chunked(CHUNK).flatMap { memoryDao.getByIds(it) }
            .filter { replayable(it) }
            .associateBy { it.id }
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()

        val events = phone.calendarBetween(nowMs, nowMs + CALENDAR_DAYS * DAY_MS, PhoneRecords.MAX_ROWS).orEmpty()
            .filter { !it.canceled }
            .map { foldForMatch(it.title).trim() }
            .filter { it.length >= MIN_TITLE }
            .distinct()
        val commitmentNames = commitmentDao.activeOnce()
            .filter { it.status == CommitmentStatus.OPEN }
            .flatMap { memoryAnchorsOf(it.text).names }
            .toSet()
        val contactNames = contactNames(nowMs - PERSON_DAYS * DAY_MS, nowMs)
        val ideas = ideaMemories(nowMs, memories)
        val ideaNamesById = ideas.associate { it.id to memoryAnchorsOf(it.content).names }
        val missed = forecastDao.byStatus(ForecastStatus.MISS)
            .filter { (it.scoredAt ?: 0L) >= nowMs - MISS_DAYS * DAY_MS }
            .flatMap { basedOnIds(it.basedOn) }
            .toSet()
        val deniedTools = behaviorDao.byKindSince(TOOL_DENIED_KIND, nowMs - TOOL_DAYS * DAY_MS)
            .mapNotNull { it.subject?.trim()?.takeIf { tool -> tool.isNotEmpty() } }
            .toSet()
        val knownNames = commitmentNames + contactNames + ideaNamesById.values.flatten()

        return beliefs.mapNotNull { belief ->
            val memory = memories[belief.memoryId] ?: return@mapNotNull null
            val folded = foldForMatch(memory.content)
            val names = memoryAnchorsOf(memory.content, knownNames).names
            val needs = buildMap<String, Double> {
                val eventDay = memoryEventDate(memory.tags)
                val eventSoon = eventDay != null && !eventDay.isBefore(today) && !eventDay.isAfter(today.plusDays(CALENDAR_DAYS))
                if (eventSoon || events.any { ChatTopicProbe.mentions(folded, it) }) put("calendar", NEED_CALENDAR)
                if (names.any { it in commitmentNames }) put("commitment", NEED_COMMITMENT)
                if (names.any { it in contactNames }) put("person", NEED_PERSON)
                if ((memory.lastUsedAt ?: 0L) >= nowMs - RECENT_USE_DAYS * DAY_MS) put("recent_use", NEED_RECENT_USE)
                if (ideaNamesById.any { (id, ideaNames) -> id != memory.id && names.any { it in ideaNames } }) put("idea", NEED_IDEA)
            }
            val gains = buildMap<String, Double> {
                if (belief.hyperStage > 0) put("hypercorrection", GAIN_HYPERCORRECTION)
                if (belief.memoryId in missed) put("forecast_miss", GAIN_FORECAST_MISS)
                if ((belief.labileUntil ?: 0L) > nowMs) put("labile", GAIN_LABILE)
                if (isSuspectStale(memory.tags)) put("stale", GAIN_LABILE)
                val tool = belief.dimension?.takeIf { it.startsWith(TOOL_DIMENSION_PREFIX) }?.removePrefix(TOOL_DIMENSION_PREFIX)
                if (tool != null && tool in deniedTools) put("tool_denial", GAIN_TOOL_DENIAL)
                put("uncertain", uncertaintyGain(belief.confidence))
            }
            ReplaySignals(belief.memoryId, needs, gains)
        }
    }

    /** People with a name in his calls or SMS since [fromMs]: full names and first names, folded. */
    private fun contactNames(fromMs: Long, toMs: Long): Set<String> {
        val names = phone.callsBetween(fromMs, toMs, PhoneRecords.MAX_ROWS).orEmpty().mapNotNull { it.name } +
            phone.smsBetween(fromMs, toMs, PhoneRecords.MAX_ROWS).orEmpty().mapNotNull { it.name }
        return names.flatMap { name ->
            val full = foldForMatch(name).trim()
            listOf(full, full.substringBefore(' '))
        }.filter { it.length >= MIN_NAME }.toSet()
    }

    /** Ideas he touched in the last [IDEA_DAYS] days: memory_idea rows and kind:idea memories. */
    private suspend fun ideaMemories(nowMs: Long, live: Map<Int, MemoryEntity>): List<MemoryEntity> {
        val since = nowMs - IDEA_DAYS * DAY_MS
        val fromTable = beliefDao.allIdeas().filter { it.updatedAt >= since }.map { it.memoryId }
        val missing = fromTable.filter { it !in live }
        val loaded = live + missing.chunked(CHUNK).flatMap { memoryDao.getByIds(it) }.associateBy { it.id }
        val tagged = live.values.filter { IDEA_TAG in tagList(it.tags) && (it.updatedAt ?: it.createdAt ?: 0L) >= since }
        return (fromTable.mapNotNull { loaded[it] } + tagged).distinctBy { it.id }
    }

    /** A memory replay may look at: live, not archived, not a profile row or an insight. */
    private fun replayable(memory: MemoryEntity): Boolean =
        !memory.assistantId.startsWith(MemoryRepository.PROFILE_SCOPE_PREFIX) &&
            !isArchivedMemory(memory.tags) &&
            INSIGHT_TAG !in tagList(memory.tags)

}
