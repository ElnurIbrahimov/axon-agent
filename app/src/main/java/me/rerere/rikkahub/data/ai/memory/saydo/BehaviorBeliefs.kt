package me.rerere.rikkahub.data.ai.memory.saydo

import android.util.Log
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.IsoFields
import me.rerere.rikkahub.data.ai.memory.BEHAVIOR_KIND
import me.rerere.rikkahub.data.ai.memory.belief.BeliefLedger
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceChannel
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceInput
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceKeys
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.ai.memory.belief.isHabitDismissed
import me.rerere.rikkahub.data.db.dao.BehaviorDao
import me.rerere.rikkahub.data.db.entity.BehaviorEventEntity
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.utils.JsonInstant

private const val TAG = "BehaviorBeliefs"
private const val DAY_MS = 24L * 60 * 60 * 1000

/** Say-do dimensions ("<base>@<scope>") and the directions a vote can take. */
object BehaviorDimensions {
    const val REPLY_LENGTH = "reply_length"
    const val STRUCTURE = "structure"
    const val LANGUAGE = "language"
    const val LINKS = "links"
    const val EDIT_CUT = "edit_cut"
    const val TOOL_DENIAL = "tool_denial"
    const val FOLLOW_THROUGH = "follow_through"

    const val SHORTER = "shorter"
    const val LONGER = "longer"
    const val LISTS = "lists"
    const val PROSE = "prose"
    const val WITH_LINKS = "links"
    const val NO_LINKS = "no_links"
    const val CUTS = "cuts"
    const val ADDS = "adds"
    const val DENIED = "denied"
    const val APPROVED = "approved"
    const val DONE = "done"
    const val DROPS = "drops"

    fun of(base: String, scope: String): String = "$base@$scope"
}

/** One vote on a dimension, from one choice of his. */
internal data class Vote(val dimension: String, val direction: String, val atMs: Long)

/** The votes on one dimension. */
internal class Tally(val votes: List<Vote>) {
    val n: Int get() = votes.size

    fun count(direction: String): Int = votes.count { it.direction == direction }

    /** The direction with the most votes and its count; null on a tie or no votes. */
    fun top(): Pair<String, Int>? {
        val counts = votes.groupingBy { it.direction }.eachCount()
        val best = counts.values.maxOrNull() ?: return null
        val leaders = counts.filterValues { it == best }
        return if (leaders.size == 1) leaders.entries.first().toPair() else null
    }

    fun span(zone: ZoneId): String = monthSpan(votes.minOf { it.atMs }, votes.maxOf { it.atMs }, zone)
}

/**
 * Memory plan 2.2 - habits from what he did. The say-do events of the last 60 days become votes
 * on dimensions (code predicates, no model): which reply length, structure, links and language he
 * keeps per kind of chat, what his edits cut, which tools he refuses, whether he keeps his
 * commitments. A direction with at least [MIN_VOTES] votes and a posterior (k+1)/(n+2) of
 * [HOLDS_AT] becomes a `kind:behavior` memory in the shared pool, source "did", worded by code
 * ("In research chats he keeps the shorter reply (8 of 10, Sep–Nov)."). A habit whose posterior
 * falls to [ENDS_AT] over [MIN_VOTES_ENDED] votes is rewritten to say it no longer holds.
 */
