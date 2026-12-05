package me.rerere.rikkahub.data.ai.memory.belief

import android.util.Log
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.repository.MemoryRepository

private const val TAG = "OwnerEvidence"

/**
 * Plan 1.6 - what the owner's own hand says about a memory: a "Keep" / "Still true" is the
 * strongest support there is, and his rewrite says the old text was wrong. Belief writes never
 * fail the action they ride with: a failure is logged and the action stands.
 */
object OwnerEvidence {
    /** He kept the memory ("Keep", "Still true"): one confirmation a day counts. */
    suspend fun confirmed(
        repo: MemoryRepository,
        memoryId: Int,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ) {
        val ledger = repo.beliefs ?: return
        write("confirmation #$memoryId") {
            ledger.addEvidence(
                memoryId,
                EvidenceInput(
                    polarity = 1,
                    channel = EvidenceChannel.OWNER,
                    independenceKey = EvidenceKeys.owner(SpacedRetest.day(nowMs, zone)),
                    weight = EvidenceWeights.OWNER_CONFIRM,
                    note = "You kept it",
                ),
            )
        }
    }

    /**
     * He rewrote the memory himself: a note keeps the text he replaced. Neutral, so his new text is
     * not doubted for what the old one said.
     */
    suspend fun edited(repo: MemoryRepository, memoryId: Int, oldText: String, nowMs: Long = System.currentTimeMillis()) {
        val ledger = repo.beliefs ?: return
        write("edit note #$memoryId") {
            ledger.addEvidence(
                memoryId,
                EvidenceInput(
                    polarity = 0,
                    channel = EvidenceChannel.CONTRADICTION,
                    independenceKey = EvidenceKeys.contradiction("owner-edit-$nowMs"),
                    weight = 0.0,
                    note = Reconsolidation.note("You corrected: ", oldText),
                ),
            )
        }
    }

    private suspend fun write(what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "$what not saved", e)
        }
    }
}
