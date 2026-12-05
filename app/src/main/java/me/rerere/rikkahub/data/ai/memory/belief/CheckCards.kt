package me.rerere.rikkahub.data.ai.memory.belief

import java.time.ZoneId
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.rikkahub.data.db.dao.BeliefDao
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity

/** A waiting "Check this" question about one memory, queued by a spaced re-test ([BeliefMeta.CHECK_CARD]). */
data class CheckCard(val memoryId: Int, val question: String, val atMs: Long)

/** His word on one belief: true, not true, or not now. */
enum class OwnerAnswer { TRUE, NOT_TRUE, SKIP }

/** Memory plan Batch 2 - the Today "Check this" card: which one waits, and what his answer does. */
object CheckCards {
    /** The card [row] holds; null when it holds none, the belief is quiet, or the question is blank. */
    fun cardOf(row: MemoryBeliefEntity): CheckCard? {
        if (row.quiet) return null
        val meta = row.metaJson ?: return null
        // Most rows carry no card: skip the JSON parse for them.
        if (!meta.contains(BeliefMeta.CHECK_CARD)) return null
        val card = BeliefMeta.obj(meta, BeliefMeta.CHECK_CARD) ?: return null
        val question = (card["question"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val at = (card["at"] as? JsonPrimitive)?.longOrNull ?: row.updatedAt
        return CheckCard(row.memoryId, question, at)
    }

    /** The oldest waiting card whose memory [isLive] says still exists; null when none waits. */
    suspend fun pending(dao: BeliefDao, isLive: suspend (Int) -> Boolean): CheckCard? =
        dao.allBeliefs()
            .mapNotNull(::cardOf)
            .sortedWith(compareBy<CheckCard> { it.atMs }.thenBy { it.memoryId })
            .firstOrNull { isLive(it.memoryId) }

    /**
     * His answer ([OwnerVerdict]); whatever it is, the card goes away and the belief is marked
     * asked, so the same question does not come straight back.
     */
    suspend fun answer(
        ledger: BeliefLedger,
        dao: BeliefDao,
        card: CheckCard,
        answer: OwnerAnswer,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        OwnerVerdict.record(ledger, card.memoryId, answer, nowMs, zone)
        clear(dao, card.memoryId, nowMs)
        ledger.markAsked(card.memoryId, nowMs)
    }

    /** Takes the waiting card off the belief's meta_json; other keys stay. */
    internal suspend fun clear(dao: BeliefDao, memoryId: Int, nowMs: Long) {
        val row = dao.getBelief(memoryId) ?: return
        if (!BeliefMeta.has(row.metaJson, BeliefMeta.CHECK_CARD)) return
        val meta = JsonObject(BeliefMeta.parse(row.metaJson) - BeliefMeta.CHECK_CARD)
        dao.upsertBelief(row.copy(metaJson = meta.toString(), updatedAt = nowMs))
    }
}

/**
 * His direct word on a belief (a "Check this" card, a habit on the "How well Axon knows you"
 * page): "True" is his own confirmation; "Not true" is evidence against, and the belief opens to
 * rewriting for 48 hours. One of each counts a day.
 */
object OwnerVerdict {
    suspend fun record(
        ledger: BeliefLedger,
        memoryId: Int,
        answer: OwnerAnswer,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        val day = SpacedRetest.day(nowMs, zone)
        when (answer) {
            OwnerAnswer.TRUE -> ledger.addEvidence(
                memoryId,
                EvidenceInput(
                    polarity = 1,
                    channel = EvidenceChannel.OWNER,
                    independenceKey = EvidenceKeys.owner(day),
                    weight = EvidenceWeights.OWNER_CONFIRM,
                    note = "You said it is true",
                ),
            )

            OwnerAnswer.NOT_TRUE -> {
                ledger.addEvidence(
                    memoryId,
                    EvidenceInput(
                        polarity = -1,
                        channel = EvidenceChannel.CONTRADICTION,
                        independenceKey = EvidenceKeys.contradiction("owner:$day"),
                        weight = EvidenceWeights.CONTRADICTION,
                        note = "You said it is not true",
                    ),
                )
                ledger.markLabile(memoryId, nowMs + BeliefLedger.LABILE_MS)
            }

            OwnerAnswer.SKIP -> Unit
        }
    }
}