class BehaviorBeliefs(
    private val behaviorDao: BehaviorDao,
    private val memoryRepository: MemoryRepository,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    companion object {
        const val WINDOW_MS = 60 * DAY_MS
        const val MIN_VOTES = 5
        const val MIN_VOTES_ENDED = 8
        const val HOLDS_AT = 0.70
        const val ENDS_AT = 0.30

        /** The wording is refreshed with new counts at most this often (each refresh is a revision). */
        const val REFRESH_MS = 7 * DAY_MS

        fun posterior(k: Int, n: Int): Double = (k + 1.0) / (n + 2.0)
    }

    /** Recounts every dimension; returns how many habit memories were written or reworded. */
    suspend fun update(nowMs: Long): Int {
        val ledger = memoryRepository.beliefs ?: run {
            Log.w(TAG, "no belief ledger; behaviour beliefs skipped")
            return 0
        }
        val tallies = votesOf(behaviorDao.since(nowMs - WINDOW_MS))
            .groupBy { it.dimension }
            .mapValues { (_, votes) -> Tally(votes) }
        val rows = ledger.behaviorRows()
        val live = memoryRepository.getByIds(rows.map { it.memoryId }).associateBy { it.id }
        // Every habit with a belief is known, a deleted one included: it is not written again.
        val known = rows.mapNotNullTo(HashSet()) { row ->
            BeliefLedger.behaviorDirectionOf(row.metaJson)?.let { row.dimension to it }
        }
        var changed = 0
        for (row in rows) {
            val dimension = row.dimension ?: continue
            val direction = BeliefLedger.behaviorDirectionOf(row.metaJson) ?: continue
            val memory = live[row.memoryId]
            if (memory == null) {
                // He deleted it: marked for good, so the belief outlives the bin emptying (the
                // habit came back about 30 days later, once the orphan prune took its belief).
                ledger.setHabitDismissed(row.memoryId, true)
                continue
            }
            // Back from Recently deleted: his own undo, so the habit is his again.
            if (isHabitDismissed(row)) ledger.setHabitDismissed(row.memoryId, false)
            val tally = tallies[dimension] ?: continue
            if (revise(ledger, row, memory, dimension, direction, tally, nowMs)) changed++
        }
        for ((dimension, tally) in tallies) {
            val (direction, k) = tally.top() ?: continue
            if ((dimension to direction) in known || !mayStart(dimension, direction)) continue
            val p = posterior(k, tally.n)
            if (tally.n < MIN_VOTES || p < HOLDS_AT) continue
            val text = behaviorSentence(dimension, direction, k, tally.n, tally.span(zone), holds = true) ?: continue
            val memory = memoryRepository.addMemory(
                MemoryRepository.GLOBAL_MEMORY_ID,
                text,
                provenance = Provenance(BeliefSource.DID),
            )
            memoryRepository.setKind(memory.id, BEHAVIOR_KIND)
            ledger.setBehavior(memory.id, dimension, k, tally.n, p, direction, holds = true)
            note(ledger, memory.id, dimension, direction, k, tally.n, nowMs)
            changed++
        }
        Log.i(TAG, "behaviour beliefs: ${tallies.size} dimensions counted, $changed habits written or reworded")
        return changed
    }

    /** New counts for a habit row; true when its wording changed. */
    private suspend fun revise(
        ledger: BeliefLedger,
        row: MemoryBeliefEntity,
        memory: AssistantMemory,
        dimension: String,
        direction: String,
        tally: Tally,
        nowMs: Long,
    ): Boolean {
        val k = tally.count(direction)
        val n = tally.n
        val p = posterior(k, n)
        val held = BeliefLedger.behaviorHoldsOf(row.metaJson) ?: true
        val holds = when {
            n >= MIN_VOTES && p >= HOLDS_AT -> true
            n >= MIN_VOTES_ENDED && p <= ENDS_AT -> false
            else -> held
        }
        val text = behaviorSentence(dimension, direction, k, n, tally.span(zone), holds)
        // His own wording (he edited the row) is never rewritten; the counts still are.
        val ownerWords = row.sourceType == BeliefSource.OWNER.wire
        val due = holds != held || (memory.updatedAt ?: 0L) < nowMs - REFRESH_MS
        var reworded = false
        if (text != null && !ownerWords && due && text != memory.content) {
            memoryRepository.updateContent(memory.id, text, reason = "update")
            reworded = true
        }
        ledger.setBehavior(row.memoryId, dimension, k, n, p, direction, holds)
        note(ledger, row.memoryId, dimension, direction, k, n, nowMs)
        return reworded
    }

    /** One neutral note a week on the row ("8 of 10 went shorter"), for "How I know". */
    private suspend fun note(
        ledger: BeliefLedger,
        memoryId: Int,
        dimension: String,
        direction: String,
        k: Int,
        n: Int,
        nowMs: Long,
    ) {
        ledger.addEvidence(
            memoryId,
            EvidenceInput(
                polarity = 0,
                channel = EvidenceChannel.DID,
                independenceKey = EvidenceKeys.did(dimension, isoWeek(nowMs)),
                weight = 0.0,
                note = "$k of $n went $direction",
            ),
        )
    }

    private fun isoWeek(ms: Long): String {
        val day = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        val week = day.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR).toString().padStart(2, '0')
        return "${day.get(IsoFields.WEEK_BASED_YEAR)}-W$week"
    }
}

/** A tool he mostly approves is not a habit worth a memory; only refusing one is. */
private fun mayStart(dimension: String, direction: String): Boolean =
    dimension.substringBefore('@') != BehaviorDimensions.TOOL_DENIAL || direction == BehaviorDimensions.DENIED

/** The votes in [events]: one choice per node (his latest) and per commitment (its latest state). */
internal fun votesOf(events: List<BehaviorEventEntity>): List<Vote> =
    events.groupBy(::voteKey).values.map { group -> group.maxBy { it.atMs } }.flatMap(::votesFor)

private fun voteKey(event: BehaviorEventEntity): String = when (event.kind) {
    SayDoKinds.REGEN_PAIR, SayDoKinds.EDIT_PAIR, SayDoKinds.USER_REPHRASE -> "${event.kind}:${event.subject}"
    SayDoKinds.COMMITMENT_DONE, SayDoKinds.COMMITMENT_DROPPED, SayDoKinds.COMMITMENT_STALE -> "commitment:${event.subject}"
    else -> event.dedupeKey
}

internal fun votesFor(event: BehaviorEventEntity): List<Vote> {
    val at = event.atMs
    return when (event.kind) {
        SayDoKinds.REGEN_PAIR, SayDoKinds.EDIT_PAIR -> pairVotes(event)
        SayDoKinds.TOOL_DENIED -> event.subject?.let {
            listOf(Vote(BehaviorDimensions.of(BehaviorDimensions.TOOL_DENIAL, it), BehaviorDimensions.DENIED, at))
        }.orEmpty()
        SayDoKinds.TOOL_APPROVED -> event.subject?.let {
            listOf(Vote(BehaviorDimensions.of(BehaviorDimensions.TOOL_DENIAL, it), BehaviorDimensions.APPROVED, at))
        }.orEmpty()
        SayDoKinds.COMMITMENT_DONE -> listOf(Vote(BehaviorDimensions.FOLLOW_THROUGH, BehaviorDimensions.DONE, at))
        SayDoKinds.COMMITMENT_DROPPED, SayDoKinds.COMMITMENT_STALE ->
            listOf(Vote(BehaviorDimensions.FOLLOW_THROUGH, BehaviorDimensions.DROPS, at))
        else -> emptyList()
    }
}

private const val SHORTER_RATIO = 0.7
private const val LONGER_RATIO = 1.3
private const val EDIT_CUT_RATIO = 0.9
private const val EDIT_ADD_RATIO = 1.1

/**
 * A regenerate: kept at most 0.7x the length of what he passed over is a "shorter" vote, at
 * least 1.3x a "longer" one. An edit: under 0.9x cuts, over 1.1x adds. Both: lists or prose,
 * links or none, and the reply's language against the language he wrote in.
 */
private fun pairVotes(event: BehaviorEventEntity): List<Vote> {
    val features = try {
        JsonInstant.decodeFromString(PairFeatures.serializer(), event.featuresJson ?: return emptyList())
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "features of ${event.dedupeKey} do not parse; no votes", e)
        return emptyList()
    }
    val type = event.chatType ?: features.chatType ?: ChatTypes.GENERAL
    val kept = features.kept
    val rejected = features.rejected.filter { it.len > 0 }
    if (kept.len <= 0 || rejected.isEmpty()) return emptyList()
    val at = event.atMs
    val votes = mutableListOf<Vote>()
    fun vote(base: String, scope: String, direction: String) {
        votes += Vote(BehaviorDimensions.of(base, scope), direction, at)
    }
    val ratio = kept.len / rejected.map { it.len }.average()
    if (event.kind == SayDoKinds.REGEN_PAIR) {
        if (ratio <= SHORTER_RATIO) vote(BehaviorDimensions.REPLY_LENGTH, type, BehaviorDimensions.SHORTER)
        if (ratio >= LONGER_RATIO) vote(BehaviorDimensions.REPLY_LENGTH, type, BehaviorDimensions.LONGER)
    } else {
        if (ratio < EDIT_CUT_RATIO) vote(BehaviorDimensions.EDIT_CUT, type, BehaviorDimensions.CUTS)
        if (ratio > EDIT_ADD_RATIO) vote(BehaviorDimensions.EDIT_CUT, type, BehaviorDimensions.ADDS)
    }
    val keptStructured = kept.lists + kept.headings > 0
    val rejectedStructured = rejected.count { it.lists + it.headings > 0 } * 2 > rejected.size
    if (keptStructured != rejectedStructured) {
        vote(BehaviorDimensions.STRUCTURE, type, if (keptStructured) BehaviorDimensions.LISTS else BehaviorDimensions.PROSE)
    }
    val keptLinks = kept.links > 0
    val rejectedLinks = rejected.count { it.links > 0 } * 2 > rejected.size
    if (keptLinks != rejectedLinks) {
        vote(BehaviorDimensions.LINKS, type, if (keptLinks) BehaviorDimensions.WITH_LINKS else BehaviorDimensions.NO_LINKS)
    }
    val userLang = features.userLang
    val keptLang = kept.lang
    if (userLang != null && keptLang != null && rejected.any { it.lang != null && it.lang != keptLang }) {
        vote(BehaviorDimensions.LANGUAGE, userLang, keptLang)
    }
    return votes
}

/**
 * The habit as a plain sentence, built by code: "In research chats he keeps the shorter reply
 * (8 of 10, Sep–Nov)." or, when it no longer holds, "No longer true: in research chats he keeps
 * the shorter reply (now 2 of 9, Sep–Nov)." Null for a dimension or direction it cannot word.
 */
internal fun behaviorSentence(dimension: String, direction: String, k: Int, n: Int, span: String, holds: Boolean): String? {
    val habit = habitPhrase(dimension, direction) ?: return null
    return if (holds) {
        "$habit ($k of $n, $span)."
    } else {
        "No longer true: ${habit.replaceFirstChar { it.lowercase() }} (now $k of $n, $span)."
    }
}

private fun habitPhrase(dimension: String, direction: String): String? {
    val base = dimension.substringBefore('@')
    val scope = dimension.substringAfter('@', "")
    val where = chatPlace(scope)
    return when (base) {
        BehaviorDimensions.REPLY_LENGTH -> when (direction) {
            BehaviorDimensions.SHORTER -> "$where the user keeps the shorter reply"
            BehaviorDimensions.LONGER -> "$where the user keeps the longer reply"
            else -> null
        }
        BehaviorDimensions.STRUCTURE -> when (direction) {
            BehaviorDimensions.LISTS -> "$where the user keeps the reply with lists or headings"
            BehaviorDimensions.PROSE -> "$where the user keeps the reply in plain prose"
            else -> null
        }
        BehaviorDimensions.LINKS -> when (direction) {
            BehaviorDimensions.WITH_LINKS -> "$where the user keeps the reply with links"
            BehaviorDimensions.NO_LINKS -> "$where the user keeps the reply without links"
            else -> null
        }
        BehaviorDimensions.EDIT_CUT -> when (direction) {
            BehaviorDimensions.CUTS -> "$where the user cuts a reply shorter when the user edits it"
            BehaviorDimensions.ADDS -> "$where the user makes a reply longer when the user edits it"
            else -> null
        }
        BehaviorDimensions.LANGUAGE -> "When the user writes in ${languageName(scope)}, the user keeps the reply in ${languageName(direction)}"
        BehaviorDimensions.TOOL_DENIAL ->
            if (direction == BehaviorDimensions.DENIED && scope.isNotEmpty()) "The user usually declines the $scope tool" else null
        BehaviorDimensions.FOLLOW_THROUGH -> when (direction) {
            BehaviorDimensions.DONE -> "The user follows through on their commitments"
            BehaviorDimensions.DROPS -> "The user often lets their commitments drop"
            else -> null
        }
        else -> null
    }
}

private fun chatPlace(chatType: String): String = when (chatType) {
    ChatTypes.RESEARCH -> "In research chats"
    ChatTypes.CODE -> "In coding chats"
    ChatTypes.TELEGRAM -> "In Telegram chats"
    ChatTypes.ROOM -> "In rooms"
    else -> "In everyday chats"
}

private fun languageName(code: String): String = when (code) {
    "az" -> "Azerbaijani"
    "ru" -> "Russian"
    "en" -> "English"
    else -> "another language"
}

private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/** "Sep–Nov", or "Nov" when it all fell in one month. */
internal fun monthSpan(fromMs: Long, toMs: Long, zone: ZoneId): String {
    val first = MONTHS[Instant.ofEpochMilli(fromMs).atZone(zone).monthValue - 1]
    val last = MONTHS[Instant.ofEpochMilli(toMs).atZone(zone).monthValue - 1]
    return if (first == last) first else "$first–$last"
}
